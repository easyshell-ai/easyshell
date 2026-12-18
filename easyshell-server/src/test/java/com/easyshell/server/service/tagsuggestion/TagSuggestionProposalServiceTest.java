package com.easyshell.server.service.tagsuggestion;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ModelOutboundPolicy;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.config.WebMvcConfig;
import com.easyshell.server.controller.HostTagSuggestionController;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.CurrentUserArgumentResolver;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsService.ProbeEvidence;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TagSuggestionProposalServiceTest {
    private static final String PATH = "/api/v1/hosts/tag-suggestions";
    private static final String DB_HOST = "private-agent-db-generation-3";
    private static final String WEB_HOST = "private-agent-web-generation-2";
    private static final String BOTH_HOSTS = """
            {"agentIds":["private-agent-db-generation-3","private-agent-web-generation-2"]}""";
    private static final String EMPTY = "{\"candidates\":[]}";
    private static final Instant OBSERVED = Instant.parse("2026-01-01T05:00:00Z");
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final LinkedBlockingQueue<JsonNode> requests = new LinkedBlockingQueue<>();
    private final AtomicReference<Function<JsonNode, String>> answer =
            new AtomicReference<>(TagSuggestionProposalServiceTest::suggestDatabase);
    private final AtomicReference<Runnable> beforeReply = new AtomicReference<>(() -> {});
    private final AtomicReference<Runnable> duringTagLookup = new AtomicReference<>(() -> {});
    private final Map<String, String> configs = new ConcurrentHashMap<>();
    private HttpServer provider;
    private MockMvc mvc;
    private CountingJdbc jdbc;
    private TagSuggestionProposalInventory inventory;
    private HostFactsService facts;
    private TagSuggestionProposalStore store;
    private TransactionTemplate transactions;

    private static final class CountingJdbc extends JdbcTemplate {
        private final AtomicInteger statements = new AtomicInteger();

        CountingJdbc(DataSource source) { super(source); }

        @Override protected void applyStatementSettings(Statement statement) throws SQLException {
            super.applyStatementSettings(statement);
            statements.incrementAndGet();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new CountingJdbc(source);
        var manager = new DataSourceTransactionManager(source);
        transactions = new TransactionTemplate(manager);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        store = new TagSuggestionProposalStore(jdbc, json);
        facts = mock(HostFactsService.class);
        var users = mock(UserRepository.class);
        jdbc.update("INSERT INTO sys_user (id, username, password, role, status) VALUES (7, 'operator', 'hash', 'USER', 1)");
        when(users.findById(7L)).thenAnswer(request -> Optional.of(user(7L,
                jdbc.queryForObject("SELECT status FROM sys_user WHERE id = 7", Integer.class))));
        var access = new LiteUserAccess(users);
        var identities = new HostIdentityService(jdbc, mock(AgentRepository.class));
        var acl = new HostAclService(identities, users);

        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/api/chat", this::reply);
        provider.start();
        configs.put("ai.default.provider", "ollama");
        configs.put("ai.ollama.model", "suggestions-fixture");
        configs.put("ai.ollama.base-url", "http://127.0.0.1:" + provider.getAddress().getPort());
        var configRepository = mock(SystemConfigRepository.class);
        when(configRepository.findByConfigKey(anyString())).thenAnswer(call ->
                Optional.ofNullable(configs.get(call.getArgument(0))).map(value -> {
                    var config = new SystemConfig();
                    config.setConfigValue(value);
                    return config;
                }));
        var providerConfig = mock(AgenticConfigService.class);
        when(providerConfig.get(ModelOutboundPolicy.ALLOWLIST_KEY, "")).thenReturn("127.0.0.1/32");
        var policy = new ModelOutboundPolicy(providerConfig);
        var factory = new ChatModelFactory(configRepository, mock(CryptoUtils.class), providerConfig, null, null, policy);
        inventory = spy(new TagSuggestionProposalInventory(jdbc, access, acl, facts,
                new TagSuggestionApplicationStore(jdbc)));
        doAnswer(call -> {
            duringTagLookup.get().run();
            return call.callRealMethod();
        }).when(inventory).existingTags(anyList());
        var service = new TagSuggestionProposalService(inventory,
                new TagSuggestionProposalModel(factory, configRepository, json), store, manager);
        var currentUser = new CurrentUserArgumentResolver(access);
        List<HttpMessageConverter<?>> converters = new ArrayList<>();
        new WebMvcConfig(currentUser).extendMessageConverters(converters);
        mvc = MockMvcBuilders.standaloneSetup(new HostTagSuggestionController(service))
                .setCustomArgumentResolvers(currentUser)
                .setMessageConverters(converters.toArray(HttpMessageConverter<?>[]::new))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        insertHost(DB_HOST, "Prod-Db01", 3, null);
        insertHost(WEB_HOST, "web-01", 2, null);
        jdbc.update("INSERT INTO tag (id, name, color) VALUES (43, 'Database', '#654321')");
        jdbc.update("INSERT INTO tag (id, name, color) VALUES (44, 'Private credential sk-live-secret', '#abcdef')");
        jdbc.update("INSERT INTO agent_tag (agent_id, tag_id) VALUES (?, 43), (?, 44)", DB_HOST, DB_HOST);
        when(facts.readCurrentEvidence(Map.of(DB_HOST, 3L, WEB_HOST, 2L))).thenReturn(Map.of(DB_HOST,
                Map.of("OS", new ProbeEvidence(99, "2", OBSERVED, OBSERVED.plusSeconds(90), Map.of(
                        "distributionId", "ubuntu", "arch", "x86_64", "ip", "192.0.2.15",
                        "versionId", "not-in-outbound-schema", "rawOutput", "fixture-raw-secret")))));
    }

    @AfterEach
    void stopProvider() {
        if (provider != null) provider.stop(0);
    }

    @Test
    void eachAuthorizationReadsTheWholeSelectionAtConstantCostIncludingRegisteredOfflineHosts() {
        var ids = new ArrayList<>(List.of(WEB_HOST, DB_HOST));
        for (int i = 2; i < TagSuggestionProposalService.MAX_HOSTS; i++) {
            String id = "offline-" + i;
            insertHost(id, "web", i, null);
            ids.add(id);
        }
        for (var selection : List.of(List.of(DB_HOST), ids)) {
            jdbc.statements.set(0);
            var selected = inventory.authorizedHosts(7, selection);
            assertThat(selected.keySet()).containsExactlyElementsOf(selection);
            // Includes the initial actor check and the independent account check in HostAclService.
            assertThat(jdbc.statements.get()).isEqualTo(4);
            jdbc.statements.set(0);
            inventory.requireUnchanged(7, selected);
            assertThat(jdbc.statements.get()).isEqualTo(4);
        }
    }

    @Test
    void oneNameQueryMapsEachCandidateUsingDatabaseEqualityAndKeepsTheStoredSpelling() throws Exception {
        jdbc.update("INSERT INTO tag(id,name,color) VALUES(45,'Web','#123456')");
        assertThat(inventory.existingTags(List.of("database", "Database"))).containsOnlyKeys("Database");
        jdbc.execute("ALTER TABLE tag ALTER COLUMN name VARCHAR_IGNORECASE(64) NOT NULL");
        var names = List.of("Web", "missing", "database", "db", "worker", "Database", "WEB", "edge");
        jdbc.statements.set(0);
        assertThat(inventory.existingTags(List.of())).isEmpty();
        assertThat(jdbc.statements.get()).isZero();
        var tags = inventory.existingTags(names);
        assertThat(jdbc.statements.get()).isOne();
        var database = new TagSuggestionProposal.ExistingTag(43, "Database", "#654321");
        var web = new TagSuggestionProposal.ExistingTag(45, "Web", "#123456");
        assertThat(tags).isEqualTo(Map.of("Web", web, "WEB", web, "database", database, "Database", database));

        answer.set(input -> {
            var host = input.at("/hosts/0");
            return """
                    {"candidates":[{"name":"database","hosts":[{"hostRef":"%1$s","evidenceRefs":["%2$s"]}]},
                                   {"name":"missing","hosts":[{"hostRef":"%1$s","evidenceRefs":["%2$s"]}]},
                                   {"name":"Web","hosts":[{"hostRef":"%1$s","evidenceRefs":["%2$s"]}]}]}"""
                    .formatted(host.path("hostRef").asText(), host.at("/evidence/0/ref").asText());
        });
        var response = generate(BOTH_HOSTS).andExpect(status().isOk()).andReturn().getResponse();
        String id = json.readTree(response.getContentAsString()).at("/data/proposalId").asText();
        var candidates = store.find(id, 7).candidates();
        assertThat(candidates).extracting(TagSuggestionProposal.Candidate::name).containsExactly("database", "missing", "Web");
        assertThat(candidates).extracting(TagSuggestionProposal.Candidate::existingTag).containsExactly(database, null, web);
        verify(inventory).existingTags(List.of("database", "missing", "Web"));
    }

    @Test
    void postSendsOnlyLocalReferencesAndStoresServerReconstructedEvidenceWithoutMutatingTagsOrTasks() throws Exception {
        var before = domainCounts();
        var result = generate(BOTH_HOSTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.candidates[0].existingTag.id").value(43))
                .andExpect(jsonPath("$.data.candidates[0].existingTag.name").value("Database"))
                .andExpect(jsonPath("$.data.candidates[0].existingTag.color").value("#654321"))
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].agentId").value(DB_HOST))
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].generation").value(3))
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].evidence[0].kind").value("FACT"))
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].evidence[0].source").value("OS_RELEASE"))
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].evidence[0].observedAt").value(OBSERVED.toString()))
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].evidence[1].kind").value("NAME_CLUE"))
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].evidence[1].observedAt").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].evidence[2].kind").value("EXISTING_TAG"))
                .andReturn();
        var api = json.readTree(result.getResponse().getContentAsString()).path("data");
        String id = api.path("proposalId").asText();
        assertThat(UUID.fromString(id).toString()).isEqualTo(id);
        String candidateId = api.at("/candidates/0/candidateId").asText();
        assertThat(UUID.fromString(candidateId).toString()).isEqualTo(candidateId);
        assertThat(store.find(id, 7)).isEqualTo(json.treeToValue(api, TagSuggestionProposal.class));
        assertThat(store.find(id, 8)).isNull();
        assertThat(store.find("not-a-canonical-uuid", 7)).isNull();
        assertThat(jdbc.queryForObject("SELECT expires_at FROM host_tag_suggestion_proposal WHERE id = ?",
                LocalDateTime.class, id).toInstant(ZoneOffset.UTC)).isEqualTo(Instant.parse(api.path("expiresAt").asText()));
        assertThat(jdbc.queryForObject("SELECT proposal_json FROM host_tag_suggestion_proposal WHERE id = ?",
                String.class, id)).doesNotContain("hostRef", "evidenceRefs");
        assertThat(domainCounts()).isEqualTo(before);
        verify(facts).readCurrentEvidence(Map.of(DB_HOST, 3L, WEB_HOST, 2L));
        verifyNoMoreInteractions(facts);

        assertThat(requests).hasSize(1);
        JsonNode wire = requests.remove();
        assertThat(wire.path("model").asText()).isEqualTo("suggestions-fixture");
        assertThat(wire.path("stream").asBoolean()).isFalse();
        assertThat(wire.path("tools").isMissingNode() || wire.path("tools").isEmpty()).isTrue();
        var inputs = wire.path("messages");
        assertThat(inputs).hasSize(2);
        assertThat(inputs.get(1).path("role").asText()).isEqualTo("user");
        var input = fixtureInput(wire);
        String first = input.at("/hosts/0/hostRef").asText();
        String second = input.at("/hosts/1/hostRef").asText();
        assertThat(first).isNotEmpty().isNotEqualTo(second);
        assertThat(input).isEqualTo(json.readTree("""
                {"hosts":[{"hostRef":"h1","evidence":[
                  {"ref":"h1-e1","kind":"FACT","key":"distributionId","value":"ubuntu"},
                  {"ref":"h1-e2","kind":"NAME_CLUE","key":"hostname","value":"prod-db"},
                  {"ref":"h1-e3","kind":"EXISTING_TAG","key":"tag","value":"Database"}]},
                  {"hostRef":"h2","evidence":[{"ref":"h2-e1","kind":"NAME_CLUE","key":"hostname","value":"web"}]}]}
                """.replace("h1", first).replace("h2", second)));
    }

    @Test
    void disabledAndUnavailableHaveDistinctCodesAndNoProposalOrOutboundRequest() throws Exception {
        configs.put("ai.enabled", "false");
        generate(BOTH_HOSTS).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_DISABLED"));
        verifyNoInteractions(facts);

        configs.put("ai.enabled", "true");
        configs.put("ai.default.provider", "not-configured");
        generate(BOTH_HOSTS).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_UNAVAILABLE"));
        assertThat(requests).isEmpty();
        assertThat(count("host_tag_suggestion_proposal")).isZero();
    }

    @Test
    void crossHostEvidenceFailsTheEntireResponseAndEmptyCandidatesAreDurable() throws Exception {
        answer.set(input -> """
                {"candidates":[{"name":"Database","hosts":[{"hostRef":"%s","evidenceRefs":["%s"]}]}]}"""
                .formatted(input.at("/hosts/0/hostRef").asText(), input.at("/hosts/1/evidence/0/ref").asText()));
        generate(BOTH_HOSTS).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_INVALID_RESPONSE"));
        assertThat(count("host_tag_suggestion_proposal")).isZero();
        answer.set(input -> EMPTY);
        generate(BOTH_HOSTS).andExpect(status().isOk()).andExpect(jsonPath("$.data.candidates").isEmpty());
        assertThat(count("host_tag_suggestion_proposal")).isEqualTo(1);
        assertThat(requests).hasSize(2);
    }

    @Test
    void referencesFromAnEarlierRequestAreNotValidOnTheSameSelection() throws Exception {
        generate(BOTH_HOSTS).andExpect(status().isOk());
        String prior = suggestDatabase(fixtureInput(requests.remove()));
        answer.set(input -> prior);
        generate(BOTH_HOSTS).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_INVALID_RESPONSE"));
        assertThat(count("host_tag_suggestion_proposal")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"deleting", "generation", "retired"})
    void aScopeChangeWhileBuildingInputPreventsTheProviderCall(String change) throws Exception {
        when(facts.readCurrentEvidence(Map.of(DB_HOST, 3L, WEB_HOST, 2L))).thenAnswer(call -> {
            switch (change) {
                case "deleting" -> jdbc.update("UPDATE agent SET lifecycle_state = 'DELETING' WHERE id = ?", DB_HOST);
                case "generation" -> jdbc.update("UPDATE host_identity SET generation = 4 WHERE agent_id = ?", WEB_HOST);
                case "retired" -> jdbc.update("UPDATE host_identity SET active = 0 WHERE agent_id = ?", WEB_HOST);
                default -> throw new AssertionError(change);
            }
            return Map.of();
        });
        generate(BOTH_HOSTS).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_HOST_CHANGED"));
        assertThat(count("host_tag_suggestion_proposal")).isZero();
        assertThat(requests).isEmpty();
    }

    @Test
    void outboundCluesRetainWholeMeaningsAndOnlyV2ServiceProofIsRuntime() throws Exception {
        jdbc.update("UPDATE agent SET hostname = 'production.not-production.private.test' WHERE id = ?", WEB_HOST);
        jdbc.update("INSERT INTO tag (id, name) VALUES (45, 'not-production'), (46, 'Production Database')");
        jdbc.update("INSERT INTO agent_tag (agent_id, tag_id) VALUES (?, 45), (?, 45), (?, 46)", DB_HOST, WEB_HOST, WEB_HOST);
        when(facts.readCurrentEvidence(Map.of(DB_HOST, 3L, WEB_HOST, 2L))).thenReturn(Map.of(
                DB_HOST, Map.of("SERVICES", new ProbeEvidence(101, "1", OBSERVED, OBSERVED.plusSeconds(90),
                        Map.of("mysqlUnitState", "running", "mysqlServerRunning", "true"))),
                WEB_HOST, Map.of("SERVICES", new ProbeEvidence(102, "2", OBSERVED, OBSERVED.plusSeconds(90),
                        Map.of("mysqlServerRunning", "false")))));
        answer.set(input -> """
                {"candidates":[{"name":"Database","hosts":[{"hostRef":"%s","evidenceRefs":["%s","%s"]}]}]}"""
                .formatted(input.at("/hosts/1/hostRef").asText(), input.at("/hosts/1/evidence/0/ref").asText(),
                        input.at("/hosts/1/evidence/1/ref").asText()));

        generate(BOTH_HOSTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].evidence[0].source").value("SYSTEMD"))
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].evidence[0].value").value("false"))
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].evidence[1].value").value("Production Database"));
        var input = fixtureInput(requests.remove());
        assertThat(input.at("/hosts/0/evidence")).hasSize(2);
        assertThat(input.at("/hosts/1/evidence")).hasSize(2);
        assertThat(input.toString()).doesNotContain("not-production", "mysqlUnitState", "\"true\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"generation", "deleting", "actor"})
    void authorizationAndIdentityAreRecheckedForAllSelectedHostsAfterTheProviderReturns(String change) throws Exception {
        beforeReply.set(() -> {
            // The model doesn't cite WEB_HOST; scope must still be revalidated as a whole.
            switch (change) {
                case "generation" -> jdbc.update("UPDATE host_identity SET generation = 4 WHERE agent_id = ?", WEB_HOST);
                case "deleting" -> jdbc.update("UPDATE agent SET lifecycle_state = 'DELETING' WHERE id = ?", WEB_HOST);
                case "actor" -> jdbc.update("UPDATE sys_user SET status = 0 WHERE id = 7");
                default -> throw new AssertionError(change);
            }
        });
        var result = generate(BOTH_HOSTS);
        if ("actor".equals(change)) {
            result.andExpect(status().isForbidden());
        } else {
            result.andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_HOST_CHANGED"));
        }
        assertThat(count("host_tag_suggestion_proposal")).isZero();
        assertThat(requests).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"generation", "actor", "registration"})
    void driftWhileResolvingExistingTagCannotProduceAProposal(String change) throws Exception {
        duringTagLookup.set(() -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            switch (change) {
                case "generation" -> jdbc.update("UPDATE host_identity SET generation = 4 WHERE agent_id = ?", DB_HOST);
                case "actor" -> jdbc.update("UPDATE sys_user SET status = 0 WHERE id = 7");
                case "registration" -> jdbc.update("UPDATE agent SET registered_at = NULL WHERE id = ?", DB_HOST);
                default -> throw new AssertionError(change);
            }
        });
        var result = generate(BOTH_HOSTS);
        if ("actor".equals(change)) {
            result.andExpect(status().isForbidden());
        } else {
            result.andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_HOST_CHANGED"));
        }
        assertThat(requests).hasSize(1);
        assertThat(count("host_tag_suggestion_proposal")).isZero();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"  "})
    void neverRegisteredAllocationWithAnActiveIdentityCannotBeSentToTheModel(String version) throws Exception {
        jdbc.update("UPDATE agent SET registered_at = NULL, agent_version = ? WHERE id = ?", version, WEB_HOST);
        generate(BOTH_HOSTS).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_HOST_CHANGED"));
        assertThat(requests).isEmpty();
        assertThat(count("host_tag_suggestion_proposal")).isZero();
        verifyNoInteractions(facts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"heartbeat", "version"})
    void legacyHostWithoutRegisteredAtCanUseItsHeartbeatOrVersion(String evidence) throws Exception {
        jdbc.update("UPDATE agent SET registered_at = NULL WHERE id = ?", DB_HOST);
        if ("heartbeat".equals(evidence)) {
            jdbc.update("UPDATE agent SET last_heartbeat = CURRENT_TIMESTAMP WHERE id = ?", DB_HOST);
        } else {
            jdbc.update("UPDATE agent SET agent_version = '1.2.56' WHERE id = ?", DB_HOST);
        }

        generate(BOTH_HOSTS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.candidates[0].hosts[0].agentId").value(DB_HOST));
        assertThat(requests).hasSize(1);
        assertThat(count("host_tag_suggestion_proposal")).isEqualTo(1);
    }

    @Test
    void busyActorLockReturnsRetryableConflictWithoutPersisting() throws Exception {
        transactions.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT status FROM sys_user WHERE id = 7 FOR UPDATE", Integer.class);
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> generate(BOTH_HOSTS)
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_BUSY")));
        });
        assertThat(count("host_tag_suggestion_proposal")).isZero();
        generate(BOTH_HOSTS).andExpect(status().isOk());
    }

    @Test
    void ineligibleSelectionsAreRejectedBeforeTheProviderAndAccountCanBeMissing() throws Exception {
        generate(BOTH_HOSTS.replace(WEB_HOST, DB_HOST)).andExpect(status().isBadRequest());
        generate("{\"agentIds\":[" + String.join(",", IntStream.rangeClosed(1, 21)
                .mapToObj(id -> "\"host-" + id + "\"").toList()) + "]}").andExpect(status().isBadRequest());
        generate("{\"agentIds\":[123]}").andExpect(status().isBadRequest());
        generate("{\"agentIds\":[]}").andExpect(status().isBadRequest());
        generate("{broken").andExpect(status().isBadRequest());
        generate("{\"agentIds\":[\"missing\"]}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_HOST_CHANGED"));
        generate(BOTH_HOSTS.replace(WEB_HOST, "Private-agent-web-generation-2")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TAG_SUGGESTIONS_HOST_CHANGED"));
        jdbc.update("UPDATE agent SET lifecycle_state = 'DELETING' WHERE id = ?", WEB_HOST);
        generate(BOTH_HOSTS).andExpect(status().isConflict());
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BOTH_HOSTS))
                .andExpect(status().isUnauthorized());
        assertThat(count("host_tag_suggestion_proposal")).isZero();
        assertThat(requests).isEmpty();
        verifyNoInteractions(facts);
    }

    @Test
    void storeFindKeepsExpiredProposalsActorScoped() {
        var expired = new TagSuggestionProposal(UUID.randomUUID().toString(), Instant.now().minusSeconds(60), List.of());
        store.insert(7, expired);
        assertThat(store.find(expired.proposalId(), 7)).isEqualTo(expired);
        assertThat(store.find(expired.proposalId(), 1)).isNull();
    }

    @Test
    void cleanupSkipsLockedProposalsIsBoundedAndDoesNotDeleteApplicationReceipts() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var locked = new TagSuggestionProposal(UUID.randomUUID().toString(), now.minusSeconds(90), List.of());
        var current = new TagSuggestionProposal(UUID.randomUUID().toString(), now.plusSeconds(90), List.of());
        store.insert(7, locked);
        store.insert(7, current);
        IntStream.range(0, 34).forEach(index ->
                store.insert(7, new TagSuggestionProposal(UUID.randomUUID().toString(), now.minusSeconds(60), List.of())));
        String receipt = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO host_tag_suggestion_application (id, proposal_id, actor_id, selection_digest, expires_at)
                VALUES (?, ?, 7, ?, ?)
                """, receipt, locked.proposalId(), "a".repeat(64), LocalDateTime.ofInstant(current.expiresAt(), ZoneOffset.UTC));

        transactions.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT id FROM host_tag_suggestion_proposal WHERE id = ? FOR UPDATE",
                    String.class, locked.proposalId());
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                int deleted = transactions.execute(update -> store.pruneExpired(now));
                assertThat(deleted).isEqualTo(32);
            });
            assertThat(store.find(locked.proposalId(), 7)).isEqualTo(locked);
        });
        assertThat(count("host_tag_suggestion_proposal")).isEqualTo(4);
        int remaining = transactions.execute(update -> store.pruneExpired(now));
        assertThat(remaining).isEqualTo(3);
        assertThat(store.find(locked.proposalId(), 7)).isNull();
        assertThat(store.find(current.proposalId(), 7)).isEqualTo(current);
        assertThat(jdbc.queryForObject("SELECT proposal_id FROM host_tag_suggestion_application WHERE id = ?",
                String.class, receipt)).isEqualTo(locked.proposalId());
    }

    private ResultActions generate(String body) throws Exception {
        return mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body)
                .principal(UsernamePasswordAuthenticationToken.authenticated(7L, null, List.of())));
    }

    private void reply(HttpExchange request) throws IOException {
        try (request) {
            var wire = json.readTree(request.getRequestBody());
            requests.add(wire);
            beforeReply.get().run();
            byte[] response = json.writeValueAsBytes(Map.of(
                    "model", "suggestions-fixture", "created_at", "2026-01-01T00:00:00Z",
                    "message", Map.of("role", "assistant", "content", answer.get().apply(fixtureInput(wire))), "done", true,
                    "prompt_eval_count", 1, "eval_count", 1));
            request.getResponseHeaders().set("Content-Type", "application/json");
            request.sendResponseHeaders(200, response.length);
            request.getResponseBody().write(response);
        }
    }

    private JsonNode fixtureInput(JsonNode wire) throws IOException {
        return json.readTree(wire.at("/messages/1/content").asText());
    }

    private static String suggestDatabase(JsonNode input) {
        var host = input.at("/hosts/0");
        return """
                {"candidates":[{"name":"Database","hosts":[{"hostRef":"%s","evidenceRefs":["%s","%s","%s"]}]}]}"""
                .formatted(host.path("hostRef").asText(), host.at("/evidence/0/ref").asText(),
                        host.at("/evidence/1/ref").asText(), host.at("/evidence/2/ref").asText());
    }

    private void insertHost(String id, String hostname, long generation, String lifecycle) {
        jdbc.update("""
                INSERT INTO agent (id, hostname, ip, status, lifecycle_state, registered_at)
                VALUES (?, ?, '192.0.2.15', 0, ?, CURRENT_TIMESTAMP)
                """, id, hostname, lifecycle);
        jdbc.update("INSERT INTO host_identity (agent_id, generation, active) VALUES (?, ?, true)", id, generation);
    }

    private List<Integer> domainCounts() {
        return List.of(count("tag"), count("agent_tag"), count("task"), count("job"));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private static User user(long id, int status) {
        var user = new User();
        user.setId(id);
        user.setStatus(status);
        user.setUsername("operator");
        return user;
    }
}
