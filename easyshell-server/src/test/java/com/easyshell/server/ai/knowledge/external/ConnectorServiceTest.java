package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Automatic;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Save;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.View;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConnectorServiceTest {
    private static final long OWNER = 7001;
    private static final long READER = 7002;
    private static final String BASE = "/api/v1/knowledge/connectors";
    private static final String ENDPOINT = "https://library.example.org/search";
    private static final String KEY = "only-in-header-993";
    private static final String QUERY = "owner trial question";
    private static final String RESPONSE = """
            {"items":[{"title":"Gateway","content":"private provider excerpt","complete":true}]}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final OrchestrationRun run = new OrchestrationRun("bound-run");
    private final AtomicBoolean approved = new AtomicBoolean(true);
    private JdbcTemplate db;
    private DataSourceTransactionManager manager;
    private ConnectorService connectors;
    private int calls;
    private Map<String, String> headers;
    private URI target;
    private String request;
    private BooleanSupplier live;
    private Supplier<String> response = () -> RESPONSE;
    private String refuseAudit;

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source);
        manager = new DataSourceTransactionManager(source);
        db.update("""
                INSERT INTO sys_user(id,username,password,role,status)
                VALUES(7001,'connector-owner','unused','USER',1),(7002,'connector-reader','unused','USER',1)
                """);
        var crypto = new CryptoUtils();
        ReflectionTestUtils.setField(crypto, "encryptionKey", "connector-service-test");
        crypto.init();
        var audit = mock(AuditLogService.class);
        doAnswer(call -> {
            String result = call.getArgument(7);
            if (result.equals(refuseAudit)) throw new IllegalStateException("audit unavailable");
            db.update("""
                    INSERT INTO audit_log(user_id,action,resource_type,resource_id,detail,result,created_at)
                    VALUES(?,?,?,?,?,?,CURRENT_TIMESTAMP(6))
                    """, call.getArgument(0), call.getArgument(2), call.getArgument(3),
                    call.getArgument(4), call.getArgument(5), result);
            return null;
        }).when(audit).logSync(anyLong(), isNull(), anyString(), anyString(), nullable(String.class),
                anyString(), isNull(), anyString());
        var transport = mock(ConnectorTransport.class);
        when(transport.post(any(URI.class), anyMap(), any(byte[].class), nullable(OrchestrationRun.class), any()))
                .thenAnswer(call -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    assertThat(db.queryForObject("SELECT COUNT(*) FROM audit_log WHERE result='pending'", Integer.class))
                            .isGreaterThan(calls);
                    calls++;
                    target = call.getArgument(0);
                    headers = call.getArgument(1);
                    request = new String(call.getArgument(2, byte[].class), StandardCharsets.UTF_8);
                    live = call.getArgument(4);
                    assertThat(live.getAsBoolean()).isTrue();
                    return response.get().getBytes(StandardCharsets.UTF_8);
                });
        connectors = new ConnectorService(new ConnectorStore(db, json), transport, crypto, json,
                new SensitiveDataFilter(), audit, manager);
    }

    @AfterEach
    void shutdown() { db.execute("SHUTDOWN"); }

    @Test
    void restBindsTheAuthenticatedOwnerAndReturnsOnlyThePublicSelectionToAnotherActor() throws Exception {
        var users = mock(LiteUserAccess.class);
        var owner = new UsernamePasswordAuthenticationToken(OWNER, null, List.of());
        var reader = new UsernamePasswordAuthenticationToken(READER, null, List.of());
        var alice = new User();
        alice.setId(OWNER);
        var bob = new User();
        bob.setId(READER);
        when(users.requireActive(owner)).thenReturn(alice);
        when(users.requireActive(reader)).thenReturn(bob);
        var mvc = MockMvcBuilders.standaloneSetup(new ConnectorController(connectors, users))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String body = """
                {"name":"Guide","description":"Shared guide","type":"HTTP_JSON","endpoint":"%s",
                 "auth":"BEARER","secret":"%s","sharedDataset":true,"modelUse":true}
                """.formatted(ENDPOINT, KEY);
        String created = mvc.perform(post(BASE).principal(owner).param("owner", String.valueOf(READER))
                        .contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.secretConfigured").value(true))
                .andExpect(jsonPath("$.data.enabled").value(false)).andExpect(jsonPath("$.data.automatic").value(false))
                .andExpect(jsonPath("$.data.secret").doesNotExist()).andReturn().getResponse().getContentAsString();
        String id = json.readTree(created).at("/data/id").asText();
        String path = BASE + "/" + id;
        assertThat(created).doesNotContain(KEY, "v2:");
        assertThat(json.writeValueAsString(json.readValue(body, Save.class))).doesNotContain(KEY);
        assertThat(json.readValue(body, Save.class).toString()).doesNotContain(KEY);
        assertThat(sealed(id)).startsWith("v2:").doesNotContain(KEY);
        mvc.perform(get(BASE).principal(reader)).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(get(BASE + "/available").principal(reader)).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(put(path).principal(reader).contentType("application/json").content(body))
                .andExpect(status().isNotFound());
        mvc.perform(post(path + "/try").principal(reader).contentType("application/json")
                        .content("{\"version\":1,\"query\":\"abc\"}")).andExpect(status().isNotFound());
        assertThat(calls).isZero();
        mvc.perform(post(path + "/try").principal(owner).contentType("application/json")
                        .content("{\"version\":1,\"query\":\"gateway\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.connector.trialPassed").value(true))
                .andExpect(jsonPath("$.data.items[0].snippet").value("private provider excerpt"));
        mvc.perform(post(path + "/enable").principal(owner).contentType("application/json").content("{\"version\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(2));
        String available = mvc.perform(get(BASE + "/available").principal(reader))
                .andExpect(jsonPath("$.data[0].selection").value(id + ":2")).andReturn().getResponse().getContentAsString();
        var source = json.readTree(available).at("/data/0");
        assertThat(source.size()).isEqualTo(4);
        assertThat(source.required("queryIds").valueStream().map(node -> node.textValue()).toList())
                .contains("gateway", "502", "nginx", "upgrade").doesNotHaveDuplicates()
                .allSatisfy(token -> assertThat(ExternalQuery.serialize(List.of(token))).isEqualTo(token));
        assertThat(available).doesNotContain(KEY, ENDPOINT, "BEARER", "secretConfigured", "terms");
        String activation = "{\"version\":2,\"automatic\":true,\"terms\":[\"gateway\"]}";
        mvc.perform(post(path + "/automatic").principal(reader).contentType("application/json").content(activation))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("EXTERNAL_NOT_FOUND"));
        mvc.perform(post(path + "/automatic").principal(owner).contentType("application/json").content(activation))
                .andExpect(status().isGone()).andExpect(jsonPath("$.errorCode").value("EXTERNAL_AUTOMATIC_RETIRED"));
        assertThat(calls).isOne();
        assertThat(mvc.perform(get(BASE).principal(owner)).andReturn().getResponse().getContentAsString())
                .contains(ENDPOINT).doesNotContain(KEY, "v2:");
    }

    @Test
    void attestationAndAFreshSuccessfulTrialAreIndependentOfConnectionTests() {
        for (boolean shared : List.of(true, false)) {
            reject("EXTERNAL_ATTESTATION_REQUIRED", () -> connectors.create(OWNER,
                    new Save("Guide", "", "HTTP_JSON", ENDPOINT, null, "NONE", null, null, shared, !shared, null)));
        }
        reject("EXTERNAL_INVALID_ENDPOINT", () -> connectors.create(OWNER, save("https://a:b@example.org/x", KEY, null)));
        reject("EXTERNAL_INVALID_SECRET", () -> connectors.create(OWNER, save(ENDPOINT, "bad\r\nX-Evil: value", null)));
        var draft = create();
        assertThat(connectors.test(OWNER, draft.id(), 1).items()).isEmpty();
        assertThat(request).contains("connection test");
        reject("EXTERNAL_TRIAL_REQUIRED", () -> enable(draft));
        reject("EXTERNAL_INVALID_QUERY", () -> connectors.trial(OWNER, draft.id(), 1, "x".repeat(251)));
        assertThat(calls).isOne();
        response = () -> "{\"items\":[]}";
        var result = trial(draft);
        assertThat(result.items()).isEmpty();
        assertThat(result.connector().trialPassed()).isTrue();
        assertThat(result.connector().lastTrialAt()).isNotBlank();
        assertThat(result.connector().latencyMs()).isNotNegative();
        db.update("UPDATE ai_knowledge_connector SET last_trial_at=?", StorageTime.now().minusMinutes(31));
        reject("EXTERNAL_TRIAL_REQUIRED", () -> enable(draft));
        trial(draft);
        response = () -> "{\"items\":\"bad\"}";
        reject("EXTERNAL_INVALID_RESPONSE", () -> trial(draft));
        reject("EXTERNAL_TRIAL_REQUIRED", () -> enable(draft));
        assertThat(connectors.list(OWNER).get(0).failure()).isEqualTo("EXTERNAL_INVALID_RESPONSE");
    }

    @Test
    void onlyTheCurrentOwnerCanClearLegacyMetadataAndEveryEditFencesOldSelections() {
        var shared = published();
        String selection = selection(shared);
        var initial = connectors.available(READER).get(0);
        assertThat(initial.selection()).isEqualTo(selection);
        assertThat(initial.name()).isEqualTo("Guide");
        assertThat(shared.automatic()).isFalse();
        assertThat(shared.terms()).isEmpty();
        assertThat(connectors.current(READER, selection)).isTrue();
        assertThat(connectors.current(READER, shared.id() + ":02")).isFalse();
        assertThat(connectors.current(READER, shared.id() + ":9999999999999999999")).isFalse();
        reject("EXTERNAL_NOT_FOUND", () -> connectors.enabled(READER, shared.id(), 2, false));
        seedLegacyMetadata(shared);
        var clear = new Automatic(shared.version(), false, List.of());
        reject("EXTERNAL_NOT_FOUND", () -> connectors.automatic(READER, shared.id(), clear));
        reject("EXTERNAL_VERSION_CONFLICT", () -> connectors.automatic(OWNER, shared.id(), new Automatic(1, true, List.of())));
        reject("EXTERNAL_INVALID_TERMS", () -> connectors.automatic(OWNER, shared.id(), new Automatic(2, null, List.of())));
        reject("EXTERNAL_AUTOMATIC_RETIRED", () -> connectors.automatic(OWNER, shared.id(),
                new Automatic(2, true, List.of("privatecustomer"))));
        assertThat(audits()).contains("EXTERNAL_AUTOMATIC_RETIRED").doesNotContain("privatecustomer");
        var on = connectors.list(OWNER).get(0);
        assertThat(on.version()).isEqualTo(shared.version());
        assertThat(on.automatic()).isTrue();
        assertThat(on.terms()).containsExactly("nginx", "网关", "502");
        assertThat(connectors.available(READER)).singleElement().satisfies(source -> {
            assertThat(source.selection()).isEqualTo(selection(on));
            assertThat(source.queryIds()).isEqualTo(initial.queryIds()).doesNotContain("网关");
        });
        var off = connectors.automatic(OWNER, shared.id(), clear);
        assertThat(off.version()).isEqualTo(shared.version() + 1);
        assertThat(off.enabled()).isTrue();
        assertThat(off.automatic()).isFalse();
        assertThat(off.terms()).isEmpty();
        assertThat(connectors.current(READER, selection)).isFalse();
        assertThat(connectors.current(READER, selection(off))).isTrue();
        reject("EXTERNAL_VERSION_CONFLICT", () -> connectors.automatic(OWNER, shared.id(), clear));
        assertThat(calls).isOne();
        reject("EXTERNAL_VERSION_CONFLICT", () -> connectors.update(OWNER, shared.id(), save(ENDPOINT, KEY, 2L)));
        seedLegacyMetadata(off);
        var edited = connectors.update(OWNER, shared.id(), save(ENDPOINT, null, off.version()));
        assertThat(edited.enabled() || edited.automatic() || edited.trialPassed()).isFalse();
        assertThat(edited.terms()).isEmpty();
        assertThat(edited.lastTrialAt()).isNull();
        assertThat(connectors.available(READER)).isEmpty();
        reject("EXTERNAL_TRIAL_REQUIRED", () -> enable(edited));
        trial(edited);
        assertThat(headers).containsExactlyEntriesOf(Map.of("Authorization", "Bearer " + KEY));
        var enabled = enable(edited);
        seedLegacyMetadata(enabled);
        var revoked = connectors.enabled(OWNER, enabled.id(), enabled.version(), false);
        assertThat(revoked.automatic()).isFalse();
        assertThat(revoked.terms()).isEmpty();
        reject("EXTERNAL_TRIAL_REQUIRED", () -> enable(revoked));
    }

    private void seedLegacyMetadata(View view) {
        assertThat(db.update("""
                UPDATE ai_knowledge_connector SET automatic=1,allowed_terms='nginx,网关,502'
                WHERE id=? AND owner_user_id=? AND version=? AND enabled=1
                """, view.id(), OWNER, view.version())).isOne();
    }

    @Test
    void credentialsCannotFollowADestinationDatasetHeaderOrVersionChange() {
        var draft = create();
        var id = draft.id();
        String old = sealed(id);
        String other = "https://other.example.org/v1";
        reject("EXTERNAL_REBIND_REQUIRED", () -> connectors.update(OWNER, id, save(other, null, 1L)));
        reject("EXTERNAL_REBIND_REQUIRED", () -> connectors.update(OWNER, id,
                new Save("Guide", "", "HTTP_JSON", ENDPOINT, null, "API_KEY", "", null, true, true, 1L)));
        var mapping = new ConnectorFormat.Mapping(null, null, null, null, null, null, null, null, null, null,
                null, Map.of("filters.collection", "internal"));
        reject("EXTERNAL_REBIND_REQUIRED", () -> connectors.update(OWNER, id,
                new Save("Guide", "", "HTTP_JSON", ENDPOINT, null, "BEARER", "", mapping, true, true, 1L)));
        var dify = connectors.update(OWNER, id, new Save("Guide", "", "DIFY", other, "ops", "BEARER",
                "replacement-key", null, true, true, 1L));
        reject("EXTERNAL_REBIND_REQUIRED", () -> connectors.update(OWNER, id, new Save("Guide", "", "DIFY",
                other, "another", "BEARER", "", null, true, true, 2L)));
        assertThat(calls).isZero();
        response = () -> "{\"records\":[]}";
        trial(dify);
        assertThat(target.toString()).isEqualTo(other + "/datasets/ops/retrieve");
        assertThat(headers).containsExactlyEntriesOf(Map.of("Authorization", "Bearer replacement-key"));
        var shared = enable(dify);
        db.update("UPDATE ai_knowledge_connector SET dataset_id='changed' WHERE id=?", id);
        reject("EXTERNAL_INVALID_SECRET", () -> search(shared));
        db.update("UPDATE ai_knowledge_connector SET dataset_id='ops',sealed_secret=? WHERE id=?", old, id);
        reject("EXTERNAL_INVALID_SECRET", () -> search(shared));
        assertThat(calls).isOne();
        var revoked = connectors.enabled(OWNER, id, 3, false);
        assertThat(revoked.enabled() || revoked.secretConfigured()).isFalse();
    }

    @Test
    void onlyTheSelectedHeaderIsSentAndProviderEchoesNeverReachDtosOrAudits() {
        var draft = connectors.create(OWNER, new Save("Guide", "", "HTTP_JSON", ENDPOINT, null, "API_KEY",
                KEY, null, true, true, null));
        response = () -> "{\"items\":[{\"content\":\"" + KEY + "\"}]}";
        reject("EXTERNAL_INVALID_RESPONSE", () -> trial(draft));
        assertThat(headers).containsExactlyEntriesOf(Map.of("X-API-Key", KEY));
        assertThat(request).contains(QUERY).doesNotContain(KEY);
        response = () -> { throw new IllegalStateException(QUERY + KEY + ENDPOINT); };
        reject("EXTERNAL_UNAVAILABLE", () -> trial(draft));
        response = () -> RESPONSE;
        var anonymous = connectors.update(OWNER, draft.id(),
                new Save("Guide", "", "HTTP_JSON", ENDPOINT, null, "NONE", null, null, true, true, 1L));
        assertThat(anonymous.secretConfigured()).isFalse();
        trial(anonymous);
        assertThat(headers).isEmpty();
        reject("EXTERNAL_NOT_FOUND", () -> connectors.enabled(OWNER, KEY, 1, false));
        assertThat(audits()).contains("EXTERNAL_INVALID_RESPONSE", "EXTERNAL_UNAVAILABLE", "EXTERNAL_NOT_FOUND")
                .doesNotContain(KEY, QUERY, ENDPOINT, "private provider excerpt", "v2:");
    }

    @Test
    void rotationDuringSearchRejectsTheOldReplyAndRequiresANewTrialWithTheNewKey() {
        var shared = published();
        String old = sealed(shared.id());
        response = () -> {
            connectors.update(OWNER, shared.id(), save(ENDPOINT, "rotated-key", 2L));
            assertThat(live.getAsBoolean()).isFalse();
            return RESPONSE;
        };
        reject("EXTERNAL_NOT_APPROVED", () -> search(shared));
        assertThat(connectors.current(READER, selection(shared))).isFalse();
        var edited = connectors.list(OWNER).get(0);
        assertThat(edited.latencyMs()).isNull();
        assertThat(edited.failure()).isNull();
        response = () -> RESPONSE;
        trial(edited);
        assertThat(headers).containsEntry("Authorization", "Bearer rotated-key");
        var rotated = enable(edited);
        assertThat(search(rotated).items()).hasSize(1);
        db.update("UPDATE ai_knowledge_connector SET sealed_secret=? WHERE id=?", old, shared.id());
        reject("EXTERNAL_INVALID_SECRET", () -> search(rotated));
        assertThat(audits()).contains("EXTERNAL_NOT_APPROVED", "hits=1").doesNotContain(KEY, "rotated-key", QUERY);
    }

    @Test
    void supersededTrialsCannotPublishOrOverrideTheLatestFailure() {
        var draft = create();
        response = () -> {
            response = () -> { throw BusinessException.coded(502, "EXTERNAL_AUTH_FAILED"); };
            reject("EXTERNAL_AUTH_FAILED", () -> trial(draft));
            return RESPONSE;
        };
        reject("EXTERNAL_NOT_APPROVED", () -> trial(draft));
        assertThat(connectors.list(OWNER).get(0).failure()).isEqualTo("EXTERNAL_AUTH_FAILED");
        reject("EXTERNAL_TRIAL_REQUIRED", () -> enable(draft));
        response = () -> {
            connectors.update(OWNER, draft.id(), save(ENDPOINT, KEY, 1L));
            throw BusinessException.coded(429, "EXTERNAL_RATE_LIMITED");
        };
        reject("EXTERNAL_RATE_LIMITED", () -> trial(draft));
        var edited = connectors.list(OWNER).get(0);
        assertThat(edited.failure()).isNull();
        response = () -> RESPONSE;
        assertThat(trial(edited).connector().trialPassed()).isTrue();
    }

    @Test
    void cancellationAndRevocationAreCheckedBeforeDispatchAndOnReturn() {
        var shared = published();
        approved.set(false);
        reject("EXTERNAL_NOT_APPROVED", () -> search(shared));
        approved.set(true);
        reject("EXTERNAL_NOT_APPROVED", () -> connectors.search(READER, selection(shared), "gateway", 5, null, approved::get));
        new TransactionTemplate(manager).executeWithoutResult(status ->
                reject("EXTERNAL_TRANSACTION_ACTIVE", () -> search(shared)));
        assertThat(calls).isOne();
        response = () -> {
            approved.set(false);
            assertThat(live.getAsBoolean()).isFalse();
            return RESPONSE;
        };
        reject("EXTERNAL_NOT_APPROVED", () -> search(shared));
        approved.set(true);
        response = () -> {
            run.cancel();
            assertThat(live.getAsBoolean()).isFalse();
            return RESPONSE;
        };
        reject("EXTERNAL_CANCELLED", () -> search(shared));
        reject("EXTERNAL_CANCELLED", () -> search(shared));
        assertThat(calls).isEqualTo(3);
        assertThat(audits()).contains("EXTERNAL_CANCELLED", "EXTERNAL_NOT_APPROVED");
    }

    @Test
    void disabledActorsOwnersAndSourcesAreRecheckedAgainstDurableState() {
        var shared = published();
        for (long user : List.of(OWNER, READER)) {
            response = () -> {
                db.update("UPDATE sys_user SET status=0 WHERE id=?", user);
                assertThat(live.getAsBoolean()).isFalse();
                return RESPONSE;
            };
            reject("EXTERNAL_NOT_APPROVED", () -> search(shared));
            assertThat(connectors.current(READER, selection(shared))).isFalse();
            reject("EXTERNAL_INACTIVE", () -> connectors.available(user));
            db.update("UPDATE sys_user SET status=1 WHERE id=?", user);
        }
        response = () -> {
            connectors.enabled(OWNER, shared.id(), shared.version(), false);
            assertThat(live.getAsBoolean()).isFalse();
            return RESPONSE;
        };
        reject("EXTERNAL_NOT_APPROVED", () -> search(shared));
        reject("EXTERNAL_DISABLED", () -> search(shared));
        assertThat(calls).isEqualTo(4);
        assertThat(connectors.available(READER)).isEmpty();
    }

    @Test
    void rateLimitAndSustainedErrorsStopFurtherCallsWithoutRevokingCachedExcerpts() {
        var shared = published();
        response = () -> { throw BusinessException.coded(429, "EXTERNAL_RATE_LIMITED"); };
        reject("EXTERNAL_RATE_LIMITED", () -> search(shared));
        assertThat(connectors.current(READER, selection(shared))).isTrue();
        reject("EXTERNAL_RATE_LIMITED", () -> trial(shared));
        reject("EXTERNAL_RATE_LIMITED", () -> search(shared));
        assertThat(calls).isEqualTo(2);
        db.update("UPDATE ai_knowledge_connector SET retry_after_ms=0");
        response = () -> RESPONSE;
        search(shared);
        response = () -> { throw BusinessException.coded(504, "EXTERNAL_TIMEOUT"); };
        for (int i = 0; i < 3; i++) reject("EXTERNAL_TIMEOUT", () -> search(shared));
        reject("EXTERNAL_UNAVAILABLE", () -> search(shared));
        assertThat(calls).isEqualTo(6);
        assertThat(audits()).contains("EXTERNAL_RATE_LIMITED", "EXTERNAL_TIMEOUT", "elapsedMs=", "version=2", "hits=1")
                .doesNotContain("gateway", KEY, QUERY, "private provider excerpt", ENDPOINT);
        assertThat(db.queryForObject("""
                SELECT COUNT(*) FROM audit_log WHERE user_id=? AND action='AI_KNOWLEDGE_CONNECTOR_SEARCH'
                AND result='failed' AND resource_id=?
                """, Integer.class, READER, shared.id())).isEqualTo(6);
    }

    @Test
    void failedAuditRollsBackChangesAndBlocksProviderAdmission() {
        var draft = create();
        refuseAudit = "success";
        reject("EXTERNAL_UNAVAILABLE", () -> connectors.update(OWNER, draft.id(), save(ENDPOINT, "different", 1L)));
        assertThat(connectors.list(OWNER)).containsExactly(draft);
        refuseAudit = "pending";
        reject("EXTERNAL_UNAVAILABLE", () -> trial(draft));
        assertThat(calls).isZero();
        assertThat(audits()).contains("EXTERNAL_UNAVAILABLE");
    }

    @Test
    void racingEditsOfTheSameVersionHaveOnlyOneWinner() throws Exception {
        var draft = create();
        var gate = new CountDownLatch(1);
        Supplier<String> update = () -> {
            try {
                assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
                return selection(connectors.update(OWNER, draft.id(), save(ENDPOINT, "new-key", 1L)));
            } catch (BusinessException conflict) {
                return conflict.getMessage();
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
        };
        var a = CompletableFuture.supplyAsync(update);
        var b = CompletableFuture.supplyAsync(update);
        gate.countDown();
        assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(draft.id() + ":2", "EXTERNAL_VERSION_CONFLICT");
    }

    private static Save save(String endpoint, String key, Long version) {
        return new Save("Guide", "Shared guide", "HTTP_JSON", endpoint, null, "BEARER", key, null,
                true, true, version);
    }

    private View create() { return connectors.create(OWNER, save(ENDPOINT, KEY, null)); }
    private View enable(View view) { return connectors.enabled(OWNER, view.id(), view.version(), true); }
    private View published() { return enable(trial(create()).connector()); }
    private static String selection(View view) { return view.id() + ":" + view.version(); }

    private ConnectorDtos.TrialResult trial(View view) {
        return connectors.trial(OWNER, view.id(), view.version(), QUERY);
    }

    private ConnectorFormat.Page search(View view) {
        return connectors.search(READER, selection(view), "gateway", 5, run, approved::get);
    }

    private String sealed(String id) {
        return db.queryForObject("SELECT sealed_secret FROM ai_knowledge_connector WHERE id=?", String.class, id);
    }

    private String audits() {
        return db.queryForList("SELECT user_id,action,resource_id,detail,result FROM audit_log").toString();
    }

    private static void reject(String code, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOf(BusinessException.class).hasMessage(code);
    }
}
