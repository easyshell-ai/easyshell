package com.easyshell.server.ai.activity;

import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.AiMessageContextRepository.Entry;
import com.easyshell.server.ai.context.AiMessageContextRepository.State;
import com.easyshell.server.ai.usage.ActualUsageRecorder.Observation;
import com.easyshell.server.ai.usage.ActualUsageRecorder.Outcome;
import com.easyshell.server.ai.usage.JdbcActualUsageRecorder;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CollaborationSiteReadersTest {
    private static final long ALICE = 801L;
    private static final long BOB = 802L;
    private static final String PRIVATE = "PRIVATE_MATERIAL";
    private static final String SESSION = "PRIVATE_MATERIAL_session";
    private static final Instant START = Instant.parse("2026-12-13T16:00:00Z");
    private static final Instant END = Instant.parse("2026-12-14T16:00:00Z");
    private static final Instant LAST = END.minusNanos(1_000);
    private static final Instant NOW = Instant.parse("2026-12-15T01:00:00Z");
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private SiteRecords site;

    @BeforeEach
    void create() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source);
        db.update("""
                INSERT INTO sys_user(id,username,password,role,status) VALUES
                (801,'alice','PRIVATE_MATERIAL','viewer',1),(802,'bob','PRIVATE_MATERIAL','viewer',1)
                """);
        var users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            var user = new User();
            user.setId(id);
            user.setStatus(db.queryForObject("SELECT status FROM sys_user WHERE id=?", Integer.class, id));
            return Optional.of(user);
        });
        site = new SiteRecords(new LiteUserAccess(users), new DataSourceTransactionManager(source),
                List.of(new ChatTurnSiteReader(db), new AuditSiteReader(db), new UsageSiteReader(db),
                        new ModelSiteReader(db), new ExtensionSiteReader(db)),
                Clock.fixed(NOW, ZoneOffset.UTC), "Asia/Shanghai");
    }

    @AfterEach
    void shutdown() { db.execute("SHUTDOWN"); }

    @Test
    void onlyTheEffectiveAnswerSurvivesRevertRestoreAndCommit() {
        session(SESSION);
        turn(1, SESSION, ALICE, START);
        turn(2, SESSION, BOB, LAST);
        turn(3, SESSION, ALICE, END);
        turn(4, SESSION, ALICE, START.minusNanos(1_000));
        db.update("""
                INSERT INTO ai_chat_notification(id,user_id,session_id,kind,title,body,dedupe_key)
                VALUES('n',801,?,'CHAT','PRIVATE_MATERIAL','PRIVATE_MATERIAL','dedupe')
                """, SESSION);
        var first = search("CHAT_TURN", Map.of());
        assertThat(first.at("/counts/total").asInt()).isEqualTo(2);
        assertThat(first.at("/items/0/operatedBy").asLong()).isEqualTo(BOB);
        assertThat(first.at("/items/0/startedAt").asText()).isEqualTo(LAST.toString());
        assertThat(first.at("/items/1/operatedBy").asLong()).isEqualTo(ALICE);
        assertThat(first.at("/items/1/startedAt").asText()).isEqualTo(START.toString());
        assertThat(search("CHAT_TURN", Map.of("operatorFilter", "ME")).at("/counts/total").asInt()).isOne();
        assertThat(search("CHAT_TURN", Map.of("operatorFilter", "SPECIFIC", "operatorId", ALICE))
                .at("/items/0/ref").asText()).isEqualTo("chat_turn:1");

        var contexts = new AiMessageContextRepository(db);
        var initial = new State(SESSION, 0, null, null, null, null);
        var entries = List.of(new Entry(SESSION, 1), new Entry(SESSION, 2));
        contexts.initialize(initial, entries, ALICE, "INITIAL");
        var reverted = contexts.advance(initial, entries.subList(0, 1), 0L, ALICE, "REVERT");
        var visible = search("CHAT_TURN", Map.of("status", "COMPLETED"));
        assertThat(visible.at("/counts/total").asInt()).isOne();
        assertThat(visible.at("/items/0/ref").asText()).isEqualTo("chat_turn:1");
        unavailable("chat_turn:2");
        var restored = contexts.advance(reverted, entries, null, ALICE, "RESTORE");
        assertThat(site.read(BOB, "chat_turn:2")).containsEntry("operatedBy", BOB);
        var removed = contexts.advance(restored, List.of(), restored.revision(), ALICE, "REVERT");
        contexts.advance(removed, List.of(), null, ALICE, "COMMIT");
        assertThat(search("CHAT_TURN", Map.of()).at("/counts/total").asInt()).isZero();
        unavailable("chat_turn:1");
        unavailable("chat_turn:2");
        db.update("DELETE FROM ai_chat_context_state WHERE session_id=?", SESSION);
        unavailable("chat_turn:1");
    }

    @Test
    void noFallbackToAnEarlierAttemptOrAnotherSessionsMessageOrPrivateContext() throws NoSuchAlgorithmException {
        for (int i = 1; i <= 12; i++) {
            session("s" + i);
            turn(i, "s" + i, ALICE, START);
        }
        db.update("UPDATE ai_chat_message SET session_id='s2' WHERE id=1");
        db.update("UPDATE ai_chat_message SET role='system' WHERE id=2");
        db.update("UPDATE ai_chat_message SET tool_call_id='PRIVATE_MATERIAL' WHERE id=3");
        db.update("UPDATE ai_chat_session SET parent_session_id='s2' WHERE id='s4'");
        db.update("UPDATE ai_chat_session SET workspace_cluster_id=42 WHERE id='s5'");
        db.update("UPDATE ai_chat_session SET archived_at=? WHERE id='s6'", StorageTime.encode(START));
        var digest = MessageDigest.getInstance("SHA-256").digest(PRIVATE.getBytes(StandardCharsets.UTF_8));
        db.update("""
                INSERT INTO ai_chat_source_context(id,session_id,user_id,kind,title,content,content_digest)
                VALUES('src','s7',801,'NOTE','PRIVATE_MATERIAL',?,?)
                """, PRIVATE, HexFormat.of().formatHex(digest));
        db.update("""
                INSERT INTO ai_chat_attachment(id,original_name,media_type,size_bytes,uploader_user_id,
                        session_id,message_id,extracted_text,created_at)
                VALUES('a','PRIVATE_MATERIAL','text/plain',5,801,'s8',8,'PRIVATE_MATERIAL',?)
                """, StorageTime.encode(START));
        var contexts = new AiMessageContextRepository(db);
        contexts.initialize(new State("s9", 0, null, "s2", 2L, "THROUGH"),
                List.of(new Entry("s9", 9)), ALICE, "FORK");
        contexts.initialize(new State("s10", 0, null, null, null, null),
                List.of(new Entry("s10", 10), new Entry("s10", 2)), ALICE, "INITIAL");
        db.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,assistant_message_id)
                VALUES('retry','PRIVATE_MATERIAL_turn11','s11',2,'COMPLETED',NULL)
                """);
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(13,'s12','assistant','PRIVATE_MATERIAL')
                """);
        db.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,assistant_message_id)
                VALUES('latest','PRIVATE_MATERIAL_turn12','s12',2,'COMPLETED',13)
                """);
        db.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,run_id,status)
                VALUES('s12',42,1,801,'PRIVATE_MATERIAL_run12','COMPLETED')
                """);
        var page = search("CHAT_TURN", Map.of());
        assertThat(page.at("/counts/total").asLong()).isOne();
        assertThat(page.at("/items/0/ref").asText()).isEqualTo("chat_turn:13");
        assertThat(page.at("/items/0").has("operatedBy")).isFalse();
        assertThat(search("CHAT_TURN", Map.of("operatorFilter", "SPECIFIC", "operatorId", ALICE))
                .at("/counts/total").asInt()).isZero();
        for (int i = 1; i <= 12; i++) unavailable("chat_turn:" + i);
        db.update("""
                INSERT INTO ai_project_knowledge(id,kind,origin_session_id,title,body,created_by)
                VALUES('note','NOTE','s12','PRIVATE_MATERIAL','PRIVATE_MATERIAL',801)
                """);
        unavailable("chat_turn:13");
        db.update("DELETE FROM ai_project_knowledge WHERE id='note'");
        db.update("DELETE FROM ai_chat_message WHERE id=13");
        unavailable("chat_turn:13");
        unavailable("chat_turn:12");
    }

    @Test
    void auditUsesOnlyRecordedActionResourcePairsAndDoesNotAttributeAutomatedDeliveryToTheOwner() {
        audit(1, "TERMINAL_COMMAND", "agent", "success", START);
        audit(2, "FILE_UPLOAD", "FILE", "failure", LAST);
        audit(3, "SECURITY_NOTIFICATION_RESULT", "host_security_notification", "delivered", START);
        audit(4, "SCHEDULED_REPORT_NOTIFY", "ai_inspect_report", "partial", START);
        audit(5, "UPDATE_CONFIG", "system_config", "success", START);
        audit(6, "UPDATE_AI_CONFIG", "ai_config", PRIVATE, START);
        audit(7, "MONITOR_ACK_UNKNOWN", "monitor_delivery", "success", END);
        audit(8, "FILE_DOWNLOAD", "FILE", "success", START.minusNanos(1_000));
        audit(9, "AI_MCP_TOOL_GRANT", "ai_extension", "success", START);
        audit(10, "AI_OPS_REPAIR_REVOKE", "ai_ops_authorization", "success", START);
        audit(11, "FILE_UPLOAD", "ai_ops_authorization", "success", START);
        audit(12, "AI_AUTO_APPROVE_POLICY", "user", "success", START);
        audit(13, "AI_CHAT", "ai_chat_session", "success", START);
        audit(14, "FILE_PRIVATE_MATERIAL", "FILE", "success", START);
        audit(15, "TERMINAL_CLOSE", "agent", "success", null);
        var page = search("AUDIT", Map.of());
        assertThat(page.at("/counts/total").asInt()).isEqualTo(6);
        assertThat(page.at("/items/0/startedAt").asText()).isEqualTo(LAST.toString());
        assertThat(page.at("/items/0/action").asText()).isEqualTo("FILE_UPLOAD");
        assertThat(site.read(BOB, "audit:1")).containsEntry("status", "RECORDED")
                .containsEntry("missing", Map.of("executionResult", "NOT_RECORDED"));
        assertThat(site.read(BOB, "audit:3")).containsEntry("status", "DELIVERED").doesNotContainKey("operatedBy");
        assertThat(site.read(BOB, "audit:6")).containsEntry("status", "UNKNOWN");
        assertThat(search("AUDIT", Map.of("operatorFilter", "ME")).at("/counts/total").asInt()).isZero();
        assertThat(search("AUDIT", Map.of("operatorFilter", "SPECIFIC", "operatorId", ALICE))
                .at("/counts/total").asInt()).isEqualTo(4);
        assertThat(search("AUDIT", Map.of("status", "FAILED")).at("/items/0/ref").asText()).isEqualTo("audit:2");
        for (int i = 9; i <= 15; i++) unavailable("audit:" + i);
    }

    @Test
    void sameDayUsageReviewExcludesItsOwnModelCallsButRechecksEarlierObservations() {
        var anchor = NOW.minusSeconds(30);
        Map<String, Object> query = Map.of("domain", "MODEL_USAGE", "period", Map.of("kind", "TODAY"));
        usage("earlier", anchor.minusNanos(1_000), Outcome.REPORTED, 23L, 7L);
        JsonNode before = json.valueToTree(site.searchForTurn(BOB, query, "Asia/Shanghai", anchor));
        assertThat(before.at("/counts/inputTokens").asLong()).isEqualTo(23);
        usage("answer", anchor, Outcome.REPORTED, 100L, 10L);
        usage("answer-again", anchor.plusSeconds(1), Outcome.UNKNOWN, null, null);
        JsonNode after = json.valueToTree(site.searchForTurn(BOB, query, "Asia/Shanghai", anchor));
        assertThat(after.get("asOf").asText()).isEqualTo(NOW.toString());
        assertThat(after.get("counts")).isEqualTo(before.get("counts"));
        assertThat(after.get("items")).isEqualTo(before.get("items"));
        assertThat(json.valueToTree(site.search(BOB, query, "Asia/Shanghai")).at("/counts/total").asInt()).isEqualTo(3);
        db.update("DELETE FROM ai_chat_actual_usage WHERE invocation_id='earlier'");
        JsonNode withdrawn = json.valueToTree(site.searchForTurn(BOB, query, "Asia/Shanghai", anchor));
        assertThat(withdrawn.at("/counts/total").asInt()).isZero();
    }

    @Test
    void usageKeepsUtcPrecisionOpaqueReferencesAndUnknownTotalsAcrossPages() {
        session(SESSION);
        usage("chat:f9bd438d-0ece-4400-ba8e-9e2beb92aaee", START, Outcome.REPORTED, 23L, 7L);
        usage(PRIVATE + ":a", LAST, Outcome.UNKNOWN, null, null);
        usage("provider/secret", LAST, Outcome.RUNNING, null, null);
        usage("password=PRIVATE_MATERIAL", LAST, Outcome.NOT_SENT, null, null);
        usage("before", START.minusNanos(1_000), Outcome.REPORTED, 100L, 100L);
        usage("next", END, Outcome.REPORTED, 100L, 100L);
        var page = search("MODEL_USAGE", Map.of());
        assertThat(page.at("/counts/total").asInt()).isEqualTo(4);
        assertThat(page.at("/counts/reported").asInt()).isOne();
        assertThat(page.at("/counts/notSent").asInt()).isOne();
        assertThat(page.at("/counts/knownInputTokens").asLong()).isEqualTo(23);
        assertThat(page.at("/counts/inputTokens").isNull()).isTrue();
        assertThat(page.at("/counts/outputTokens").isNull()).isTrue();
        assertThat(page.at("/missing/inputTokens").asText()).isEqualTo("USAGE_NOT_REPORTED");
        assertThat(page.at("/missing/history").asText()).isEqualTo("RECORDED_CHAT_ONLY");
        assertThat(page.at("/items/0/startedAt").asText()).isEqualTo(LAST.toString());
        assertThat(page.at("/items/3/startedAt").asText()).isEqualTo(START.toString());
        for (var item : page.get("items")) {
            assertThat(item.get("ref").asText()).matches("model_usage:[0-9a-f]{64}");
            if (!item.get("status").asText().equals("REPORTED")) {
                assertThat(item.has("inputTokens")).isFalse();
                assertThat(item.has("missing")).isTrue();
            }
        }
        var reported = search("MODEL_USAGE", Map.of("status", "REPORTED"));
        assertThat(reported.at("/counts/inputTokens").asLong()).isEqualTo(23);
        assertThat(reported.at("/counts/outputTokens").asLong()).isEqualTo(7);
        var first = search("MODEL_USAGE", Map.of("limit", 2));
        var second = search("MODEL_USAGE", Map.of("limit", 2, "cursor", first.get("nextCursor").asText()));
        assertThat(second.at("/counts/total").asInt()).isEqualTo(4);
        assertThat(second.at("/items/0/ref").asText()).isEqualTo(page.at("/items/2/ref").asText());
        assertThat(second.get("nextCursor").isNull()).isTrue();
        var ref = reported.at("/items/0/ref").asText();
        db.update("DELETE FROM ai_chat_actual_usage WHERE outcome='REPORTED'");
        unavailable(ref);
    }

    @Test
    void usageSumsDoNotWrapWhenTheCohortExceedsTheCounterRange() {
        usage("a", START, Outcome.REPORTED, Long.MAX_VALUE, 0L);
        usage("b", LAST, Outcome.REPORTED, 2L, 3L);
        var page = search("MODEL_USAGE", Map.of());
        assertThat(page.at("/counts/inputTokens").isNull()).isTrue();
        assertThat(page.at("/missing/knownInputTokens").asText()).isEqualTo("OVERFLOW");
        assertThat(page.at("/counts/outputTokens").asLong()).isEqualTo(3L);
    }

    @Test
    void modelIsALocalConfigurationSnapshotWithoutConnectionOrProviderValues() {
        connection("conn_PRIVATE_MATERIAL", "OPENAI_CHAT_COMPATIBLE", "API_KEY", PRIVATE);
        connection("empty", "GEMINI_COMPATIBLE", "API_KEY", null);
        connection("local", "OLLAMA", "NONE", null);
        connection("archived", "ANTHROPIC_MESSAGES", "API_KEY", PRIVATE);
        model(1, "conn_PRIVATE_MATERIAL", true, false);
        model(2, "conn_PRIVATE_MATERIAL", true, true);
        model(3, "conn_PRIVATE_MATERIAL", false, false);
        model(4, "empty", true, false);
        model(5, "local", true, false);
        model(6, "archived", true, false);
        model(7, "orphan", true, false);
        db.update("UPDATE ai_provider_connection SET archived_at=? WHERE id='archived'", StorageTime.encode(START));
        var page = search("MODEL", Map.of());
        assertThat(page.at("/counts/total").asInt()).isEqualTo(5);
        assertThat(search("MODEL", Map.of("status", "CONFIGURED")).at("/counts/total").asInt()).isEqualTo(2);
        assertThat(site.read(BOB, "model:1")).containsEntry("contextWindow", 32768)
                .containsEntry("lastSeenAt", LAST.toString()).containsEntry("discoveryStatus", "UNKNOWN")
                .containsEntry("missing", Map.of("liveAvailability", "NOT_TESTED"));
        assertThat(site.read(BOB, "model:2")).containsEntry("status", "MISSING");
        assertThat(site.read(BOB, "model:3")).containsEntry("status", "DISABLED");
        assertThat(site.read(BOB, "model:4")).containsEntry("status", "UNCONFIGURED");
        unavailable("model:6");
        unavailable("model:7");
        db.update("UPDATE ai_provider_connection SET enabled=FALSE WHERE id='local'");
        assertThat(site.read(BOB, "model:5")).containsEntry("status", "DISABLED");
        db.update("UPDATE ai_provider_connection SET archived_at=? WHERE id='local'", StorageTime.encode(NOW));
        unavailable("model:5");
    }

    @Test
    void extensionRequiresCurrentRevisionAndNeverUsesPersonalGrantsOrCredentials() {
        db.update("""
                INSERT INTO ai_extension(id,kind,name,source_url,enabled,created_by,updated_at) VALUES
                ('PRIVATE_MATERIAL_mcp','MCP','PRIVATE_MATERIAL','https://PRIVATE_MATERIAL',TRUE,801,?),
                ('skill','SKILL','PRIVATE_MATERIAL',NULL,FALSE,801,?),
                ('incomplete','MCP','PRIVATE_MATERIAL',NULL,TRUE,801,?)
                """, StorageTime.encode(LAST), StorageTime.encode(START), StorageTime.encode(START));
        db.update("""
                INSERT INTO ai_extension_revision(id,extension_id,revision,version_label,content_digest,definition_json,created_by)
                VALUES (31,'PRIVATE_MATERIAL_mcp',1,'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',801),
                       (32,'skill',1,'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',801),
                       (33,'skill',2,'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',802)
                """);
        String consent = "3f694138-353c-4af3-8a2f-f6ee9154e3c0";
        db.update("""
                INSERT INTO system_config(config_key,config_value,config_group)
                VALUES('ai.external-mcp-consent.user.801',?,'ai-mcp-consent')
                """, consent);
        db.update("""
                INSERT INTO ai_extension_credential(extension_id,user_id,ciphertext)
                VALUES('PRIVATE_MATERIAL_mcp',0,'PRIVATE_MATERIAL')
                """);
        db.update("""
                INSERT INTO ai_mcp_tool_grant(extension_id,tool_name,definition_digest,description,input_schema,enabled)
                VALUES('PRIVATE_MATERIAL_mcp','PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',TRUE)
                """);
        var page = search("EXTENSION", Map.of());
        assertThat(page.at("/counts/total").asInt()).isEqualTo(2);
        assertThat(page.toString()).doesNotContain(consent);
        assertThat(search("EXTENSION", Map.of("status", "ENABLED")).at("/items/0/ref").asText())
                .isEqualTo("extension:31");
        var detail = site.read(BOB, "extension:31");
        assertThat(detail).containsEntry("updatedAt", LAST.toString())
                .containsEntry("createdBy", ALICE).doesNotContainKey("operatedBy")
                .isEqualTo(site.read(ALICE, "extension:31"));
        assertThat(detail.toString()).doesNotContain(consent);
        unavailable("extension:33");
        db.update("UPDATE ai_extension SET revision=2 WHERE id='skill'");
        unavailable("extension:32");
        assertThat(site.read(BOB, "extension:33")).containsEntry("revision", 2L);
        db.update("DELETE FROM ai_extension WHERE id='skill'");
        unavailable("extension:33");
    }

    @Test
    void registeredScopesAreExplicitAndAnInactiveViewerCannotReuseAnyReadPath() {
        assertThat(site.domains(BOB)).extracting(SiteRecordReader.Domain::domain)
                .containsExactly("AUDIT", "CHAT_TURN", "EXTENSION", "MODEL", "MODEL_USAGE");
        for (var domain : site.domains(BOB)) {
            String name = domain.domain();
            boolean current = current(name);
            assertThat(domain.bases()).containsExactly(current ? "CURRENT" : "STARTED_IN_PERIOD");
            assertThat(domain.prefix()).isEqualTo(name.toLowerCase(java.util.Locale.ROOT));
            var empty = search(name, Map.of());
            assertThat(empty.at("/counts/total").asInt()).isZero();
            unavailable(domain.prefix() + ":999");
            invalid(name, "basis", current ? "STARTED_IN_PERIOD" : "CURRENT");
            invalid(name, "groupBy", "INVESTIGATION_STATUS");
            invalid(name, "host", "db-1");
            invalid(name, "planId", 11);
            invalid(name, "probeId", 42);
            invalid(name, "status", "PRIVATE_MATERIAL");
            if (current) invalid(name, "period", Map.of("kind", "TODAY"));
            if (current || name.equals("MODEL_USAGE")) invalid(name, "operatorFilter", "ME");
        }
        audit(44, "FILE_RENAME", "FILE", "success", START);
        assertThat(site.visibleTitles(BOB, Set.of("audit:44"))).containsKey("audit:44");
        db.update("UPDATE sys_user SET status=0 WHERE id=802");
        assertThatThrownBy(() -> site.search(BOB, Map.of("domain", "AUDIT"), null))
                .isInstanceOf(BusinessException.class).hasMessage("Active user account required");
        assertThatThrownBy(() -> site.read(BOB, "audit:44")).isInstanceOf(BusinessException.class)
                .hasMessage("Active user account required");
        assertThatThrownBy(() -> site.visibleTitles(BOB, Set.of("audit:44"))).isInstanceOf(BusinessException.class)
                .hasMessage("Active user account required");
    }

    private static boolean current(String domain) {
        return "EXTENSION".equals(domain) || "MODEL".equals(domain);
    }

    private Map<String, Object> criteria(String domain, Map<String, Object> filters) {
        var query = new LinkedHashMap<String, Object>();
        query.put("domain", domain);
        query.put("basis", current(domain) ? "CURRENT" : "STARTED_IN_PERIOD");
        query.putAll(filters);
        return query;
    }

    private void invalid(String domain, String field, Object value) {
        assertThatThrownBy(() -> site.search(BOB, criteria(domain, Map.of(field, value)), null))
                .isInstanceOf(BusinessException.class).hasMessageStartingWith("INVALID_SITE_QUERY_");
    }

    private void unavailable(String ref) {
        assertThatThrownBy(() -> site.read(BOB, ref)).isInstanceOf(BusinessException.class)
                .hasMessage("SITE_RECORD_UNAVAILABLE");
        assertThat(site.visibleTitles(BOB, Set.of(ref))).isEmpty();
    }

    private JsonNode search(String domain, Map<String, Object> filters) {
        var query = criteria(domain, filters);
        var result = site.search(BOB, query, null);
        var controller = new ActivityController(site);
        var viewer = new ActiveUser(BOB, "bob");
        if (!filters.containsKey("cursor")) {
            var api = controller.search(query, viewer).getData();
            assertThat(api.get("items")).isEqualTo(result.get("items"));
            assertThat(api.get("counts")).isEqualTo(result.get("counts"));
        }
        if (current(domain)) {
            assertThat(result).containsEntry("periodKind", "CURRENT").doesNotContainKeys("from", "toExclusive");
        } else {
            assertThat(result).containsEntry("from", START.toString()).containsEntry("toExclusive", END.toString());
        }
        JsonNode page = json.valueToTree(result);
        var labels = new LinkedHashMap<String, String>();
        for (var item : page.get("items")) {
            String ref = item.get("ref").asText();
            String title = item.get("title").asText();
            assertThat(labels.put(ref, title)).isNull();
            var detail = site.read(BOB, ref);
            assertThat(detail).containsEntry("title", title).containsEntry("status", item.get("status").asText())
                    .isEqualTo(controller.read(ref, viewer).getData());
            assertThat(detail.toString()).doesNotContain(PRIVATE, "password=", "provider/secret", "https://");
        }
        assertThat(site.visibleTitles(BOB, labels.keySet())).isEqualTo(labels);
        var projection = site.projections(BOB, domain, labels.keySet());
        for (var item : page.get("items")) {
            assertThat((JsonNode) json.valueToTree(projection.get(item.get("ref").asText()))).isEqualTo(item);
        }
        assertThat(page.toString()).doesNotContain(PRIVATE, "password=", "provider/secret", "https://");
        return page;
    }

    private void session(String session) {
        db.update("""
                INSERT INTO ai_chat_session(id,user_id,title,provider,message_count)
                VALUES(?,801,'PRIVATE_MATERIAL','PRIVATE_MATERIAL',2)
                """, session);
    }

    private void turn(int id, String session, long actor, Instant when) {
        var time = StorageTime.encode(when);
        var turn = PRIVATE + "_turn" + id;
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content,process_data,created_at)
                VALUES(?,?,'assistant','PRIVATE_MATERIAL','PRIVATE_MATERIAL',?)
                """, id, session, time);
        db.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,last_error,authorization_digest,created_at,finished_at)
                VALUES(?,?,?,'COMPLETED','PRIVATE_MATERIAL','PRIVATE_MATERIAL',?,?)
                """, turn, session, actor, time, time);
        db.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,assistant_message_id,started_at)
                VALUES(?,?,?,1,'COMPLETED',?,?)
                """, PRIVATE + "_run" + id, turn, session, id, time);
    }

    private void audit(int id, String action, String resource, String result, Instant at) {
        db.update("""
                INSERT INTO audit_log(id,user_id,username,action,resource_type,resource_id,detail,result,ip,created_at)
                VALUES(?,801,'PRIVATE_MATERIAL',?,?,'PRIVATE_MATERIAL','PRIVATE_MATERIAL',?,'PRIVATE_MATERIAL',?)
                """, id, action, resource, result, at == null ? null : StorageTime.encode(at));
    }

    private void usage(String id, Instant time, Outcome outcome, Long input, Long output) {
        new JdbcActualUsageRecorder(db).record(new Observation(id, SESSION, PRIVATE, PRIVATE, PRIVATE,
                time, outcome, input, output));
    }

    private void connection(String id, String protocol, String auth, String value) {
        db.update("""
                INSERT INTO ai_provider_connection(id,display_name,protocol,auth_type,base_url,credential_ciphertext,
                        created_by,discovery_status,discovery_error)
                VALUES(?,'PRIVATE_MATERIAL',?,?,'https://PRIVATE_MATERIAL',?,801,'PRIVATE_MATERIAL','PRIVATE_MATERIAL')
                """, id, protocol, auth, value);
    }

    private void model(int id, String connection, boolean enabled, boolean missing) {
        db.update("""
                INSERT INTO ai_provider_model(id,connection_id,model_id,display_name,source,enabled,missing,
                        capabilities_json,params_json,context_window,last_seen_at)
                VALUES(?,?,?,'PRIVATE_MATERIAL','PROVIDER',?,?,'PRIVATE_MATERIAL','PRIVATE_MATERIAL',32768,?)
                """, id, connection, PRIVATE + id, enabled, missing, StorageTime.encode(LAST));
    }
}
