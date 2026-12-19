package com.easyshell.server.ai.service;

import com.easyshell.server.ai.ModelReply;
import com.easyshell.server.support.MigratedH2TestSupport;
import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.DelegateTaskTool;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.ChatRunStore;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end persistence regression for P1-3 background sub-agent delegation and parent inbox
 * terminal notification (success, failure, cancellation, WAITING_INPUT -> resume, parent busy vs idle,
 * restart replay idempotency, and removal of getTaskResult from model tool registration).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class SubagentTerminalNotificationTest extends MigratedH2TestSupport {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TestConfiguration(proxyBeanMethods = false)
    static class SubscriptionFault {
        final AtomicBoolean rejectNext = new AtomicBoolean();

        // Keep the scheduled flush worker on the real registry while injecting a single scheduling failure.
        @Bean AiChatRuns aiChatRuns(ChatRunStore store) {
            return new AiChatRuns(store) {
                @Override void scheduleSubscription(Runnable task) {
                    if (rejectNext.getAndSet(false)) throw new RejectedExecutionException("Unavailable");
                    super.scheduleSubscription(task);
                }
            };
        }
    }

    @MockitoBean private StringRedisTemplate stringRedisTemplate;
    @MockitoBean private ChatModelFactory chatModelFactory;

    @Autowired private UserRepository userRepository;
    @Autowired private AiChatSessionRepository sessionRepository;
    @Autowired private DelegateTaskTool delegateTaskTool;
    @Autowired private AiDelegatedSessionService delegatedSessions;
    @Autowired private AiDelegatedSessionWriter childWriter;
    @Autowired private ChatTurnService turns;
    @Autowired private SubagentTerminalNotificationService notifications;
    @Autowired private OrchestratorEngine engine;
    @Autowired private AiChatRuns runs;
    @Autowired private SubscriptionFault subscriptionFault;
    @MockitoSpyBean private JdbcChatRunStore runStore;
    @MockitoSpyBean private AiChatQueueRepository queueRepository;
    @MockitoSpyBean private AiChatSubmissionRepository ledger;
    @Autowired private AiChatQueueService queueService;
    @Autowired private com.easyshell.server.ai.context.SessionMutationLease leases;
    @Autowired private SessionDeliveryGate deliveryGate;
    @Autowired private AiChatContinuationService continuations;
    @Autowired private AiChatQuestionService questionService;
    @Autowired private AiChatService chatService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private User activeUser;

    @BeforeEach
    void setUpUser() {
        // The test provider has no advertised limit. Mockito's boxed default of zero forbids tools.
        when(chatModelFactory.maxTools(any(), any())).thenReturn(null);
        User user = new User();
        user.setUsername("subnotif_" + UUID.randomUUID().toString().substring(0, 8));
        user.setPassword("{noop}unused");
        user.setRole("USER");
        user.setStatus(1);
        activeUser = userRepository.save(user);
    }

    private AiChatSession createParentSession() {
        AiChatSession session = new AiChatSession();
        session.setId("chat_subnotif_" + UUID.randomUUID().toString().substring(0, 12));
        session.setUserId(activeUser.getId());
        session.setTitle("Subagent parent");
        return sessionRepository.save(session);
    }

    private AiChatSession createChildSession(AiChatSession parent, String id) {
        var child = new AiChatSession();
        child.setId(id);
        child.setParentSessionId(parent.getId());
        child.setUserId(activeUser.getId());
        child.setAgentName("operations");
        child.setTitle("Subagent task");
        return sessionRepository.save(child);
    }

    private AgentDefinition operationsDef() {
        AgentDefinition def = new AgentDefinition();
        def.setName("operations");
        def.setSystemPrompt("You are operations sub-agent.");
        def.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        def.setModelProvider("mock");
        def.setModelName("mock-model");
        return def;
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse toolCallResponse(String callId, String toolName, String argsJson) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", toolName, argsJson)))
                .build();
        return ModelReply.completed(message);
    }

    private SubagentTerminalNotificationService.Notification waitForDelivered(String childRunId) {
        return await().atMost(10, TimeUnit.SECONDS).until(
                () -> notifications.findByChildRunId(childRunId).orElse(null),
                row -> row != null && "DELIVERED".equals(row.state()));
    }

    private static List<String> reports(Prompt prompt) {
        return prompt.getInstructions().stream()
                .filter(m -> ContinuationPayload.SUBAGENT_REPORT.equals(m.getMetadata().get(ContinuationPayload.REFERENCE)))
                .map(m -> m.getText()).toList();
    }

    private void assertBackgroundHistory(SubagentTerminalNotificationService.Notification report) throws Exception {
        assertThat(jdbc.queryForList("SELECT content FROM ai_chat_message WHERE session_id=? AND role='background'",
                String.class, report.parentSessionId())).containsExactly(report.resultBody());
        var rows = jdbc.queryForList("""
                SELECT process_data FROM ai_chat_message WHERE session_id=? AND role='background'
                """, String.class, report.parentSessionId());
        assertThat(rows).hasSize(1);
        var refs = JSON.readTree(rows.get(0));
        assertThat(refs.required("notificationId").asText()).isEqualTo(report.notificationId());
        assertThat(refs.required("childSessionId").asText()).isEqualTo(report.childSessionId());
        assertThat(refs.required("childRunId").asText()).isEqualTo(report.childRunId());
        assertThat(refs.required("queueItemId").asLong()).isEqualTo(report.queueItemId());
        assertThat(refs.required("terminalStatus").asText()).isEqualTo(report.terminalStatus());
        assertThat(refs.required("agentName").asText()).isEqualTo(report.agentName());
        assertThat(refs.required("description").asText()).isEqualTo(report.description());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void admittedReportSurvivesSchedulingFailureOrLostCommitReply(boolean lostReply) throws Exception {
        var parent = createParentSession();
        String childId = "child_" + UUID.randomUUID();
        createChildSession(parent, childId);
        if (lostReply) {
            doAnswer(call -> {
                call.callRealMethod();
                throw new IllegalStateException("Admission reply lost");
            }).when(runStore).admit(any(), any());
        } else {
            subscriptionFault.rejectNext.set(true);
        }
        var id = notifications.recordAndDeliverForChildSession(childId, "run_" + childId, "COMPLETED",
                "stored before subscription", activeUser.getId(), "127.0.0.1");
        var report = notifications.findByChildRunId("run_" + childId).orElseThrow();
        await().atMost(10, TimeUnit.SECONDS).until(() -> queueRepository.find(report.queueItemId(), activeUser.getId()).isEmpty());
        assertThat(subscriptionFault.rejectNext).isFalse();
        assertThat(jdbc.queryForList("""
                SELECT r.status FROM ai_chat_submission s JOIN ai_chat_run_snapshot r
                  ON r.run_id=s.run_id AND r.session_id=s.session_id
                WHERE s.session_id=? AND s.user_id=? AND s.state='ASSOCIATED' AND s.key_digest=? AND r.finished=TRUE
                """, String.class, parent.getId(), activeUser.getId(),
                AiChatSubmissionService.queueKeyDigest(report.queueItemId()))).containsExactly("INTERRUPTED");
        assertThat(notifications.deliverPending(id)).isFalse();
        assertBackgroundHistory(report);
        assertThat(jdbc.queryForList("SELECT role FROM ai_chat_message WHERE session_id=?", String.class, parent.getId()))
                .containsExactly("background");
        verify(chatModelFactory, never()).resolveModel(any(), any());
    }

    @Test void rollbackRemovesReportHistoryAndAssociationWithoutReplayingAnUnknownSubmission() {
        var parent = createParentSession();
        var child = createChildSession(parent, "rollback_child");
        var store = new JdbcChatRunStore(new ChatRunRepository(jdbc), JSON, transactions);
        var staged = new AtomicInteger();
        doAnswer(call -> store.admit(call.getArgument(0), () -> {
            if (call.getArgument(1, BooleanSupplier.class).getAsBoolean()) {
                staged.set(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM ai_chat_submission s JOIN ai_chat_message m ON m.session_id=s.session_id
                        WHERE s.session_id=? AND s.state='ASSOCIATED' AND m.role='background'
                        """, Integer.class, parent.getId()));
            }
            return false;
        })).when(runStore).admit(any(), any());
        String id = notifications.recordAndDeliverForChildSession(child.getId(), "rollback_run", "COMPLETED",
                "uncommitted report", activeUser.getId(), "127.0.0.1");
        var report = notifications.findByChildRunId("rollback_run").orElseThrow();
        await().atMost(10, TimeUnit.SECONDS).until(() -> queueRepository.find(report.queueItemId(), activeUser.getId())
                .filter(item -> "FAILED".equals(item.state())).isPresent());
        assertThat(staged).hasValue(1);
        assertThat(jdbc.queryForList("SELECT state FROM ai_chat_submission WHERE user_id=? AND key_digest=?",
                String.class, activeUser.getId(), AiChatSubmissionService.queueKeyDigest(report.queueItemId())))
                .containsExactly("UNKNOWN");
        assertThat(runStore.latest(parent.getId())).isEmpty();
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_message WHERE session_id=?", parent.getId())).isEmpty();
        assertThat(notifications.deliverPending(id)).isFalse();
        assertThat(queueRepository.retry(report.queueItemId(), activeUser.getId())).isZero();
        verify(chatModelFactory, never()).resolveModel(any(), any());
    }

    @Test void childMessageAuditSnapshotAndReportShareTheCommitAndSurviveLostReply() throws Exception {
        var root = createParentSession();
        var context = new AiToolContext(activeUser.getId(), "127.0.0.1", root.getId(), new AiToolContext.Global());
        var parent = childWriter.newChild(context);
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(tx ->
                childWriter.create(context, parent.sessionId(), operationsDef(), "nested task", "nested input"));
        var child = childWriter.newChild(parent);
        String run = UUID.randomUUID().toString();
        assertThat(runStore.admit(new ChatRunRecord(new AiChatRuns.Snapshot(run, child.sessionId(), "RUNNING",
                1, 0, "", false, List.of(), "PERSISTENT"), false), () -> {
            var task = childWriter.create(parent, child.sessionId(), operationsDef(), "test task", "test input");
            turns.startDelegation(child, parent.sessionId(), run, task);
            return true;
        })).isTrue();
        var end = new ChatRunRecord(new AiChatRuns.Snapshot(run, child.sessionId(), "COMPLETED",
                1, 0, "answer", false, List.of(), "PERSISTENT"), true);
        var writes = new AtomicInteger();
        java.util.function.Supplier<Long> append = () -> {
            writes.incrementAndGet();
            return childWriter.complete(child, "answer", "success");
        };
        Runnable record = () -> notifications.recordForChildSession(child.sessionId(), run, "COMPLETED",
                "answer", activeUser.getId(), "127.0.0.1");
        var fault = new IllegalStateException("Before commit");
        assertThatThrownBy(() -> runStore.saveDelegatedTerminal(end, append, () -> {
            record.run();
            throw fault;
        })).isSameAs(fault);
        assertThat(runStore.find(run).orElseThrow().finished()).isFalse();
        assertThat(notifications.findByChildRunId(run)).isEmpty();
        String messages = "SELECT id FROM ai_chat_message WHERE session_id=? AND role='assistant'";
        String audits = "SELECT result FROM audit_log WHERE action='AI_DELEGATE_COMPLETE' AND resource_id=?";
        assertThat(jdbc.queryForList(messages, Long.class, child.sessionId())).isEmpty();
        assertThat(jdbc.queryForList(audits, String.class, child.sessionId())).isEmpty();
        assertThat(turns.attempts(turns.current(child.sessionId()).id()).get(0).assistantMessageId()).isNull();

        var lost = new IllegalStateException("After commit");
        assertThatThrownBy(() -> {
            runStore.saveDelegatedTerminal(end, append, record);
            throw lost;
        }).isSameAs(lost);
        var restarted = new JdbcChatRunStore(new ChatRunRepository(jdbc), JSON, transactions);
        long id = restarted.saveDelegatedTerminal(end, append, record);
        assertThat(writes).hasValue(2);
        assertThat(jdbc.queryForList(messages, Long.class, child.sessionId())).containsExactly(id);
        assertThat(jdbc.queryForList(audits, String.class, child.sessionId())).containsExactly("success");
        assertThat(turns.attempts(turns.current(child.sessionId()).id()).get(0).assistantMessageId()).isEqualTo(id);
        assertThat(restarted.find(run).orElseThrow().snapshot().assistantMessageId()).isEqualTo(id);
        notifications.deliverPending(notifications.findByChildRunId(run).orElseThrow().notificationId());
        var delivered = waitForDelivered(run);
        assertThat(delivered.parentSessionId()).isEqualTo(parent.sessionId());
        assertThat(deliveryGate.claimNextQueue(parent.sessionId(), Instant.now())).isNull();
        assertBackgroundHistory(delivered);
        assertThat(jdbc.queryForList("""
                SELECT source_ref FROM ai_chat_input WHERE session_id=? AND delivery='HISTORY'
                  AND input_kind='REPORT' AND run_id IS NULL AND requested_by IS NULL AND queue_item_id=?
                """, String.class, parent.sessionId(), delivered.queueItemId())).containsExactly(delivered.notificationId());
        verify(chatModelFactory, never()).resolveModel(any(), any());
    }

    private List<Prompt> recordParentPrompts() {
        var received = new CopyOnWriteArrayList<Prompt>();
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            received.add(call.getArgument(0, Prompt.class));
            return Flux.just(textResponse("acknowledged"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);
        return received;
    }

    @Test void parentMutationDefersTheSameReportUntilTheLeaseIsFree() throws Exception {
        var parent = createParentSession();
        var child = createChildSession(parent, "leased_child");
        var received = recordParentPrompts();
        SubagentTerminalNotificationService.Notification report;
        try (var ignored = leases.acquire(parent.getId())) {
            notifications.recordAndDeliverForChildSession(child.getId(), "leased_run", "COMPLETED",
                    "deferred result", activeUser.getId(), "127.0.0.1");
            report = notifications.findByChildRunId("leased_run").orElseThrow();
            long item = report.queueItemId();
            await().atMost(10, TimeUnit.SECONDS).until(() -> queueRepository.find(item, activeUser.getId())
                    .filter(row -> row.attempts() > 0 || "FAILED".equals(row.state())).isPresent());
            assertThat(queueRepository.find(item, activeUser.getId()).orElseThrow().state()).isEqualTo("PENDING");
            assertThat(jdbc.queryForList("SELECT state FROM ai_chat_submission WHERE user_id=? AND key_digest=?",
                    String.class, activeUser.getId(), AiChatSubmissionService.queueKeyDigest(item))).isEmpty();
            assertThat(runStore.latest(parent.getId())).isEmpty();
            assertThat(received).isEmpty();
            jdbc.update("UPDATE ai_chat_queued_message SET attempts=20,next_attempt_at=CURRENT_TIMESTAMP(6) WHERE id=?", item);
            queueService.dispatchSession(parent.getId());
            assertThat(queueRepository.find(item, activeUser.getId()).orElseThrow().state()).isEqualTo("PENDING");
        }
        await().atMost(10, TimeUnit.SECONDS).until(() -> {
            jdbc.update("UPDATE ai_chat_queued_message SET next_attempt_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                    report.queueItemId());
            queueService.dispatchSession(parent.getId());
            return runStore.latest(parent.getId()).filter(r -> r.finished()).isPresent();
        });
        assertThat(received).singleElement().satisfies(prompt ->
                assertThat(reports(prompt)).singleElement().asString().contains("deferred result"));
        assertBackgroundHistory(report);
        assertThat(queueRepository.find(report.queueItemId(), activeUser.getId())).isEmpty();
    }

    private SubagentTerminalNotificationService.Notification inboxWithoutWake(AiChatSession parent, String run) {
        var child = createChildSession(parent, "child_" + run);
        var outbox = new SubagentTerminalNotificationService(jdbc, sessionRepository, queueRepository,
                deliveryGate, new SensitiveDataFilter(), JSON, transactions);
        outbox.recordAndDeliverForChildSession(child.getId(), run, "COMPLETED",
                "pending parent receipt", activeUser.getId(), "127.0.0.1");
        var report = outbox.findByChildRunId(run).orElseThrow();
        assertThat(report.state()).isEqualTo("DELIVERED");
        assertThat(report.queueItemId()).isNotNull();
        return report;
    }

    @Test void deletingAnIdleRootDiscardsOnlyItsOwnDraftsAndRollsBackIfOneIsClaimed() {
        var session = createParentSession().getId();
        var other = createParentSession().getId();
        var actor = activeUser.getId();
        var later = Instant.now().plusSeconds(3600);
        long pending = queueRepository.insert(session, actor, "ip", "{}", later);
        long failed = queueRepository.insert(session, actor, "ip", "{}", later);
        long taken = queueRepository.insert(session, actor, "ip", "{\"message\":\"held\"}", later);
        long separate = queueRepository.insert(other, actor, "ip", "{}", later);
        assertThat(queueRepository.fail(failed, "failed")).isOne();
        assertThat(queueService.take(taken, actor).getMessage()).isEqualTo("held");

        assertThatThrownBy(() -> chatService.deleteSession(session, actor))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("CHAT_DELIVERY_PENDING"));
        assertThat(sessionRepository.existsById(session)).isTrue();
        assertThat(queueRepository.list(actor, session)).extracting(AiChatQueueRepository.Row::id)
                .containsExactly(pending, failed, taken);
        queueService.complete(taken, actor);
        chatService.deleteSession(session, actor);
        assertThat(sessionRepository.existsById(session)).isFalse();
        assertThat(queueRepository.list(actor, session)).isEmpty();
        assertThat(queueRepository.find(separate, actor)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void temporaryCapacityOrUnprojectedTurnDefersEvenTheFifthReportClaim(boolean capacity) throws Exception {
        var parent = createParentSession();
        String session = parent.getId();
        var prompts = recordParentPrompts();
        var release = new CompletableFuture<Void>();
        var previous = "prior_" + session;
        long item;
        SubagentTerminalNotificationService.Notification report;
        try {
            if (capacity) {
                for (int i = 0; i < 256; i++) runs.start("capacity_" + i, Flux.empty(), release, () -> null);
            } else {
                turns.onRunStarted(session, activeUser.getId(), previous, null, null, true);
                runStore.save(new ChatRunRecord(new AiChatRuns.Snapshot(previous, session, "COMPLETED",
                        1, 0, "", false, List.of(), "PERSISTENT", null), true));
                assertThat(turns.current(session).status()).isEqualTo("RUNNING");
            }
            report = inboxWithoutWake(parent, "deferred_" + capacity);
            item = report.queueItemId();
            jdbc.update("UPDATE ai_chat_queued_message SET attempts=4,next_attempt_at=CURRENT_TIMESTAMP(6) WHERE id=?", item);
            queueService.dispatchSession(session);
            var deferred = queueRepository.find(item, activeUser.getId()).orElseThrow();
            assertThat(deferred.state()).isEqualTo("PENDING");
            assertThat(deferred.attempts()).isEqualTo(5);
            assertThat(jdbc.queryForList("SELECT state FROM ai_chat_submission WHERE user_id=? AND key_digest=?",
                    String.class, activeUser.getId(), AiChatSubmissionService.queueKeyDigest(item))).isEmpty();
            assertThat(jdbc.queryForList("SELECT id FROM ai_chat_message WHERE session_id=?", Long.class, session)).isEmpty();
            assertThat(prompts).isEmpty();
            if (capacity) {
                assertThatThrownBy(() -> chatService.deleteSession(session, activeUser.getId()))
                        .isInstanceOfSatisfying(BusinessException.class,
                                error -> assertThat(error.getErrorCode()).isEqualTo("CHAT_CHILD_PENDING"));
                assertThat(queueRepository.find(item, activeUser.getId())).isPresent();
            }
        } finally {
            release.complete(null);
            if (!capacity) turns.onRunEnded(new ChatRunEndedEvent(session, previous, "COMPLETED", false, false));
        }
        jdbc.update("UPDATE ai_chat_queued_message SET next_attempt_at=CURRENT_TIMESTAMP(6) WHERE id=?", item);
        queueService.dispatchSession(session);
        await().atMost(10, TimeUnit.SECONDS).until(() -> queueRepository.find(item, activeUser.getId()).isEmpty()
                && !queueRepository.hasUnfinishedRun(session));
        queueService.dispatchSession(session);
        assertThat(prompts).singleElement().satisfies(prompt -> assertThat(reports(prompt)).hasSize(1));
        assertBackgroundHistory(report);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reportDeferralCommitsQueueAndReservationTogetherEvenOnLostReply(boolean lostReply) throws Exception {
        var parent = createParentSession();
        var session = parent.getId();
        var actor = activeUser.getId();
        var prompts = recordParentPrompts();
        var faults = new AtomicInteger();
        SubagentTerminalNotificationService.Notification report;
        long item;
        try (var ignored = leases.acquire(session)) {
            report = inboxWithoutWake(parent, "release_" + lostReply);
            item = report.queueItemId();
            String key = AiChatSubmissionService.queueKeyDigest(item);
            if (lostReply) {
                doAnswer(call -> {
                    assertThat((boolean) call.callRealMethod()).isTrue();
                    faults.incrementAndGet();
                    throw new IllegalStateException("Lost release commit reply");
                }).when(ledger).release(eq(actor), eq(key), any(), any());
            } else {
                doAnswer(call -> {
                    assertThat((int) call.callRealMethod()).isOne();
                    faults.incrementAndGet();
                    throw new IllegalStateException("Rollback after queue update");
                }).when(queueRepository).release(any(), any(), any());
            }
            queueService.dispatchSession(session);
            assertThat(faults).hasValue(1);
            assertThat(prompts).isEmpty();
            assertThat(runStore.latest(session)).isEmpty();
            assertThat(jdbc.queryForList("SELECT id FROM ai_chat_message WHERE session_id=?", session)).isEmpty();
            var row = queueRepository.find(item, actor).orElseThrow();
            if (!lostReply) {
                assertThat(ledger.find(actor, key).orElseThrow().state()).isEqualTo("UNKNOWN");
                assertThat(row.state()).isEqualTo("FAILED");
                assertThat(queueRepository.retry(item, actor)).isZero();
            } else {
                assertThat(ledger.find(actor, key)).isEmpty();
                assertThat(row.state()).isEqualTo("PENDING");
                assertThat(row.attempts()).isOne();
            }
        }
        jdbc.update("UPDATE ai_chat_queued_message SET next_attempt_at=CURRENT_TIMESTAMP(6) WHERE id=?", item);
        queueService.dispatchSession(session);
        if (!lostReply) {
            verify(chatModelFactory, never()).resolveModel(any(), any());
            assertThat(runStore.latest(session)).isEmpty();
            return;
        }
        await().atMost(10, TimeUnit.SECONDS).until(() -> runStore.latest(session)
                .filter(r -> r.finished() && "COMPLETED".equals(r.snapshot().status())).isPresent());
        queueService.dispatchSession(session);
        assertThat(queueRepository.find(item, actor)).isEmpty();
        assertThat(prompts).singleElement().satisfies(prompt -> assertThat(reports(prompt)).singleElement()
                .asString().contains(report.resultBody()));
        assertBackgroundHistory(report);
    }

    @Test void restartPollingReachesAnIdleParentBeyondAFullPageOfBlockedMessages() throws Exception {
        var blocked = createParentSession();
        var root = createParentSession();
        var parent = createChildSession(root, "starved_parent");
        var actor = activeUser.getId();
        var session = blocked.getId();
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,
                    wait_ref,pending_tool_call_id,pending_tool_name,state,version,payload_version,payload_json,
                    context_fingerprint,created_at,expires_at)
                VALUES ('blocked_wait',?,?,'blocked_run','MAIN','QUESTION','blocked_ref','call','askUser',
                    'WAITING',1,1,'{}','fixture',NOW(6),TIMESTAMPADD(HOUR,1,NOW(6)))
                """, session, actor);
        try {
            for (int i = 0; i < 20; i++) queueRepository.insert(session, actor, "ip", "{}", Instant.now().minusSeconds(1));
            var report = inboxWithoutWake(parent, "starved_run");
            assertThat(queueRepository.due(Instant.now(), 20)).hasSize(20)
                    .allMatch(row -> row.sessionId().equals(session));
            for (int i = 0; i < 3; i++) queueService.dispatchDue();
            assertThat(queueRepository.hasActiveContinuation(session)).isTrue();
            assertThat(queueRepository.pendingCount(session, actor)).isEqualTo(20);
            assertBackgroundHistory(report);
            assertThat(queueRepository.find(report.queueItemId(), actor)).isEmpty();
            verify(chatModelFactory, never()).resolveModel(any(), any());
        } finally {
            jdbc.update("DELETE FROM ai_chat_queued_message WHERE session_id=?", session);
            jdbc.update("DELETE FROM ai_chat_continuation WHERE id='blocked_wait'");
        }
    }

    @Test void staleReportReachesParentHistoryPastAFullPageOfDeletedSessionClaims(
            @Autowired com.easyshell.server.security.LiteUserAccess users,
            @Autowired AiChatSubmissionService submissions) throws Exception {
        var deleted = createParentSession().getId();
        var parent = createChildSession(createParentSession(), "stale_parent");
        var actor = activeUser.getId();
        try {
            for (int i = 0; i < 20; i++) {
                long id = queueRepository.insert(deleted, actor, "ip", "{}", Instant.now().plusSeconds(3600));
                assertThat(queueRepository.take(id, actor)).isTrue();
            }
            sessionRepository.deleteById(deleted);
            SubagentTerminalNotificationService.Notification report;
            try (var ignored = leases.acquire(parent.getId())) {
                report = inboxWithoutWake(parent, "stale_report_run");
                assertThat(jdbc.update("""
                        UPDATE ai_chat_queued_message SET state='SENDING',claim_token=?
                        WHERE id=? AND state='PENDING' AND delivery='queue'
                        """, UUID.randomUUID().toString(), report.queueItemId())).isOne();
            }
            assertThat(jdbc.update("""
                    UPDATE ai_chat_queued_message SET updated_at='2020-01-01 00:00:00.123456'
                    WHERE state='SENDING' AND (session_id=? OR id=?)
                    """, deleted, report.queueItemId())).isEqualTo(21);
            var blocked = queueRepository.staleSending();
            assertThat(blocked).hasSize(20).allMatch(claim ->
                    deleted.equals(claim.row().sessionId()) && "CLIENT".equals(claim.token()));

            var restarted = new AiChatQueueService(queueRepository, users, JSON, submissions,
                    deliveryGate, null, continuations, transactions);
            restarted.dispatchDue();
            assertThat(queueRepository.find(report.queueItemId(), actor).orElseThrow().state()).isEqualTo("SENDING");
            restarted.dispatchDue();
            restarted.dispatchDue();

            assertBackgroundHistory(report);
            assertThat(queueRepository.find(report.queueItemId(), actor)).isEmpty();
            assertThat(queueRepository.staleSending()).isEqualTo(blocked);
            assertThat(jdbc.queryForList("SELECT state FROM ai_chat_submission WHERE user_id=?",
                    String.class, actor)).isEmpty();
            verify(chatModelFactory, never()).resolveModel(any(), any());
        } finally {
            jdbc.update("DELETE FROM ai_chat_queued_message WHERE session_id IN (?,?)", deleted, parent.getId());
        }
    }

    @Test void nestedReportAppendsOnceToDirectParentWithoutStartingAnotherTurn() throws Exception {
        var root = createParentSession();
        var parent = createChildSession(root, "nested_parent");
        var child = createChildSession(parent, "nested_child");
        String id = notifications.recordAndDeliverForChildSession(child.getId(), "nested_run", "FAILED",
                "nested result", activeUser.getId(), "127.0.0.1");
        var admitted = notifications.findByChildRunId("nested_run").orElseThrow();
        assertThat(admitted.state()).isEqualTo("DELIVERED");
        assertThat(admitted.parentSessionId()).isEqualTo(parent.getId());
        assertThat(admitted.queueItemId()).isNotNull();

        // The gate serializes this claim with any immediate wake on the same session.
        assertThat(deliveryGate.claimNextQueue(parent.getId(), Instant.now())).isNull();
        assertThat(notifications.deliverPending(id)).isFalse();
        assertThat(deliveryGate.claimNextQueue(parent.getId(), Instant.now())).isNull();
        assertThat(queueRepository.find(admitted.queueItemId(), activeUser.getId())).isEmpty();
        assertBackgroundHistory(admitted);
        assertThat(jdbc.queryForList("SELECT role FROM ai_chat_message WHERE session_id IN (?,?)",
                String.class, root.getId(), parent.getId())).containsExactly("background");
        assertThat(notifications.listByParentSession(root.getId())).isEmpty();
        verify(chatModelFactory, never()).resolveModel(any(), any());
    }

    @Test
    void backgroundDelegationReturnsRunningImmediatelyExcludesGetTaskResultAndWakesIdleParentOnce() throws Exception {
        AiChatSession parent = createParentSession();
        AiToolContext parentCtx = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);

        // Model callbacks expose delegateTask but NOT getTaskResult.
        List<String> registeredToolNames = Arrays.stream(engine.executionCallbacks(parentCtx, true))
                .map(cb -> cb.getToolDefinition().name())
                .toList();
        assertThat(registeredToolNames).contains("delegateTask").doesNotContain("getTaskResult");

        CountDownLatch childEntered = new CountDownLatch(1);
        CountDownLatch releaseChild = new CountDownLatch(1);
        CountDownLatch parentConsumed = new CountDownLatch(1);
        AtomicInteger parentReceivedNotifications = new AtomicInteger();

        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            var prompt = inv.getArgument(0, Prompt.class);
            var reports = reports(prompt);
            if (!reports.isEmpty()) {
                assertThat(reports).singleElement().asString().contains("<background-result kind=\"subagent\"", "42%");
                assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks()).isEmpty();
                parentReceivedNotifications.incrementAndGet();
                parentConsumed.countDown();
                return Flux.just(textResponse("已收到子任务汇报：磁盘使用率正常。"));
            }
            childEntered.countDown();
            assertThat(releaseChild.await(30, TimeUnit.SECONDS)).isTrue();
            return Flux.just(textResponse("子任务完成：磁盘占用 42%。"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);

        String rawAccepted = delegateTaskTool.forContext(parentCtx)
                .delegateTask("operations", "检查磁盘", "请检查磁盘占用");
        var accepted = JSON.readTree(rawAccepted);
        assertThat(accepted.path("status").asText()).isEqualTo("RUNNING");
        String childRunId = accepted.path("runId").asText();
        String childSessionId = accepted.path("childSessionId").asText();
        assertThat(childRunId).isNotBlank();
        assertThat(childSessionId).isNotBlank();
        assertThat(accepted.path("message").asText()).contains("<background-result kind=\"subagent\">");

        assertThat(childEntered.await(30, TimeUnit.SECONDS)).isTrue();
        releaseChild.countDown();

        var delivered = waitForDelivered(childRunId);
        assertThat(delivered).isNotNull();
        assertThat(delivered.terminalStatus()).isEqualTo("COMPLETED");
        assertThat(delivered.state()).isEqualTo("DELIVERED");
        assertThat(delivered.resultBody()).contains("磁盘占用 42%");
        assertThat(delivered.queueItemId()).isNotNull();

        // Trigger/verify idle parent wake consumes the notification once.
        assertThat(parentConsumed.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(parentReceivedNotifications.get()).isEqualTo(1);
        assertBackgroundHistory(delivered);

        // Repeat delivery or replay is strictly a no-op and never delivers twice.
        assertThat(notifications.deliverPending(delivered.notificationId())).isFalse();
        assertThat(notifications.replayPending()).isZero();
        assertThat(notifications.listByParentSession(parent.getId())).hasSize(1);
        await().atMost(10, TimeUnit.SECONDS).until(() -> !queueRepository.hasUnfinishedRun(parent.getId())
                && queueRepository.find(delivered.queueItemId(), activeUser.getId()).isEmpty());
        assertThat(parentReceivedNotifications).hasValue(1);
    }

    @Test
    void failedAndCancelledChildrenDeliverSingleTerminalNotification() throws Exception {
        AiChatSession parent = createParentSession();
        AiToolContext parentCtx = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);

        // A parent awakened by the failure must never satisfy the child's subscription latch.
        ChatModel parentModel = mock(ChatModel.class);
        when(parentModel.stream(any(Prompt.class))).thenReturn(Flux.just(textResponse("Received")));
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(parentModel, "mock", "parent"));
        ChatModel failingModel = mock(ChatModel.class);
        when(failingModel.stream(any(Prompt.class))).thenReturn(Flux.error(new IllegalStateException("upstream down")));
        when(chatModelFactory.resolveModel("mock", "mock-model"))
                .thenReturn(new ChatModelFactory.ResolvedModel(failingModel, "mock", "mock-model"));
        var failedResult = delegatedSessions.delegate(parentCtx, operationsDef(), "failing check", "run fail");
        var failedNotif = waitForDelivered(failedResult.runId());
        assertThat(failedNotif).isNotNull();
        assertThat(failedNotif.terminalStatus()).isEqualTo("FAILED");
        assertThat(failedNotif.state()).isEqualTo("DELIVERED");

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        ChatModel slowModel = mock(ChatModel.class);
        when(slowModel.stream(any(Prompt.class))).thenReturn(Flux.<ChatResponse>never()
                .doOnSubscribe(subscription -> started.countDown()).doOnCancel(cancelled::countDown));
        var slowAgent = operationsDef();
        slowAgent.setModelName("slow-child");
        when(chatModelFactory.resolveModel("mock", "slow-child"))
                .thenReturn(new ChatModelFactory.ResolvedModel(slowModel, "mock", "slow-child"));
        var cancelledResult = delegatedSessions.delegate(parentCtx, slowAgent, "cancel check", "run slow");
        assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
        runs.stop(cancelledResult.runId());
        assertThat(cancelled.await(10, TimeUnit.SECONDS)).isTrue();

        var cancelledNotif = waitForDelivered(cancelledResult.runId());
        assertThat(cancelledNotif).isNotNull();
        assertThat(cancelledNotif.terminalStatus()).isEqualTo("CANCELLED");
        assertThat(cancelledNotif.state()).isEqualTo("DELIVERED");
        assertThat(notifications.listByParentSession(parent.getId()))
                .extracting(SubagentTerminalNotificationService.Notification::childRunId)
                .containsExactlyInAnyOrder(failedResult.runId(), cancelledResult.runId());
        await().atMost(10, TimeUnit.SECONDS).until(() -> queueRepository.list(activeUser.getId(), parent.getId()).isEmpty()
                && !queueRepository.hasUnfinishedRun(parent.getId()));
        assertThat(jdbc.queryForList("SELECT content FROM ai_chat_message WHERE session_id=? AND role='background'",
                String.class, parent.getId())).containsExactlyInAnyOrder(failedNotif.resultBody(), cancelledNotif.resultBody());
    }

    @Test
    void waitingInputIsNotTerminalAndResumedChildDeliversTerminalNotificationOnce() throws Exception {
        AiChatSession parent = createParentSession();
        AiToolContext parentCtx = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);

        ChatModel model = mock(ChatModel.class);
        AtomicInteger childCalls = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            if (!reports(inv.getArgument(0, Prompt.class)).isEmpty()) {
                return Flux.just(textResponse("父会话已收到恢复后的子任务终态结果。"));
            }
            if (childCalls.incrementAndGet() == 1) {
                return Flux.just(toolCallResponse("call-ask-bg", "askUser",
                        "{\"question\":\"是否继续清理？\",\"options\":[\"继续\",\"取消\"]}"));
            }
            return Flux.just(textResponse("子任务经用户确认后执行成功。"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);

        var started = delegatedSessions.delegate(parentCtx, operationsDef(), "interactive subtask", "ask then finish");

        // Wait until child reaches WAITING_INPUT.
        var childSnap = await().atMost(10, TimeUnit.SECONDS)
                .until(() -> runs.snapshot(started.runId()), AiChatRuns.Snapshot::finalized);
        assertThat(childSnap.status()).isEqualTo("WAITING_INPUT");

        // WAITING_INPUT MUST NOT emit a terminal notification!
        assertThat(notifications.findByChildRunId(started.runId())).isEmpty();
        assertThat(notifications.listByParentSession(parent.getId())).isEmpty();

        // User answers the child question -> resumes child -> child completes -> delivers terminal notification to parent!
        var cont = continuations.findActiveBySession(started.childSessionId());
        assertThat(cont).isNotNull();
        assertThatThrownBy(() -> chatService.deleteSession(parent.getId(), activeUser.getId()))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        assertThat(sessionRepository.existsById(parent.getId())).isTrue();
        assertThat(continuations.find(cont.id())).isEqualTo(cont);
        questionService.answer(
                cont.waitRef(),
                new AiChatQuestionService.AnswerRequest("ANSWER", List.of("继续"), null, 1L),
                activeUser.getId(),
                "127.0.0.1");
        String resumedRunId = await().atMost(10, TimeUnit.SECONDS)
                .until(() -> continuations.find(cont.id()).successorRunId(), java.util.Objects::nonNull);
        assertThat(resumedRunId).isNotBlank();

        var delivered = waitForDelivered(resumedRunId);
        assertThat(delivered).isNotNull();
        assertThat(delivered.terminalStatus()).isEqualTo("COMPLETED");
        assertThat(delivered.state()).isEqualTo("DELIVERED");
        assertThat(delivered.resultBody()).contains("子任务经用户确认后执行成功");
        assertThat(notifications.listByParentSession(parent.getId())).hasSize(1);
        await().atMost(10, TimeUnit.SECONDS).until(() -> !queueRepository.hasUnfinishedRun(parent.getId())
                && queueRepository.find(delivered.queueItemId(), activeUser.getId()).isEmpty());
        assertBackgroundHistory(delivered);
        assertThat(childCalls).hasValue(2);
    }

    @Test
    void identicalReportAndHumanMessageKeepTheirIdentitiesAcrossAnAskAndResume() throws Exception {
        var parent = createParentSession();
        var child = createChildSession(parent, "ask_child");
        var model = mock(ChatModel.class);
        var prompts = new java.util.concurrent.CopyOnWriteArrayList<Prompt>();
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            prompts.add(call.getArgument(0, Prompt.class));
            return Flux.just(switch (prompts.size()) {
                case 1 -> textResponse("Received");
                case 2 -> toolCallResponse("confirm-report", "askUser", """
                        {"question":"Continue?","options":["yes","no"]}
                        """);
                default -> textResponse("Finished");
            });
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);
        notifications.recordAndDeliverForChildSession(child.getId(), "ask_worker", "COMPLETED",
                "42 percent", activeUser.getId(), "127.0.0.1");
        var report = waitForDelivered("ask_worker");
        await().atMost(10, TimeUnit.SECONDS).until(() -> !queueRepository.hasUnfinishedRun(parent.getId())
                && queueRepository.find(report.queueItemId(), activeUser.getId()).isEmpty());
        String envelope = SubagentTerminalNotificationService.renderSyntheticMessage(report);
        assertThat(prompts).hasSize(1);
        assertThat(reports(prompts.get(0))).containsExactly(envelope);

        var request = new AiChatRequest();
        request.setSessionId(parent.getId());
        request.setMessage(envelope);
        request.setEnableTools(true);
        var run = chatService.startRun(request, activeUser.getId(), "127.0.0.1");
        var wait = await().atMost(10, TimeUnit.SECONDS).until(() -> runs.snapshot(run.runId()), AiChatRuns.Snapshot::finalized);
        assertThat(wait.status()).isEqualTo("WAITING_INPUT");
        var continuation = continuations.findActiveBySession(parent.getId());
        var stored = continuations.payload(continuation).messages();
        assertThat(stored).filteredOn(m -> "background".equals(m.role())).singleElement().satisfies(m -> {
            assertThat(m.text()).isNull();
            assertThat(m.reportMessageId()).isEqualTo(jdbc.queryForObject(
                    "SELECT id FROM ai_chat_message WHERE session_id=? AND role='background'", Long.class, parent.getId()));
        });
        questionService.answer(continuation.waitRef(),
                new AiChatQuestionService.AnswerRequest("ANSWER", List.of("yes"), null, 1L),
                activeUser.getId(), "127.0.0.1");
        String successor = await().atMost(10, TimeUnit.SECONDS)
                .until(() -> continuations.find(continuation.id()).successorRunId(), java.util.Objects::nonNull);
        var done = await().atMost(10, TimeUnit.SECONDS).until(() -> runs.snapshot(successor), AiChatRuns.Snapshot::finalized);
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(prompts).hasSize(3);
        for (var prompt : prompts.subList(1, 3)) {
            assertThat(reports(prompt)).containsExactly(envelope);
            assertThat(prompt.getInstructions()).filteredOn(m -> m instanceof org.springframework.ai.chat.messages.UserMessage
                    && !m.getMetadata().containsKey(ContinuationPayload.REFERENCE)).extracting(m -> m.getText())
                    .containsExactly(envelope);
        }
        assertBackgroundHistory(report);
    }

    @Test
    void parentBusyReceivesNotificationAsSteerWithoutSecondParentRunAndReplayIsIdempotent() throws Exception {
        AiChatSession parent = createParentSession();
        createChildSession(parent, "child_busy_1");
        createChildSession(parent, "c_restart");
        CountDownLatch parentIter1Entered = new CountDownLatch(1);
        CountDownLatch releaseParentIter1 = new CountDownLatch(1);
        var received = new java.util.concurrent.CopyOnWriteArrayList<Prompt>();

        ChatModel model = mock(ChatModel.class);
        AtomicInteger parentSteps = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            int step = parentSteps.incrementAndGet();
            if (step == 1) {
                parentIter1Entered.countDown();
                assertThat(releaseParentIter1.await(30, TimeUnit.SECONDS)).isTrue();
                return Flux.just(toolCallResponse("c-parent-1", "calculate", "{\"expression\":\"1+1\"}"));
            }
            received.add(inv.getArgument(0, Prompt.class));
            if (step == 2) return Flux.just(toolCallResponse("busy-ask", "askUser", """
                    {"question":"Continue?","options":["yes","no"]}
                    """));
            return Flux.just(textResponse("父会话在边界内合并了子任务结果。"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);

        AiChatRequest parentReq = new AiChatRequest();
        parentReq.setSessionId(parent.getId());
        parentReq.setMessage("主任务进行中");
        parentReq.setEnableTools(true);
        var parentRun = chatService.startRun(parentReq, activeUser.getId(), "127.0.0.1");
        assertThat(parentIter1Entered.await(30, TimeUnit.SECONDS)).isTrue();

        // While parent run is OPEN, deliver a child terminal notification -> must enter inbox as STEER, NOT open 2nd parent run!
        String notifId = notifications.recordAndDeliver(
                parent.getId(), "child_busy_1", "run_busy_1",
                activeUser.getId(), "127.0.0.1", "operations", "busy check",
                "COMPLETED", "busy-child-output");
        assertThat(notifId).isNotBlank();
        var stored = notifications.findByChildRunId("run_busy_1").orElseThrow();
        assertThat(stored.state()).isEqualTo("DELIVERED");
        var queueRow = queueRepository.find(stored.queueItemId(), activeUser.getId()).orElseThrow();
        assertThat(queueRow.delivery()).isEqualTo(AiChatQueueRepository.DELIVERY_STEER);

        // Release parent iteration 1 -> parent picks up the steer notification at iteration 2 boundary in the SAME run!
        releaseParentIter1.countDown();
        var parentFinal = await().atMost(10, TimeUnit.SECONDS)
                .until(() -> runs.snapshot(parentRun.runId()), AiChatRuns.Snapshot::finalized);
        assertThat(parentFinal.status()).isEqualTo("WAITING_INPUT");
        String envelope = SubagentTerminalNotificationService.renderSyntheticMessage(stored);
        assertThat(received).singleElement().satisfies(p -> assertThat(reports(p)).containsExactly(envelope));
        assertThat(parentSteps).hasValue(2);
        assertThat(queueRepository.find(stored.queueItemId(), activeUser.getId())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_snapshot WHERE session_id=?",
                Integer.class, parent.getId())).isOne();
        assertBackgroundHistory(stored);

        var waiting = continuations.findActiveBySession(parent.getId());
        assertThat(waiting.suspendedRunId()).isEqualTo(parentRun.runId());
        questionService.answer(waiting.waitRef(),
                new AiChatQuestionService.AnswerRequest("ANSWER", List.of("yes"), null, 1L),
                activeUser.getId(), "127.0.0.1");
        String successor = await().atMost(10, TimeUnit.SECONDS)
                .until(() -> continuations.find(waiting.id()).successorRunId(), java.util.Objects::nonNull);
        var resumed = await().atMost(10, TimeUnit.SECONDS).until(() -> runs.snapshot(successor), AiChatRuns.Snapshot::finalized);
        assertThat(resumed.status()).isEqualTo("COMPLETED");
        assertThat(parentSteps).hasValue(3);
        assertThat(reports(received.get(1))).containsExactly(envelope);
        assertBackgroundHistory(stored);

        // Restart replay & UNKNOWN / WAITING_INPUT safety checks:
        assertThat(notifications.record(parent.getId(), "c_unk", "r_unk", activeUser.getId(), "127.0.0.1",
                "operations", "unk", "UNKNOWN", "never")).isNull();
        assertThat(notifications.record(parent.getId(), "c_wait", "r_wait", activeUser.getId(), "127.0.0.1",
                "operations", "wait", "WAITING_INPUT", "never")).isNull();
        assertThat(notifications.record(parent.getId(), "c_int", "r_int", activeUser.getId(), "127.0.0.1",
                "operations", "int", "INTERRUPTED", "never")).isNull();

        // Simulate a PENDING notification surviving process restart: replay delivers once and never re-runs child.
        jdbc.update("INSERT INTO ai_chat_subagent_notification "
                + "(notification_id,parent_session_id,child_session_id,child_run_id,user_id,source_ip,agent_name,description,terminal_status,result_body,state) "
                + "VALUES ('subnotif_restart_1',?,'c_restart','r_restart',?,'127.0.0.1','operations','after restart','COMPLETED','replayed result','PENDING')",
                parent.getId(), activeUser.getId());
        assertThat(notifications.replayPending()).isEqualTo(1);
        assertThat(notifications.replayPending()).isZero();
        var replayed = notifications.findByChildRunId("r_restart").orElseThrow();
        assertThat(replayed.state()).isEqualTo("DELIVERED");
        assertThat(replayed.queueItemId()).isNotNull();
        await().atMost(10, TimeUnit.SECONDS).until(() -> !queueRepository.hasUnfinishedRun(parent.getId())
                && queueRepository.find(replayed.queueItemId(), activeUser.getId()).isEmpty());
        assertThat(parentSteps).hasValue(4);
        assertThat(reports(received.get(2))).containsExactly(envelope,
                SubagentTerminalNotificationService.renderSyntheticMessage(replayed));
        assertThat(jdbc.queryForList("SELECT content FROM ai_chat_message WHERE session_id=? AND role='background' ORDER BY id",
                String.class, parent.getId())).containsExactly("busy-child-output", "replayed result");
    }
}
