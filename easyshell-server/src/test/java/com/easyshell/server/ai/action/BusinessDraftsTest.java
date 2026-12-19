package com.easyshell.server.ai.action;

import com.easyshell.server.ai.action.BusinessDraft.TargetSource;
import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.evidence.ChatEvidence;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.ops.AiOpsModels.PlanInput;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatRunEndedEvent;
import com.easyshell.server.ai.service.ChatTurnService;
import com.easyshell.server.ai.service.HumanTurnProof;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ResourceSelection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostPermissionQueryService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.easyshell.server.ai.action.BusinessDrafts.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BusinessDraftsTest {
    private static final String QUESTION = "Monitor web-1 and check 192.0.2.22 with atlas-pro";
    private static final String KEY = "a".repeat(64);
    private static final String DIGEST = "b".repeat(64);
    private static final long ACTOR = 701;
    private static final Map<String, String> ONLINE = Map.of("targetSelector", "ONLINE");
    private final OrchestratorRequest request = new OrchestratorRequest();
    private final HumanTurnProof proofs = mock(HumanTurnProof.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final ResourceAgentService resources = mock(ResourceAgentService.class);
    private final AiMessageContextService contexts = mock(AiMessageContextService.class);
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private BusinessDrafts drafts;
    private ChatEvidence evidence;
    private ChatTurnService turns;

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var permissions = new HostPermissionQueryService(users, db);
        drafts = new BusinessDrafts(db, proofs, new DraftInputs(new SensitiveDataFilter(), db),
                new DraftTargets(db, resources, permissions), new DraftPublication(db));
        evidence = new ChatEvidence(db, new ObjectMapper(), mock(AiSessionAccess.class), contexts,
                null, null, null, null, drafts);
        db.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(?,'draft-owner','unused','USER',1)", ACTOR);
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',?,'source',0)", ACTOR);
        db.update("""
                INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state,run_id,session_id)
                VALUES(?,?,?,'ASSOCIATED','run','chat')
                """, ACTOR, KEY, DIGEST);
        db.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished)
                VALUES('run','chat','RUNNING',1,0,'',FALSE,'[]',FALSE)
                """);
        turns = new ChatTurnService(db, manager, null);
        turns.onRunStarted("chat", ACTOR, "run", null, null, true);
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content,process_data)
                VALUES(9,'chat','user',?,'{"executionMode":"BUILD"}')
                """, QUESTION);
        db.update("""
                INSERT INTO ai_chat_human_turn(run_id,run_order,turn_id,session_id,actor_id,submission_digest,
                    request_digest,message_id,message_digest)
                SELECT a.run_id,r.run_order,a.turn_id,a.session_id,?,?,?,9,?
                FROM ai_chat_run_attempt a JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id
                """, ACTOR, KEY, DIGEST, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(QUESTION.getBytes(StandardCharsets.UTF_8))));
        db.update("""
                INSERT INTO agent(id,hostname,ip,status) VALUES
                ('h1','web-1','192.0.2.11',1),('h2','web-2','192.0.2.22',1)
                """);
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('h1',3,1),('h2',7,1)");
        request.setSessionId("chat");
        request.setUserId(ACTOR);
        request.setSiteInteractive(true);
        request.setUserMessage(QUESTION);
        request.setModel("conversation-default");
        request.setRun(new OrchestrationRun("run"));
        request.setToolContext(new AiToolContext(ACTOR, null, "chat", new AiToolContext.Global()));
        var root = new HumanTurnProof.Proof(ACTOR, "chat", turns.current("chat").id(), "run", KEY, 9, QUESTION);
        when(proofs.requireDraft(request)).thenReturn(new HumanTurnProof.DraftProof(root, "run", List.of(QUESTION)));
        when(contexts.activeMessages(anyString(), anyLong())).thenAnswer(call ->
                db.query("SELECT id,role,content FROM ai_chat_message ORDER BY id",
                        (rs, i) -> message(rs.getLong(1), rs.getString(2), rs.getString(3))));
    }

    @Test
    void terminalSnapshotIsRequiredEvenAfterTheAssistantAndItsEvidenceCommit() {
        prepare(PLAN, 1, Map.of("host", "web-1"));
        String id = id(PLAN);
        tx.executeWithoutResult(status -> commit());
        turns.bindAssistantMessage("run", 10L);
        for (String result : List.of("FAILED", "CANCELLED", "WAITING_INPUT", "UNKNOWN")) {
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                db.update("UPDATE ai_chat_run_snapshot SET finished=TRUE,status=?,assistant_message_id=10", result);
                assertThat(cards()).as(result).isEmpty();
                unavailable(id);
                assertThatThrownBy(() -> drafts.accept(ACTOR, PLAN, id, 1, id, DIGEST, 41, Map.of("h1", 3L)))
                        .isInstanceOf(BusinessException.class);
            });
        }
        // SSE can complete just before the turn projection listener runs.
        db.update("UPDATE ai_chat_run_snapshot SET finished=TRUE,status='COMPLETED',assistant_message_id=10");
        assertThat(cards()).hasSize(1);
        db.update("UPDATE ai_chat_turn SET active_run_id='different'");
        unavailable(id);
    }

    @Test
    void concurrentRetriesKeepOneStepEachAndOnlyFinalCommittedAnswerPublishes() throws Exception {
        var ready = new CountDownLatch(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var attempts = List.of("first", "second").stream().map(name -> pool.submit(() -> {
                ready.countDown();
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                prepare(PLAN, 1, Map.of("name", name));
                return name;
            })).toList();
            for (var result : attempts) result.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        prepare(SCAN, 2, Map.of("objective", "private text"));
        String plan = id(PLAN);
        assertThat(evidence.hasDraft("chat", "run")).isTrue();
        evidence.record(request, "FORM", Map.of("id", plan));
        assertThat(cards()).isEmpty();
        unavailable(plan);
        tx.executeWithoutResult(status -> {
            commit();
            status.setRollbackOnly();
        });
        assertThat(evidence.hasDraft("chat", "run")).isTrue();
        assertThat(db.queryForList("SELECT id FROM ai_chat_evidence_ref")).isEmpty();
        tx.executeWithoutResult(status -> commit());
        assertThat(cards()).isEmpty();
        unavailable(plan);
        finish();
        assertThat(cards()).extracting(c -> c.value().path("type").asText()).containsExactly(PLAN, SCAN);
        assertThat(cards()).allMatch(c -> "FORM".equals(c.kind()));
        assertThat(evidence.read("chat", 10L, null, ACTOR).items()).isEqualTo(cards());
        assertThat(evidence.read("chat", 9L, null, ACTOR).items()).isEmpty();
        assertThat(drafts.get(ACTOR, plan).fields().name()).isIn("first", "second");
        assertThat(db.queryForList("SELECT card_json FROM ai_chat_evidence_ref", String.class).toString())
                .doesNotContain("private text", "fields");
        assertThat(db.queryForList("SELECT id FROM ai_ops_plan")).isEmpty();
        assertThat(db.queryForList("SELECT id FROM host_security_scan")).isEmpty();
        assertThat(db.queryForList("SELECT session_id FROM ai_session_approval")).isEmpty();
    }

    @Test
    void identicalPlanSuggestionsPublishIndependentlyAndRetryCannotOverwriteEitherSlot() {
        var hints = Map.of("host", "web-1", "name", "same");
        prepare(PLAN, 1, hints);
        prepare(PLAN, 2, hints);
        var ids = db.queryForList("SELECT draft_id FROM ai_chat_business_draft ORDER BY step_ordinal", String.class);
        assertThat(ids).hasSize(2).doesNotHaveDuplicates();
        prepare(PLAN, 2, Map.of("name", "replacement"));
        prepare(PLAN, 1, Map.of("name", "other"));
        tx.executeWithoutResult(status -> commit());
        finish();
        assertThat(cards()).extracting(c -> c.value().path("id").asText()).containsExactlyElementsOf(ids);
        assertThat(ids).allSatisfy(id -> assertThat(drafts.get(ACTOR, id).fields().name()).isEqualTo("same"));
        var hosts = Map.of("h1", 3L);
        accept(PLAN, ids.get(1), 1, 62, hosts);
        assertThat(drafts.get(ACTOR, ids.get(0)).businessId()).isNull();
        accept(PLAN, ids.get(0), 1, 61, hosts);
        assertThat(cards()).extracting(c -> c.value().path("businessId").asLong()).containsExactly(61L, 62L);
    }

    @Test
    void slotCannotBeClaimedByAnotherTypeOrProducer() {
        prepare(PLAN, 1, Map.of());
        String original = id(PLAN);
        assertThatThrownBy(() -> prepare(SCAN, 1, Map.of())).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(409));
        var proof = proofs.requireDraft(request);
        when(proofs.requireDraft(request)).thenReturn(new HumanTurnProof.DraftProof(proof.root(), "other", proof.inputs()));
        assertThatThrownBy(() -> prepare(PLAN, 1, Map.of())).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(409));
        assertThat(db.queryForList("SELECT draft_id FROM ai_chat_business_draft", String.class)).containsExactly(original);
    }

    @Test
    void onlyOriginalOwnerAndSurvivingLocalAnswerHaveAnEditableForm() {
        String id = publish(PLAN, Map.of("objective", "private objective"));
        when(proofs.requireDraft(request)).thenThrow(new AssertionError("Expired run must not be consulted"));
        assertThat(evidence.read("chat", null, "run", 702L).items()).isEmpty();
        assertThat(evidence.read("chat", 10L, null, 702L).items()).isEmpty();
        assertThat(evidence.read("fork", 10L, null, ACTOR).items()).isEmpty();
        assertThatThrownBy(() -> drafts.get(702, id)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> edit(702, id, 1, "{}")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> drafts.get(ACTOR, id.toUpperCase())).isInstanceOf(BusinessException.class);
        db.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(11,'chat','user','Another topic')");
        var branch = new AiMessageContextRepository(db);
        var state = new AiMessageContextRepository.State("chat", 0, null, null, null, null);
        branch.initialize(state, List.of(9L, 10L, 11L).stream().map(n -> new AiMessageContextRepository.Entry("chat", n))
                .toList(), ACTOR, "INITIAL");
        assertThat(drafts.get(ACTOR, id).fields().objective()).isEqualTo("private objective");
        for (String mutation : List.of(
                "UPDATE sys_user SET status=0 WHERE id=701",
                "UPDATE ai_chat_message SET content='copy' WHERE id=9",
                "UPDATE ai_chat_session SET user_id=702 WHERE id='chat'",
                "UPDATE ai_chat_session SET archived_at=NOW() WHERE id='chat'",
                "UPDATE ai_chat_context_state SET branch_source_session_id='other'",
                "DELETE FROM ai_chat_context_entry WHERE source_message_id=10",
                "DELETE FROM ai_chat_context_entry WHERE source_message_id=9",
                "UPDATE ai_chat_evidence_ref SET answer_final=FALSE",
                "UPDATE ai_chat_evidence_ref SET card_json='{}'",
                "UPDATE ai_chat_evidence_ref SET message_id=11",
                "UPDATE ai_chat_run_snapshot SET status='CANCELLED'",
                "UPDATE ai_chat_run_snapshot SET run_order=run_order+1",
                "UPDATE ai_chat_run_attempt SET assistant_message_id=9",
                "UPDATE ai_chat_run_attempt SET attempt_no=2",
                "UPDATE ai_chat_submission SET request_digest=REPEAT('e',64)",
                "DELETE FROM ai_chat_human_turn")) {
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                assertThat(db.update(mutation)).as(mutation).isOne();
                unavailable(id);
                assertThat(cards()).as(mutation).isEmpty();
                assertThatThrownBy(() -> drafts.edit(ACTOR, id, "{\"version\":1,\"fields\":{}}"))
                        .as(mutation).isInstanceOf(BusinessException.class);
            });
        }
    }

    @Test
    void cancelledOrSteeredSegmentsCannotPublishAndProofLossRollsBackTheReservation() {
        request.setRetrievalOnly(true);
        assertThatThrownBy(() -> prepare(PLAN, 1, Map.of())).isInstanceOf(BusinessException.class);
        request.setRetrievalOnly(false);
        prepare(PLAN, 1, Map.of());
        var live = proofs.requireDraft(request);
        when(proofs.requireDraft(request)).thenReturn(live).thenThrow(new BusinessException(403, "cancelled"));
        assertThatThrownBy(() -> prepare(SCAN, 2, Map.of())).isInstanceOf(BusinessException.class);
        assertThat(db.queryForList("SELECT step_key FROM ai_chat_business_draft", String.class)).containsExactly(PLAN);
        tx.executeWithoutResult(status -> {
            db.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(12,'chat','assistant','fragment')");
            evidence.bind("chat", "run", 12L, true);
        });
        assertThat(db.queryForList("SELECT id FROM ai_chat_evidence_ref")).isEmpty();
        request.getRun().cancel();
        tx.executeWithoutResult(status -> commit());
        assertThat(db.queryForList("SELECT id FROM ai_chat_evidence_ref")).isEmpty();
        unavailable(id(PLAN));
    }

    @Test
    void explicitHintsMustBeWholeUniqueAndActiveAndCannotOverrideASelection() {
        db.update("""
                INSERT INTO ai_provider_connection(id,display_name,protocol,auth_type,base_url,enabled)
                VALUES('conn_demo','Demo','OPENAI_CHAT_COMPATIBLE','NONE','https://example.test',TRUE)
                """);
        db.update("""
                INSERT INTO ai_provider_model(connection_id,model_id,display_name,source,enabled,missing)
                VALUES('conn_demo','atlas-pro','Atlas','PROVIDER',TRUE,FALSE)
                """);
        prepare(PLAN, 1, Map.of("host", "web-1", "model", "atlas-pro"));
        var scope = new ResourceScope("resource", ResourceType.HOST, "h2", 7, ACTOR, null,
                List.of(new ResourceScope.HostTarget("h2", 7)));
        request.setToolContext(new AiToolContext(ACTOR, null, "chat", new AiToolContext.Resource(scope)));
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(scope))).thenReturn(List.of(scope));
        prepare(SCAN, 2, Map.of("host", "web-1", "model", "atlas"));
        tx.executeWithoutResult(status -> commit());
        finish();
        var plan = drafts.get(ACTOR, id(PLAN)).fields();
        assertThat(drafts.get(ACTOR, id(PLAN)).targetSource()).isEqualTo(TargetSource.HINT);
        assertThat(plan.targetIds()).containsExactly("h1");
        assertThat(plan.model()).isEqualTo("atlas-pro");
        assertThat(plan.provider()).isEqualTo("conn_demo");
        var scan = drafts.get(ACTOR, id(SCAN)).fields();
        assertThat(drafts.get(ACTOR, id(SCAN)).targetSource()).isNull();
        assertThat(scan.targetIds()).containsExactly("h2");
        assertThat(scan.model()).isEqualTo("atlas");
        assertThat(scan.provider()).isNull();
        verify(resources).requireExactReadScopesInCurrentTransaction(List.of(scope));
    }

    @Test
    void networkEditorNeverConvertsBoundHostsIntoDestinations() {
        var scope = new ResourceScope("resource", ResourceType.HOST, "h2", 7, ACTOR, null,
                List.of(new ResourceScope.HostTarget("h2", 7)));
        request.setToolContext(new AiToolContext(ACTOR, null, "chat", new AiToolContext.Resource(scope)));
        var hints = Map.of("targetSelector", "NETWORK", "objective", "TCP service availability");
        assertThatThrownBy(() -> prepare(SCAN, 1, hints)).hasMessage("CHAT_DRAFT_INVALID");
        var card = drafts.get(ACTOR, publish(PLAN, hints));
        assertThat(card.fields().targetType()).isNull();
        assertThat(card.fields().targetIds()).isEmpty();
        assertThat(card.fields().networkTargets()).isEmpty();
        assertThat(card.businessId()).isNull();
    }

    @Test
    void selectorIsPlanOnlyAndNeitherCallerCanSupplyProvenance() {
        for (String type : List.of(SCAN, MANUAL)) {
            assertThatThrownBy(() -> prepare(type, 1, ONLINE)).hasMessage("CHAT_DRAFT_INVALID");
        }
        for (var hints : List.of(Map.of("targetSelector", "ONLINE", "host", "h1"), Map.of("targetSelector", "online"),
                Map.of("targetSelector", ""), Map.of("targetSource", "ONLINE_GLOBAL"))) {
            assertThatThrownBy(() -> prepare(PLAN, 1, hints)).hasMessage("CHAT_DRAFT_INVALID");
        }
        String id = publish(PLAN, ONLINE);
        for (String key : List.of("targetSource", "targetSelector")) {
            assertThatThrownBy(() -> edit(ACTOR, id, 1, "{\"" + key + "\":\"MANUAL\"}")).hasMessage("CHAT_DRAFT_INVALID");
            assertThatThrownBy(() -> drafts.edit(ACTOR, id, "{\"version\":1,\"fields\":{},\"" + key + "\":null}"))
                    .hasMessage("CHAT_DRAFT_INVALID");
        }
        var card = cards().get(0).value();
        assertThat(card.path("targetSource").asText()).isEqualTo("ONLINE_GLOBAL");
        assertThat(card.path("fields").toString()).doesNotContain("targetSource", "targetSelector", "generations");
        assertThat(drafts.get(ACTOR, id).version()).isOne();
    }

    @Test
    void onlineMatchesOnlyLiveExactIdentitiesAndNeverAddsNewcomers() {
        db.update("UPDATE agent SET status=2 WHERE id='h2'");
        db.update("""
                INSERT INTO agent(id,hostname,ip,status) VALUES
                ('inactive','web-1','192.0.2.31',1),('missing','web-1','192.0.2.32',1),('gone','web-1','192.0.2.33',1)
                """);
        db.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id='gone'");
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('inactive',1,0),('gone',1,1)");
        prepare(PLAN, 1, ONLINE);
        db.update("UPDATE agent SET status=1 WHERE id='h2'");
        prepare(PLAN, 1, ONLINE);
        tx.executeWithoutResult(status -> commit());
        finish();
        String id = id(PLAN);
        assertThat(drafts.get(ACTOR, id).fields().targetIds()).containsExactly("h1");
        assertThatThrownBy(() -> accept(PLAN, id, 1, 61, Map.of("h1", 3L, "h2", 7L))).hasMessage("CHAT_DRAFT_CHANGED");
        accept(PLAN, id, 1, 61, Map.of("h1", 3L));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 50, 51})
    void onlineCandidateLimitIsAllOrNothing(int count) {
        db.update("UPDATE agent SET status=0");
        for (int i = 0; i < count; i++) {
            String host = "node-" + i;
            db.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,'same',?,1)", host, "192.0.2." + (100 + i));
            db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,1)", host);
        }
        String id = publish(PLAN, ONLINE);
        var draft = drafts.get(ACTOR, id);
        if (count == 50) {
            assertThat(draft.targetSource()).isEqualTo(TargetSource.ONLINE_GLOBAL);
            assertThat(draft.fields().targetIds()).hasSize(50).doesNotHaveDuplicates().contains("node-0", "node-49");
        } else {
            assertThat(draft.fields().targetIds()).isEmpty();
            var source = count == 0 ? TargetSource.ONLINE_EMPTY : TargetSource.ONLINE_LIMIT;
            assertThat(draft.targetSource()).isEqualTo(source);
            assertThatThrownBy(() -> accept(PLAN, id, 1, 61, Map.of())).hasMessage("CHAT_DRAFT_CHANGED");
            assertThat(edit(ACTOR, id, 1, "{\"targetType\":\"agent\",\"targetIds\":[]}").targetSource()).isEqualTo(source);
            var manual = selectHost(id, 2, "{\"targetType\":\"agent\",\"targetIds\":[\"h1\"]}", 3);
            assertThat(manual.targetSource()).isEqualTo(TargetSource.MANUAL);
            accept(PLAN, id, 3, 61, Map.of("h1", 3L));
        }
    }

    @Test
    void onlineIntersectsTheFrozenSelectionEvenWhenEmpty() {
        var proof = new ResourceScope("resource", ResourceType.CLUSTER, "8", 0, ACTOR, null,
                List.of(new ResourceScope.HostTarget("h1", 3), new ResourceScope.HostTarget("h2", 7)), 1);
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(proof))).thenReturn(List.of(proof));
        var subset = new AiToolContext.Selected(ResourceSelection.select(proof, List.of("h2")));
        request.setToolContext(new AiToolContext(ACTOR, null, "chat", subset));
        prepare(PLAN, 1, ONLINE);
        db.update("UPDATE agent SET status=0 WHERE id='h2'");
        prepare(PLAN, 2, ONLINE);
        prepare(PLAN, 3, Map.of());
        request.setToolContext(new AiToolContext(ACTOR, null, "chat", new AiToolContext.Hosts(new HostSelection(List.of()))));
        prepare(PLAN, 4, ONLINE);
        tx.executeWithoutResult(status -> commit());
        finish();
        var rows = db.queryForList("SELECT draft_id FROM ai_chat_business_draft ORDER BY step_ordinal", String.class)
                .stream().map(id -> drafts.get(ACTOR, id)).toList();
        assertThat(rows).extracting(BusinessDraft::targetSource).containsExactly(TargetSource.ONLINE_SCOPED,
                TargetSource.ONLINE_EMPTY, TargetSource.SCOPED, TargetSource.ONLINE_EMPTY);
        assertThat(rows.get(0).fields().targetIds()).containsExactly("h2");
        assertThat(rows.get(1).fields().targetIds()).isEmpty();
        assertThat(rows.get(2).fields().targetIds()).containsExactly("h2");
        assertThat(rows.get(3).fields().targetIds()).isEmpty();
        assertThatThrownBy(() -> accept(PLAN, rows.get(0).id(), 1, 61, Map.of("h2", 7L))).hasMessage("CHAT_DRAFT_CHANGED");
        verify(resources, times(3)).requireExactReadScopesInCurrentTransaction(List.of(proof));
    }

    @Test
    void onlineNeverReplacesAnOlderScopedGenerationWithTheCurrentCatalogGeneration() {
        var host = new ResourceScope("resource", ResourceType.HOST, "h1", 3, ACTOR, null,
                List.of(new ResourceScope.HostTarget("h1", 3)));
        request.setToolContext(new AiToolContext(ACTOR, null, "chat", new AiToolContext.Resource(host)));
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(host))).thenReturn(List.of(host));
        db.update("UPDATE host_identity SET generation=4 WHERE agent_id='h1'");
        assertThatThrownBy(() -> prepare(PLAN, 1, ONLINE)).hasMessage("CHAT_DRAFT_CHANGED");
        assertThat(db.queryForList("SELECT draft_id FROM ai_chat_business_draft")).isEmpty();
    }

    @Test
    void onlineOrderOnlyEditsKeepStatusFenceUntilAnExplicitSelectionChange() {
        db.update("UPDATE agent SET hostname='web-1'");
        String id = publish(PLAN, ONLINE);
        assertThat(drafts.get(ACTOR, id).fields().targetIds()).containsExactly("h1", "h2");
        var reordered = edit(ACTOR, id, 1, """
                {"name":"Monitor","targetType":"agent","targetIds":["h2","h1"]}
                """);
        assertThat(reordered.targetSource()).isEqualTo(TargetSource.ONLINE_GLOBAL);
        db.update("UPDATE agent SET status=0 WHERE id='h1'");
        assertThatThrownBy(() -> accept(PLAN, id, 2, 61, Map.of("h1", 3L, "h2", 7L))).hasMessage("CHAT_DRAFT_CHANGED");
        assertThat(drafts.get(ACTOR, id)).isEqualTo(reordered);
        var manual = selectHost(id, 2, "{\"targetType\":\"agent\",\"targetIds\":[\"h1\"]}", 3);
        assertThat(manual.targetSource()).isEqualTo(TargetSource.MANUAL);
        assertThat(drafts.get(ACTOR, id)).isEqualTo(manual);
        accept(PLAN, id, 3, 61, Map.of("h1", 3L));
    }

    @Test
    void onlineGenerationOrPermissionDriftRejectsAdmissionAndCannotRebindOnEdit() {
        String id = publish(PLAN, ONLINE);
        when(users.requireActive(ACTOR)).thenThrow(new BusinessException(403, "ACCESS_DENIED")).thenReturn(null);
        var frozen = Map.of("h1", 3L, "h2", 7L);
        assertThatThrownBy(() -> accept(PLAN, id, 1, 61, frozen)).hasMessage("ACCESS_DENIED");
        db.update("UPDATE host_identity SET generation=4 WHERE agent_id='h1'");
        assertThatThrownBy(() -> accept(PLAN, id, 1, 61, frozen)).hasMessage("CHAT_DRAFT_CHANGED");
        assertThatThrownBy(() -> accept(PLAN, id, 1, 61, Map.of("h1", 4L, "h2", 7L))).hasMessage("CHAT_DRAFT_CHANGED");
        assertThatThrownBy(() -> selectHost(id, 1, "{\"targetType\":\"agent\",\"targetIds\":[\"h1\"]}", 4))
                .hasMessage("CHAT_DRAFT_CHANGED");
        var stale = drafts.get(ACTOR, id);
        assertThat(stale.staleTargets()).isTrue();
        assertThat(stale.fields().targetIds()).isEmpty();
        assertThat(stale.businessId()).isNull();
        assertThat(db.queryForList("SELECT draft_id FROM ai_chat_draft_receipt")).isEmpty();
        assertThat(db.queryForList("SELECT plan_id FROM ai_ops_start")).isEmpty();
    }

    @Test
    void onlineStatusDriftRollsBackNewAdmissionButDoesNotWithdrawAnAcceptedReceipt() {
        String id = publish(PLAN, ONLINE);
        var hosts = Map.of("h1", 3L, "h2", 7L);
        var plan = new PlanInput("Watch", "Monitor", "agent", List.of("h1", "h2"), List.of(), false,
                false, List.of(), null, null, List.of(), List.of(), true);
        Runnable submit = () -> tx.executeWithoutResult(status -> {
            db.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(61,701,1,'Watch',?,FALSE)",
                    DraftInputs.encode(plan));
            db.update("""
                    INSERT INTO ai_ops_plan_submission(actor_id,key_digest,request_digest,plan_id,submitted_version)
                    VALUES(701,?,?,61,1)
                    """, cn.hutool.crypto.digest.DigestUtil.sha256Hex(id), DIGEST);
            drafts.accept(ACTOR, PLAN, id, 1, id, DIGEST, 61, hosts);
            drafts.recordPlan(ACTOR, id, 1, DIGEST, 61, 1, plan, null);
        });
        db.update("UPDATE agent SET status=0 WHERE id='h1'");
        assertThatThrownBy(submit::run).hasMessage("CHAT_DRAFT_CHANGED");
        assertThat(db.queryForList("SELECT id FROM ai_ops_plan")).isEmpty();
        assertThat(db.queryForList("SELECT plan_id FROM ai_ops_plan_submission")).isEmpty();
        assertThat(db.queryForList("SELECT draft_id FROM ai_chat_draft_receipt")).isEmpty();
        assertThat(db.queryForList("SELECT plan_id FROM ai_ops_start")).isEmpty();
        db.update("UPDATE agent SET status=1 WHERE id='h1'");
        submit.run();
        var receipt = drafts.verifiedReceipt(ACTOR, id);
        assertThat(receipt).isNotNull();
        db.update("UPDATE agent SET status=0");
        accept(PLAN, id, 1, 61, hosts);
        assertThat(drafts.verifiedReceipt(ACTOR, id)).isEqualTo(receipt);
        assertThat(db.queryForList("SELECT draft_id FROM ai_chat_draft_receipt", String.class)).containsExactly(id);
    }

    @Test
    void malformedStoredSourcesCannotBeTreatedAsLegacyTargets() {
        String id = publish(PLAN, ONLINE);
        for (String invalid : List.of("2", "\"UNKNOWN\"", "\"ONLINE_EMPTY\"", "\"ONLINE_LIMIT\"")) {
            db.update("UPDATE ai_chat_business_draft SET targets_json=?", """
                    {"generations":{"h1":3,"h2":7},"revisions":{},"targetSource":%s}
                    """.formatted(invalid));
            assertThatThrownBy(() -> accept(PLAN, id, 1, 61, Map.of("h1", 3L, "h2", 7L)))
                    .as(invalid).hasMessage("CHAT_DRAFT_INVALID");
        }
    }

    @Test
    void legacyTargetsHaveNoInferredSourceOrOnlinePrecondition() {
        String id = publish(PLAN, Map.of("host", "web-1"));
        String legacy = "{\"generations\":{\"h1\":3},\"revisions\":{}}";
        db.update("UPDATE ai_chat_business_draft SET targets_json=?", legacy);
        db.update("UPDATE agent SET status=0");
        assertThat(cards().get(0).value().has("targetSource")).isFalse();
        var saved = edit(ACTOR, id, 1, "{\"name\":\"Watch\",\"targetType\":\"agent\",\"targetIds\":[\"h1\"]}");
        assertThat(saved.targetSource()).isNull();
        assertThat(db.queryForObject("SELECT targets_json FROM ai_chat_business_draft", String.class)).isEqualTo(legacy);
        accept(PLAN, id, 2, 61, Map.of("h1", 3L));
    }

    @Test
    void ambiguousAndMissingTargetsRequireSelectionAndUnresolvedModelsRemainUnpaired() {
        db.update("UPDATE agent SET hostname='web-1' WHERE id='h2'");
        prepare(PLAN, 1, Map.of("host", "web-1", "model", "unmentioned"));
        prepare(SCAN, 2, Map.of("host", "missing-host"));
        tx.executeWithoutResult(status -> commit());
        finish();
        for (String step : List.of(PLAN, SCAN)) {
            var draft = drafts.get(ACTOR, id(step));
            assertThat(draft.fields().targetIds()).isEmpty();
            assertThat(draft.fields().provider()).isNull();
            assertThat(draft.fields().model()).isEqualTo(PLAN.equals(step) ? "unmentioned" : null);
            assertThatThrownBy(() -> accept(step, id(step), 1, 51, Map.of("h2", 7L)))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void savedEditsAreStrictVersionedAndCannotRebindAChangedGeneration() {
        String id = publish(SCAN, Map.of("host", "192.0.2.22"));
        assertThat(drafts.get(ACTOR, id).fields().targetIds()).containsExactly("h2");
        for (String fields : List.of("""
                {"objective":"ok","autoApprove":{"mode":"BACKEND"}}
                """, "{\"objective\":\"password=private\"}", "{\"objective\":{}}", "{\"objective\":7}",
                "{\"targetIds\":[1]}", "{\"targetIds\":[\"H1\"]}", "{\"targetIds\":[\"h1\",\"h1\"]}",
                "{\"targetIds\":[\"h1\",\"missing\"]}", "{\"targetType\":\"cluster\"}",
                "{\"enabled\":true}", "{\"model\":\"a\",\"model\":\"b\"}")) {
            assertThatThrownBy(() -> edit(ACTOR, id, 1, fields)).as(fields).isInstanceOf(BusinessException.class);
        }
        String edited = """
                {"objective":"review", "targetIds":["h1"], "scope":"audit", "reasoningEffort":"high"}
                """;
        assertThatThrownBy(() -> edit(ACTOR, id, 1, edited)).hasMessage("CHAT_DRAFT_TARGETS_CHANGED");
        assertThat(selectHost(id, 1, edited, 3).version()).isEqualTo(2);
        assertThatThrownBy(() -> edit(ACTOR, id, 1, "{}")).isInstanceOf(BusinessException.class);
        assertThat(cards().get(0).value().path("fields").path("objective").asText()).isEqualTo("review");
        assertThatThrownBy(() -> accept(SCAN, id, 2, 51, Map.of("h2", 7L))).isInstanceOf(BusinessException.class);
        db.update("UPDATE host_identity SET generation=4 WHERE agent_id='h1'");
        assertThatThrownBy(() -> edit(ACTOR, id, 2, edited)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> accept(SCAN, id, 2, 51, Map.of("h1", 3L))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> accept(SCAN, id, 2, 51, Map.of("h1", 4L))).isInstanceOf(BusinessException.class);
        var stale = drafts.get(ACTOR, id);
        assertThat(stale.staleTargets()).isTrue();
        assertThat(stale.fields().targetIds()).isEmpty();
        assertThat(stale.fields().objective()).isEqualTo("review");
        assertThat(stale.version()).isEqualTo(3);
        assertThat(drafts.get(ACTOR, id)).isEqualTo(stale);
        assertThatThrownBy(() -> edit(ACTOR, id, 2, edited)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> accept(SCAN, id, 3, 51, Map.of("h1", 4L))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> selectHost(id, 3, edited, 3)).hasMessage("CHAT_DRAFT_TARGETS_CHANGED");
        var reselected = selectHost(id, 3, edited, 4);
        assertThat(reselected.staleTargets()).isFalse();
        accept(SCAN, id, reselected.version(), 51, Map.of("h1", 4L));
        db.update("UPDATE host_identity SET active=0 WHERE agent_id='h1'");
        var receipt = drafts.get(ACTOR, id);
        assertThat(receipt.businessId()).isEqualTo(51L);
        assertThat(receipt.fields().objective()).isNull();
        assertThatThrownBy(() -> edit(ACTOR, id, receipt.version(), edited)).isInstanceOf(BusinessException.class);
    }

    @Test
    void aClusterUnionOverTheLimitCanBeCorrectedWithoutDiscardingTheDraft() {
        String id = publish(PLAN, Map.of());
        db.update("INSERT INTO cluster(id,name) VALUES(8,'west'),(9,'east')");
        for (int i = 0; i < 60; i++) {
            String host = "cluster-node-" + i;
            db.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,1)", host, host, "192.0.2." + (100 + i));
            db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,1)", host);
            db.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(?,?)", i < 30 ? 8 : 9, host);
        }
        String fields = "{\"name\":\"Watch\",\"targetType\":\"cluster\",\"targetIds\":[\"8\",\"9\"]}";
        assertThatThrownBy(() -> edit(ACTOR, id, 1, fields)).hasMessage("CHAT_DRAFT_TARGET_LIMIT");
        var saved = edit(ACTOR, id, 1, fields.replace(",\"9\"", ""));
        assertThat(saved.version()).isEqualTo(2);
        assertThat(saved.fields().name()).isEqualTo("Watch");
        db.update("UPDATE cluster_agent SET cluster_id=8 WHERE cluster_id=9");
        assertThat(drafts.get(ACTOR, id).staleTargets()).isTrue();
    }

    @Test
    void editedClustersFreezeMembershipAndAllCurrentGenerations() {
        String id = publish(PLAN, Map.of());
        db.update("INSERT INTO cluster(id,name) VALUES(8,'west')");
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(8,'h1'),(8,'h2')");
        String fields = "{\"targetType\":\"cluster\",\"targetIds\":[\"8\"]}";
        var saved = edit(ACTOR, id, 1, fields);
        assertThatThrownBy(() -> accept(PLAN, id, saved.version(), 55, Map.of("h1", 3L)))
                .isInstanceOf(BusinessException.class);
        db.update("UPDATE cluster SET membership_revision=membership_revision+1 WHERE id=8");
        var both = Map.of("h1", 3L, "h2", 7L);
        assertThatThrownBy(() -> accept(PLAN, id, saved.version(), 55, both)).isInstanceOf(BusinessException.class);
        assertThat(cards().get(0).value().path("staleTargets").asBoolean()).isTrue();
        var current = edit(ACTOR, id, drafts.get(ACTOR, id).version(), fields);
        accept(PLAN, id, current.version(), 55, both);
    }

    @Test
    void manualIsNavigationOnlyAndNoUnexpectedStepCanBePersisted() {
        assertThatThrownBy(() -> prepare("OPS_PLAN_2", 1, Map.of())).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> prepare(PLAN, 0, Map.of())).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> prepare(PLAN, 1, Map.of("autoApprove", "true"))).isInstanceOf(BusinessException.class);
        String id = publish(MANUAL, Map.of("name", "model input"));
        assertThat(cards().get(0).value().path("fields").isEmpty()).isTrue();
        assertThatThrownBy(() -> edit(ACTOR, id, 1, "{}")).isInstanceOf(BusinessException.class);
        for (String step : List.of(PLAN, SCAN, MANUAL)) {
            assertThatThrownBy(() -> accept(step, id, 1, 61, Map.of("h1", 3L))).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void consumptionRollsBackWithItsDomainInsertAndOnlyAnIdenticalReceiptCanReplay() {
        String id = publish(PLAN, Map.of("host", "web-1"));
        var hosts = Map.of("h1", 3L);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            db.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(61,701,1,'a','{}',TRUE)");
            drafts.accept(ACTOR, PLAN, id, 1, id, DIGEST, 61, Map.of("h1", 3L, "h2", 7L));
        })).isInstanceOf(BusinessException.class);
        assertThat(db.queryForList("SELECT id FROM ai_ops_plan")).isEmpty();
        tx.executeWithoutResult(status -> {
            drafts.accept(ACTOR, PLAN, id, 1, id, DIGEST, 61, hosts);
            status.setRollbackOnly();
        });
        assertThat(drafts.get(ACTOR, id).businessId()).isNull();
        assertThatThrownBy(() -> drafts.accept(702, PLAN, id, 1, id, DIGEST, 61, hosts)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> drafts.accept(ACTOR, PLAN, id, 1, "other", DIGEST, 61, hosts)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> accept(PLAN, id, 2, 61, hosts)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> accept(SCAN, id, 1, 61, hosts)).isInstanceOf(BusinessException.class);
        accept(PLAN, id, 1, 61, hosts);
        accept(PLAN, id, 1, 61, hosts);
        assertThatThrownBy(() -> accept(PLAN, id, 1, 62, hosts)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> drafts.accept(ACTOR, PLAN, id, 1, id, KEY, 61, hosts)).isInstanceOf(BusinessException.class);
        assertThat(cards().get(0).value().path("businessId").asLong()).isEqualTo(61);
    }

    @Test
    void independentConfirmationsCanShareTheSameHostAndAnswer() throws Exception {
        prepare(PLAN, 1, Map.of("host", "web-1"));
        prepare(SCAN, 2, Map.of("host", "web-1"));
        tx.executeWithoutResult(status -> commit());
        finish();
        String scan = id(SCAN);
        String plan = id(PLAN);
        var hosts = Map.of("h1", 3L);
        var reviewing = new CompletableFuture<Void>();
        when(users.requireActive(ACTOR)).thenAnswer(call -> {
            reviewing.complete(null);
            return null;
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            var planConfirmation = tx.execute(status -> {
                // The scan admission writer owns this lock before calling accept.
                db.queryForObject("SELECT generation FROM host_identity WHERE agent_id='h1' FOR UPDATE", Long.class);
                var other = pool.submit(() -> accept(PLAN, plan, 1, 61, hosts));
                reviewing.orTimeout(10, TimeUnit.SECONDS).join();
                drafts.accept(ACTOR, SCAN, scan, 1, scan, DIGEST, 71, hosts);
                return other;
            });
            planConfirmation.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(drafts.get(ACTOR, plan).businessId()).isEqualTo(61);
        assertThat(drafts.get(ACTOR, scan).businessId()).isEqualTo(71);
    }

    @Test
    void concurrentLateTabEditAndCompetingPlansHaveExactlyOneWinner() throws Exception {
        String id = publish(PLAN, Map.of("host", "web-1"));
        var ready = new CountDownLatch(3);
        var pool = Executors.newFixedThreadPool(3);
        try {
            var contenders = List.of(0L, 61L, 62L).stream().map(plan -> pool.submit(() -> {
                ready.countDown();
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                try {
                    if (plan == 0) {
                        edit(ACTOR, id, 1, "{\"objective\":\"later\",\"targetType\":\"agent\",\"targetIds\":[\"h1\"]}");
                    } else {
                        tx.executeWithoutResult(status -> {
                            db.update("""
                                    INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled)
                                    VALUES(?,701,1,'a','{}',TRUE)
                                    """, plan);
                            drafts.accept(ACTOR, PLAN, id, 1, id, DIGEST, plan, Map.of("h1", 3L));
                        });
                    }
                    return true;
                } catch (BusinessException conflict) {
                    assertThat(conflict.getCode()).isEqualTo(409);
                    return false;
                }
            })).toList();
            int winners = 0;
            for (var contender : contenders) if (contender.get(10, TimeUnit.SECONDS)) winners++;
            assertThat(winners).isOne();
        } finally {
            pool.shutdownNow();
        }
        var saved = drafts.get(ACTOR, id);
        var plans = db.queryForList("SELECT id FROM ai_ops_plan", Long.class);
        if (saved.businessId() == null) {
            assertThat(plans).isEmpty();
            assertThat(saved.version()).isEqualTo(2);
            assertThat(saved.fields().objective()).isEqualTo("later");
        } else {
            assertThat(plans).containsExactly(saved.businessId());
            assertThat(saved.version()).isEqualTo(1);
        }
    }

    private void prepare(String type, int stepOrdinal, Map<String, String> suggestions) {
        tx.executeWithoutResult(status -> drafts.prepare(request, type, stepOrdinal, suggestions));
    }

    private BusinessDraft edit(long actor, String id, long version, String fields) {
        return tx.execute(status -> drafts.edit(actor, id, "{\"version\":" + version + ",\"fields\":" + fields + "}"));
    }

    private BusinessDraft selectHost(String id, long version, String fields, long generation) {
        return tx.execute(status -> drafts.edit(ACTOR, id, """
                {"version":%d,"fields":%s,"expectedGenerations":{"h1":%d}}
                """.formatted(version, fields, generation)));
    }

    private void accept(String type, String id, long version, long businessId, Map<String, Long> generations) {
        tx.executeWithoutResult(status -> drafts.accept(ACTOR, type, id, version, id, DIGEST, businessId, generations));
    }

    private String publish(String type, Map<String, String> suggestions) {
        prepare(type, 1, suggestions);
        tx.executeWithoutResult(status -> commit());
        finish();
        return id(type);
    }

    private String id(String type) {
        return db.queryForObject("SELECT draft_id FROM ai_chat_business_draft WHERE step_key=?", String.class, type);
    }

    private void unavailable(String id) {
        assertThatThrownBy(() -> drafts.get(ACTOR, id)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(404));
    }

    private List<ChatEvidence.Card> cards() { return evidence.read("chat", null, "run", ACTOR).items(); }

    private void commit() {
        evidence.commit(request, () -> {
            db.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(10,'chat','assistant','Review')");
            return message(10, "assistant", "Review");
        });
    }

    private void finish() {
        turns.bindAssistantMessage("run", 10L);
        db.update("UPDATE ai_chat_run_snapshot SET status='COMPLETED',finished=TRUE,assistant_message_id=10");
        turns.onRunEnded(new ChatRunEndedEvent("chat", "run", "COMPLETED", false, false));
    }

    private static AiChatMessage message(long id, String role, String content) {
        var message = new AiChatMessage();
        message.setSessionId("chat");
        message.setRole(role);
        message.setId(id);
        message.setContent(content);
        return message;
    }
}
