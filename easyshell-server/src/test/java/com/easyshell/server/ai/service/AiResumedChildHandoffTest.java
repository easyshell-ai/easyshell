package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.ops.OpsStartOrigin;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceScope.HostTarget;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ResourceSelection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiResumedChildHandoffTest {
    private enum Fault { NONE, ROLLBACK, LOST_ACK }
    private Fault fault = Fault.NONE;
    private final DriverManagerDataSource dataSource = new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    private final DataSourceTransactionManager transactions = new DataSourceTransactionManager(dataSource);
    private final ObjectMapper json = new ObjectMapper();
    private final AiChatContinuationService continuations = new AiChatContinuationService(jdbc, json, transactions);
    private final ChatTurnService turns = new ChatTurnService(jdbc, transactions, ignored -> {});
    private final JdbcChatRunStore store = new JdbcChatRunStore(new ChatRunRepository(jdbc), json, transactions) {
        private Runnable beforeCommit(Runnable outcome) {
            return () -> {
                outcome.run();
                if (fault == Fault.ROLLBACK) throw new IllegalStateException();
            };
        }
        @Override public void saveTerminal(ChatRunRecord record, Runnable outcome) {
            super.saveTerminal(record, beforeCommit(outcome));
            if (fault == Fault.LOST_ACK) throw new IllegalStateException();
        }
        @Override public Long saveDelegatedTerminal(ChatRunRecord record, Supplier<Long> write, Runnable outcome) {
            Long id = super.saveDelegatedTerminal(record, write, beforeCommit(outcome));
            if (fault == Fault.LOST_ACK) throw new IllegalStateException();
            return id;
        }
    };
    private Runnable subscription;
    private boolean rejectSubscription;
    private final AiChatRuns runs = new AiChatRuns(store) {
        @Override void scheduleSubscription(Runnable task) {
            subscription = task;
            if (rejectSubscription) throw new RejectedExecutionException();
        }
    };
    private final SessionMutationLease leases = new SessionMutationLease();
    private final OrchestratorEngine engine = mock(OrchestratorEngine.class);
    private final AiSessionAccess access = mock(AiSessionAccess.class);
    private final AiLegacySessionWriter writer = mock(AiLegacySessionWriter.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final SubagentTerminalNotificationService notices = mock(SubagentTerminalNotificationService.class);
    private final CompletableFuture<String> woken = new CompletableFuture<>();
    private final ContinuationPayload.SubAgentSpec spec =
            new ContinuationPayload.SubAgentSpec("worker", "instructions", "[]", "provider", "model");
    private final ContinuationPayload payload = QuestionWaitFixture.payload("call", "askUser", "ip", null, spec, "");
    private AiChatService chat;
    private String child;
    private String nextWait;
    private boolean waitAgain;

    @BeforeEach void setUp() throws Exception {
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(7,'actor','x','USER',1)");
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,parent_session_id,title,message_count)
                VALUES('parent',7,NULL,'root',0),('child',7,'parent','task',0)
                """);
        runs.setContinuations(continuations);
        runs.setEventPublisher(event -> turns.onRunEnded((ChatRunEndedEvent) event));
        var dependencies = new HashMap<Class<?>, Object>(Map.of(AiChatRuns.class, runs, SessionMutationLease.class, leases,
                OrchestratorEngine.class, engine, AiSessionAccess.class, access, AiLegacySessionWriter.class, writer,
                AuditLogService.class, audit, JdbcTemplate.class, jdbc, SensitiveDataFilter.class, new SensitiveDataFilter()));
        var constructor = AiChatService.class.getDeclaredConstructors()[0];
        var args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            args[i] = dependencies.computeIfAbsent(constructor.getParameterTypes()[i], type -> mock(type));
        }
        chat = (AiChatService) constructor.newInstance(args);
        var users = mock(LiteUserAccess.class);
        ReflectionTestUtils.setField(chat, "liteUsers", users);
        ReflectionTestUtils.setField(chat, "continuations", continuations);
        ReflectionTestUtils.setField(chat, "chatTurns", turns);
        ReflectionTestUtils.setField(chat, "subagentNotifications", notices);
        var actor = new User();
        actor.setUsername("actor");
        when(users.requireActive(7L)).thenReturn(actor);
        var session = new AiChatSession();
        session.setId("child");
        session.setParentSessionId("parent");
        session.setUserId(7L);
        when(access.requireReadable("child", 7L)).thenReturn(session);
        when(engine.subAgentToolNames(any(), anyString(), anyString())).thenReturn(List.of());
        when(engine.process(any(), any())).thenAnswer(call -> {
            OrchestrationRun run = call.getArgument(1);
            run.append("actual response");
            if (waitAgain) {
                nextWait = suspend(run.runId(), "q2");
                run.markWaitingInput();
            }
            return Flux.just(AgentEvent.content("display only"), AgentEvent.done("child"));
        });
        when(writer.saveRunMessageWithTrustedResults(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            var message = new AiChatMessage();
            message.setId(42L + jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message WHERE role='assistant'", Long.class));
            jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(?,?,?,?)",
                    message.getId(), call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return message;
        });
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            jdbc.update("INSERT INTO audit_log(user_id,action,resource_id,result) VALUES(?,?,?,?)",
                    call.getArgument(0), call.getArgument(2), call.getArgument(4), call.getArgument(7));
            return null;
        }).when(audit).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        when(notices.recordForChildSession(eq("child"), anyString(), anyString(), any(), eq(7L), eq("ip")))
                .thenAnswer(call -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                    return "notice";
                });
        when(notices.deliverPending(anyString())).thenAnswer(call -> {
            woken.complete(call.getArgument(0));
            return true;
        });
        turns.onRunStarted("child", 7L, "origin", null, null, true);
        jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(1,'child','user','task')");
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,source_ref,delivery,message_id)
                VALUES('child','origin',7,'DELEGATION','parent','DIRECT',1)
                """);
        store.save(new ChatRunRecord(new AiChatRuns.Snapshot("origin", "child", "WAITING_INPUT",
                1, 0, "", false, List.of(), "PERSISTENT"), true));
        child = suspend("origin", "q1");
        turns.onRunEnded(new ChatRunEndedEvent("child", "origin", "WAITING_INPUT", false, true));
        QuestionWaitFixture.decide(jdbc, continuations, "q1", "ANSWERED");
    }

    @AfterEach void close() {
        runs.shutdownFlushWorkers();
        jdbc.execute("SHUTDOWN");
    }

    private String suspend(String runId, String ref) {
        var fingerprint = continuations.fingerprintParts(payload.toolContext("child", 7L),
                "worker", spec.hash(), List.of(), "provider", "model");
        return continuations.createWaitingWithFingerprint("child", 7L, runId, "SUBAGENT", "QUESTION",
                ref, "call", "askUser", payload, fingerprint, StorageTime.now().plusHours(1));
    }

    private String resume() {
        var id = chat.resumeChatRun(continuations.claimReady(child));
        assertThat(id).isNotBlank();
        subscription.run();
        return id;
    }

    @Test void changedAnswerAfterClaimNeverSchedulesTheResumedEngine() {
        var claim = continuations.claimReady(child);
        jdbc.update("UPDATE ai_chat_question SET answer_json='{\"values\":[\"b\"],\"text\":\"detail\"}' WHERE id='q1'");
        assertThat(chat.resumeChatRun(claim)).isNull();
        assertThat(continuations.find(child).successorRunId()).isNull();
        assertThat(subscription).isNull();
        assertThat(leases.isHeld("child")).isFalse();
        verify(engine, never()).process(any(), any());
    }

    private static Stream<Arguments> deliveryScopes() {
        var host = new HostTarget("a", 1);
        var proof = new ResourceScope("host-a", ResourceType.HOST, "a", 1, 7L, "ip", List.of(host));
        var cluster = new ResourceScope("cluster", ResourceType.CLUSTER, "41", 0, 7L, "ip",
                List.of(host, new HostTarget("b", 2)), 3);
        var empty = new ResourceScope("cluster", ResourceType.CLUSTER, "41", 0, 7L, "ip", List.of(), 3);
        return Stream.of(
                Arguments.of(new AiToolContext.Global(), null, null, null),
                Arguments.of(new AiToolContext.Hosts(new HostSelection(List.of())), null, null, List.of()),
                Arguments.of(new AiToolContext.Hosts(new HostSelection(List.of(proof))), null, null, List.of("a")),
                Arguments.of(new AiToolContext.Selected(ResourceSelection.select(cluster, List.of())), 41L, null, List.of()),
                Arguments.of(new AiToolContext.Selected(ResourceSelection.select(cluster, List.of("a"))), 41L, null, List.of("a")),
                Arguments.of(new AiToolContext.Resource(empty), 41L, null, List.of()),
                Arguments.of(new AiToolContext.Resource(cluster), 41L, null, List.of("a", "b")),
                Arguments.of(new AiToolContext.Resource(cluster), null, "cluster", null));
    }

    @ParameterizedTest @MethodSource("deliveryScopes")
    void resumedSteerAndAttachmentFallbackInheritOnlyFrozenTargets(AiToolContext.Scope scope, Long workspace,
                                                                  String resource, List<String> expected) throws Exception {
        var root = new AiChatSession();
        root.setId("parent");
        root.setUserId(7L);
        root.setWorkspaceClusterId(workspace);
        root.setResourceAgentId(resource);
        when(access.requireReadable("parent", 7L)).thenReturn(root);
        if (resource != null) jdbc.update("""
                INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,created_at)
                VALUES(?,'CLUSTER','41',0,'group','expert',NOW(6))
                """, resource);
        jdbc.update("UPDATE ai_chat_session SET workspace_cluster_id=?,resource_agent_id=? WHERE id='parent'", workspace, resource);
        com.fasterxml.jackson.databind.node.ObjectNode stored = json.valueToTree(QuestionWaitFixture.ask("call"));
        stored.set("scope", json.valueToTree(ContinuationPayload.scope(scope)));
        var wait = suspendParent("initial", "CHAT", json.treeToValue(stored, ContinuationPayload.class));
        var successor = chat.resumeChatRun(continuations.claimReady(wait));
        assertThat(successor).isNotBlank();
        assertThat(runs.deliverySettings("parent", successor).targetAgentIds()).isEqualTo(expected);

        var queue = new AiChatQueueRepository(jdbc, access);
        var steers = new ChatSteerService(queue, writer, new SessionDeliveryGate(runs, queue), runs,
                mock(LiteUserAccess.class), json);
        var tx = new TransactionTemplate(transactions);
        var plain = new AiChatRequest();
        plain.setMessage("follow up");
        var offered = tx.execute(status -> steers.offer("parent", plain, 7L, "ip"));
        assertThat(offered.delivery()).isEqualTo("steer");
        var attachment = new AiChatRequest();
        attachment.setMessage("with file");
        attachment.setAttachmentIds(List.of("file"));
        var fallback = tx.execute(status -> steers.offer("parent", attachment, 7L, "ip"));
        assertThat(fallback.delivery()).isEqualTo("queue");

        // An unclaimed steer is also queued at run completion.
        runs.setEventPublisher(event -> {
            var ended = (ChatRunEndedEvent) event;
            tx.executeWithoutResult(status -> steers.onRunEnded(ended));
            turns.onRunEnded(ended);
        });
        doNothing().when(audit).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        doReturn(Flux.just(AgentEvent.done("parent"))).when(engine).process(any(), any());
        subscription.run();
        assertThat(runs.snapshot(successor).status()).isEqualTo("COMPLETED");
        var request = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
        verify(engine).process(request.capture(), any());
        assertThat(request.getValue().getToolContext().scope()).isEqualTo(scope);
        assertThat(request.getValue().getTargetAgentIds()).isNull();
        for (var item : List.of(offered, fallback)) {
            var row = queue.find(item.id(), 7L).orElseThrow();
            assertThat(row.delivery()).isEqualTo("queue");
            assertThat(row.state()).isEqualTo("PENDING");
            var queued = json.readValue(row.requestJson(), AiChatRequest.class);
            assertThat(queued.getAttachmentIds()).isEqualTo(item == fallback ? List.of("file") : null);
            assertThat(queued.getResourceAgentId()).isEqualTo(resource);
            assertThat(queued.getWorkspaceClusterId()).isEqualTo(workspace);
            assertThat(queued.getTargetAgentIds()).isEqualTo(expected);
            if (workspace != null) {
                var expanded = new ResourceScope("cluster", ResourceType.CLUSTER, "41", 0, 7L, "ip",
                        List.of(new HostTarget("a", 1), new HostTarget("b", 2), new HostTarget("new", 3)), 4);
                assertThat(ResourceSelection.select(expanded, queued.getTargetAgentIds()).selectedHosts())
                        .extracting(HostTarget::hostId).containsExactlyElementsOf(expected);
            }
        }
    }

    private String suspendParent(String suspended, String kind, ContinuationPayload main) {
        turns.onRunStarted("parent", 7L, suspended, null, null, false);
        jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(2,'parent','user','request')");
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,delivery,message_id)
                VALUES('parent',?,7,?,'DIRECT',2)
                """, suspended, kind);
        store.save(new ChatRunRecord(new AiChatRuns.Snapshot(suspended, "parent", "WAITING_INPUT",
                1, 0, "", false, List.of(), "PERSISTENT"), true));
        var fp = continuations.fingerprintParts(main.toolContext("parent", 7L), "expert", null,
                List.of(), "provider", "model");
        var wait = continuations.createWaitingWithFingerprint("parent", 7L, suspended, "MAIN", "QUESTION",
                "parent-question", "call", "askUser", main, fp, StorageTime.now().plusHours(1));
        turns.onRunEnded(new ChatRunEndedEvent("parent", suspended, "WAITING_INPUT", false, true));
        QuestionWaitFixture.decide(jdbc, continuations, "parent-question", "SKIPPED");
        return wait;
    }

    @ParameterizedTest
    @ValueSource(strings = {"legacy", "initial", "followUp", "removed", "changed", "trigger", "afterCommit"})
    void resumedOperationsTurnUsesOriginalAttemptAndCannotLoseItsScope(String scenario) throws Exception {
        var root = new AiChatSession();
        root.setId("parent");
        root.setUserId(7L);
        when(access.requireReadable("parent", 7L)).thenReturn(root);
        boolean followUp = "followUp".equals(scenario);
        String suspended = followUp ? "human" : "initial";
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled)
                VALUES(5,7,3,'Setup','{"enabled":true}',TRUE)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status,run_id,trigger_kind,requested_by)
                VALUES('parent',5,3,7,?,'initial','MANUAL_RUN',7)
                """, followUp ? "COMPLETED" : "WAITING");
        if (followUp) {
            turns.onRunStarted("parent", 7L, "initial", null, null, false);
            store.save(new ChatRunRecord(new AiChatRuns.Snapshot("initial", "parent", "COMPLETED",
                    1, 0, "", false, List.of(), "PERSISTENT"), true));
            turns.onRunEnded(new ChatRunEndedEvent("parent", "initial", "COMPLETED", false, true));
        }
        var links = new ChatSessionLinks(new ChatSessionLinks.Operations(5, 3L, 7, null, "initial",
                new OpsStartOrigin(OpsStartOrigin.Kind.MANUAL_RUN, 7L, null)), null, false);
        var state = new ContinuationPayload.TurnState(false, null, null, false, null, false, false, null,
                false, null, "legacy".equals(scenario) ? null : links);
        var main = QuestionWaitFixture.payload("call", "askUser", followUp ? "ai-ops" : "ip", state, null, "");
        var wait = suspendParent(suspended, followUp ? "CHAT" : "OPS_MANUAL", main);
        var claim = continuations.claimReady(wait);
        assertThat(claim).isNotNull();
        if ("removed".equals(scenario)) jdbc.update("DELETE FROM ai_ops_start");
        if ("changed".equals(scenario)) jdbc.update("UPDATE ai_ops_start SET plan_version=4");
        if ("trigger".equals(scenario)) jdbc.update("UPDATE ai_ops_start SET trigger_kind='AUTO_CONFIGURE',wake_version=1");
        var successor = chat.resumeChatRun(claim);
        if (List.of("removed", "changed", "trigger").contains(scenario)) {
            assertThat(successor).isNull();
            assertThat(continuations.find(wait).state()).isEqualTo("STALE");
            verify(engine, never()).process(any(), any());
            return;
        }
        assertThat(successor).isNotBlank();
        if ("afterCommit".equals(scenario)) jdbc.update("DELETE FROM ai_ops_start");
        subscription.run();
        if ("afterCommit".equals(scenario)) {
            verify(engine, never()).process(any(), any());
            assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_run_snapshot WHERE run_id=? AND finished=TRUE",
                    String.class, successor)).isEqualTo("FAILED");
        } else {
            var request = org.mockito.ArgumentCaptor.forClass(OrchestratorRequest.class);
            verify(engine).process(request.capture(), any());
            assertThat(request.getValue().getToolContext().links()).isEqualTo(links);
            assertThat(request.getValue().isOperationsStartup()).isEqualTo(!followUp);
            assertThat(request.getValue().getRun().runId()).isEqualTo(successor);
        }
    }

    private void assertWrites(String run, Long messageId, String... statuses) {
        assertThat(jdbc.queryForList("SELECT result FROM audit_log WHERE resource_id='child' ORDER BY id", String.class))
                .containsExactly(statuses);
        var messages = jdbc.queryForList("SELECT content FROM ai_chat_message WHERE session_id='child' AND role='assistant'", String.class);
        if (messageId == null) assertThat(messages).isEmpty();
        else assertThat(messages).containsExactly("actual response");
        assertThat(store.find(run).orElseThrow().snapshot().assistantMessageId()).isEqualTo(messageId);
        assertThat(turns.attempts(turns.current("child").id())).filteredOn(a -> a.runId().equals(run))
                .singleElement().extracting(ChatTurnService.Attempt::assistantMessageId).isEqualTo(messageId);
    }

    @Test void noOutputStillCommitsOneAuditOnAcknowledgementLoss() throws Exception {
        doReturn(Flux.just(AgentEvent.done("child"))).when(engine).process(any(), any());
        fault = Fault.LOST_ACK;
        String id = resume();
        assertWrites(id, null, "success");
        assertThat(leases.isHeld("child")).isTrue();
        assertThat(woken.isDone()).isFalse();
        fault = Fault.NONE;
        runs.flushPending();
        assertThat(runs.snapshot(id).finalized()).isTrue();
        assertThat(leases.isHeld("child")).isFalse();
        assertWrites(id, null, "success");
        verifyNoInteractions(writer);
        assertThat(woken.get(5, TimeUnit.SECONDS)).isEqualTo("notice");
        verify(notices).deliverPending("notice");
        verify(engine).process(any(), any());
    }

    @Test void storageFailureDuringAuditRetriesTheSameFrozenResponse() throws Exception {
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("offline"))
                .doAnswer(call -> {
                    jdbc.update("INSERT INTO audit_log(action,resource_id,result) VALUES('AI_CHAT','child',?)",
                            call.getArgument(7, String.class));
                    return null;
                }).when(audit).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        String id = resume();
        assertWrites(id, null);
        assertThat(woken.isDone()).isFalse();
        assertThat(leases.isHeld("child")).isTrue();
        runs.flushPending();
        assertThat(woken.get(5, TimeUnit.SECONDS)).isEqualTo("notice");
        assertWrites(id, 42L, "success");
        assertThat(runs.snapshot(id).status()).isEqualTo("COMPLETED");
        verify(engine).process(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unstartedSuccessorKeepsItsLeaseThroughRejectionOrStopAndRetry(boolean rejected) throws Exception {
        fault = Fault.ROLLBACK;
        rejectSubscription = rejected;
        assertThat(continuations.claimReady(child)).isNotNull();
        if (rejected) assertThatThrownBy(() -> chat.resumeChatRun(child)).isInstanceOf(RejectedExecutionException.class);
        else runs.stop(chat.resumeChatRun(child));
        subscription.run();
        var bound = continuations.find(child);
        assertThat(bound.state()).isEqualTo("RESUMED");
        assertThat(runs.snapshot(bound.successorRunId()).finalized()).isFalse();
        assertThat(woken.isDone()).isFalse();
        assertThat(leases.isHeld("child")).isTrue();
        verify(notices, never()).deliverPending(any());
        fault = Fault.NONE;
        runs.flushPending();
        assertThat(woken.get(5, TimeUnit.SECONDS)).isEqualTo("notice");
        String status = rejected ? "FAILED" : "CANCELLED";
        assertThat(runs.snapshot(bound.successorRunId()).status()).isEqualTo(status);
        verify(notices, atLeastOnce()).recordForChildSession(eq("child"), eq(bound.successorRunId()), eq(status), any(), eq(7L), eq("ip"));
        assertThat(leases.isHeld("child")).isFalse();
        verify(engine, never()).process(any(), any());
        verifyNoInteractions(writer);
    }

    @Test void stopDuringTheSourceFactoryReachesThePublishedLifetimeBeforeSubscriptionReturns() throws Exception {
        var entered = new CompletableFuture<OrchestrationRun>();
        var release = new CompletableFuture<Void>();
        doAnswer(call -> {
            entered.complete(call.getArgument(1));
            release.get(5, TimeUnit.SECONDS);
            return Flux.<AgentEvent>never();
        }).when(engine).process(any(), any());
        String id = chat.resumeChatRun(continuations.claimReady(child));
        var task = CompletableFuture.runAsync(subscription);
        try {
            var lifetime = entered.get(5, TimeUnit.SECONDS);
            runs.stop(id);
            assertThat(lifetime.isCancelled()).isTrue();
            assertThat(lifetime.isStoppedByUser()).isTrue();
            assertThat(leases.isHeld("child")).isTrue();
            assertThat(woken.isDone()).isFalse();
            verifyNoInteractions(audit, notices);
        } finally {
            release.complete(null);
        }
        task.get(5, TimeUnit.SECONDS);
        assertThat(woken.get(5, TimeUnit.SECONDS)).isEqualTo("notice");
        assertThat(runs.snapshot(id).status()).isEqualTo("CANCELLED");
        assertWrites(id, null, "cancelled");
        assertThat(leases.isHeld("child")).isFalse();
        verify(audit).logSync(any(), any(), any(), any(), any(), any(), any(), eq("cancelled"));
        verify(notices).deliverPending("notice");
    }

    @Test void resumedChildAuditFailureClosesItsNewWaitAndReportsOnlyFailure() throws Exception {
        waitAgain = true;
        doThrow(new IllegalStateException()).when(audit).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        when(notices.recordForChildSession(eq("child"), anyString(), eq("FAILED"), eq("actual response"),
                eq(7L), eq("ip"))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return "notice";
        });
        fault = Fault.ROLLBACK;
        String id = resume();
        assertThat(continuations.find(nextWait).state()).isEqualTo("WAITING");
        assertThat(leases.isHeld("child")).isTrue();
        verify(notices, never()).deliverPending(anyString());
        fault = Fault.NONE;
        runs.flushPending();
        assertThat(woken.get(5, TimeUnit.SECONDS)).isEqualTo("notice");
        assertThat(runs.snapshot(id).status()).isEqualTo("FAILED");
        assertWrites(id, null);
        assertThat(continuations.find(nextWait).state()).isEqualTo("CANCELLED");
        assertThat(continuations.findActiveBySession("child")).isNull();
        verify(notices, times(2)).recordForChildSession("child", id, "FAILED", "actual response", 7L, "ip");
        verify(notices).deliverPending("notice");
        verify(engine).process(any(), any());
    }

    @Test void repeatedSuspensionAuditsWaitingThenReportsOnce() throws Exception {
        waitAgain = true;
        assertThat(runs.snapshot(resume()).status()).isEqualTo("WAITING_INPUT");
        verify(audit).logSync(any(), any(), any(), any(), any(), any(), any(), eq("waiting_input"));
        verifyNoInteractions(notices);
        child = nextWait;
        waitAgain = false;
        QuestionWaitFixture.decide(jdbc, continuations, "q2", "REJECTED");
        assertThat(runs.snapshot(resume()).status()).isEqualTo("COMPLETED");
        assertThat(woken.get(5, TimeUnit.SECONDS)).isEqualTo("notice");
        verify(notices).deliverPending("notice");
    }

    @Test void staleReportFailureRollsBackTheExactWaitAndReturnsItsClaimForRetry() throws Exception {
        when(access.requireReadable("child", 7L)).thenThrow(new BusinessException(403, "Denied"));
        when(notices.recordForChildSession(eq("child"), eq("origin"), eq("FAILED"), anyString(), eq(7L), isNull()))
                .thenThrow(new IllegalStateException()).thenReturn("notice");
        assertThat(continuations.claimReady(child)).isNotNull();
        assertThatThrownBy(() -> chat.resumeChatRun(child)).isInstanceOf(IllegalStateException.class);
        assertThat(continuations.find(child).state()).isEqualTo("READY");
        assertThat(store.find("origin").orElseThrow().snapshot().status()).isEqualTo("WAITING_INPUT");
        assertThat(leases.isHeld("child")).isFalse();
        verify(notices, never()).deliverPending(anyString());
        assertThat(chat.resumeChatRun(continuations.claimReady(child))).isNull();
        assertThat(woken.get(5, TimeUnit.SECONDS)).isEqualTo("notice");
        assertThat(continuations.find(child).state()).isEqualTo("STALE");
        assertThat(store.find("origin").orElseThrow().snapshot().status()).isEqualTo("FAILED");
        assertThat(chat.resumeChatRun(child)).isNull();
        verify(notices, times(2)).recordForChildSession(eq("child"), eq("origin"), eq("FAILED"),
                anyString(), eq(7L), isNull());
        verify(notices).deliverPending("notice");
        verify(engine, never()).process(any(), any());
    }
}
