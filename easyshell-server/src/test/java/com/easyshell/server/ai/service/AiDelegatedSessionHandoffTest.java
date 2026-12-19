package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentExecutionResolver;
import com.easyshell.server.ai.agent.DelegateTaskTool;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiDelegatedSessionHandoffTest {
    private final AiDelegatedSessionWriter writer = mock(AiDelegatedSessionWriter.class);
    private final OrchestratorEngine engine = mock(OrchestratorEngine.class);
    private final AiDelegatedSessionServiceTest.ChildDatabase db = new AiDelegatedSessionServiceTest.ChildDatabase();
    private final JdbcChatRunStore store = spy(db.store);
    private final SubagentTerminalNotificationService notices = mock(SubagentTerminalNotificationService.class);
    private final SessionMutationLease leases = new SessionMutationLease();
    private final AiToolContext parent = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
    private final AiToolContext child = new AiToolContext(7L, "ip", "child", parent.scope());
    private final LinkedBlockingQueue<Runnable> scheduled = new LinkedBlockingQueue<>();
    private final CompletableFuture<ChatRunEndedEvent> ended = new CompletableFuture<>();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private boolean rejectSchedule;
    private final AiChatRuns runs = new AiChatRuns(store) {
        @Override void scheduleSubscription(Runnable task) {
            scheduled.add(task);
            if (rejectSchedule) throw new RejectedExecutionException();
        }
    };
    private final AiDelegatedSessionService service = new AiDelegatedSessionService(writer, runs, engine);

    @BeforeEach void setUp() {
        service.setExecutionServices(db.turns, notices, leases, db.jdbc);
        runs.setEventPublisher(event -> {
            if (event instanceof ChatRunEndedEvent terminal && "child".equals(terminal.sessionId())) {
                ended.complete(terminal);
            }
        });
        db.stageChild(writer, parent, child);
        when(writer.complete(eq(child), anyString(), anyString())).thenAnswer(call -> db.append(call.getArgument(1)));
    }

    @AfterEach void cleanUp() {
        release.countDown();
        service.shutdownWorkers();
        runs.shutdownFlushWorkers();
        db.jdbc.execute("SHUTDOWN");
    }

    private void barrier() throws InterruptedException {
        entered.countDown();
        assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
    }

    private AiDelegatedSessionService.Result delegate() {
        return service.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "prompt");
    }

    private void assertFenced(String id) {
        assertThat(runs.snapshot(id).finalized()).isFalse();
        assertThat(runs.isActive(id)).isTrue();
        assertThat(leases.isHeld("child")).isTrue();
        assertThat(ended).isNotDone();
        verifyNoInteractions(notices);
    }

    @ParameterizedTest
    @CsvSource({"COMPLETED,success", "WAITING_INPUT,waiting_input", "FAILED,failed"})
    void admissionReturnsImmediatelyButReadsHideUncommittedResultsWhileAnotherSessionFinishes(String status, String audit)
            throws Exception {
        var sessions = mock(AiChatSessionRepository.class);
        var source = new AiChatSession();
        source.setId("parent");
        var target = new AiChatSession();
        target.setId("child");
        target.setParentSessionId("parent");
        when(sessions.findById("parent")).thenReturn(Optional.of(source));
        when(sessions.findById("child")).thenReturn(Optional.of(target));
        service.setResultAccess(sessions, mock(LiteUserAccess.class));
        doAnswer(call -> {
            var run = OrchestrationRun.current();
            run.append("answer");
            call.<FluxSink<AgentEvent>>getArgument(4).next(AgentEvent.content("answer"));
            if ("WAITING_INPUT".equals(status)) run.markWaitingInput();
            if ("FAILED".equals(status)) throw new IllegalStateException();
            return null;
        }).when(engine).executeAsSubAgent(any(), anyString(), any(), eq(child), any());
        doAnswer(call -> {
            barrier();
            return call.callRealMethod();
        }).when(store).saveDelegatedTerminal(any(), any(), any());

        var receipt = delegate();
        String id = receipt.runId();
        assertThat(receipt).isEqualTo(new AiDelegatedSessionService.Result("child", id, "RUNNING", ""));
        assertThat(store.find(id).orElseThrow().finished()).isFalse();
        var subscription = CompletableFuture.runAsync(scheduled.remove());
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertFenced(id);
            assertThat(service.result(parent, id)).isEqualTo(receipt);
            var other = new CompletableFuture<Void>();
            var independent = runs.start("other", Flux.empty(), other, () -> null);
            scheduled.remove().run();
            other.complete(null);
            assertThat(runs.snapshot(independent.runId()).status()).isEqualTo("COMPLETED");
            assertThat(ended).isNotDone();
        } finally {
            release.countDown();
        }
        assertThat(ended.get(5, TimeUnit.SECONDS).status()).isEqualTo(status);
        assertThat(service.result(parent, id)).isEqualTo(new AiDelegatedSessionService.Result("child", id, status, "answer"));
        assertThat(runs.snapshot(id).assistantMessageId()).isEqualTo(42L);
        assertThat(leases.isHeld("child")).isFalse();
        verify(writer).complete(child, "answer", audit);
        subscription.get(5, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lateSubscriptionCannotFinalizeDuringUserOrParentCancellation(boolean byUser) throws Exception {
        var owner = new OrchestrationRun();
        doAnswer(call -> { barrier(); return db.append(""); }).when(writer).complete(child, "", "cancelled");
        String id = owner.call(this::delegate).runId();
        var stopping = CompletableFuture.runAsync(() -> {
            if (byUser) runs.stop(id);
            else owner.cancel();
        });
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            scheduled.remove().run();
            assertFenced(id);
            assertThat(runs.snapshot(id).assistantMessageId()).isNull();
        } finally {
            release.countDown();
        }
        stopping.get(5, TimeUnit.SECONDS);
        assertThat(runs.snapshot(id).status()).isEqualTo("CANCELLED");
        assertThat(runs.snapshot(id).assistantMessageId()).isEqualTo(42L);
        assertThat(ended).isCompletedWithValue(new ChatRunEndedEvent("child", id, "CANCELLED", byUser, false));
        assertThat(leases.isHeld("child")).isFalse();
        verify(writer).complete(child, "", "cancelled");
        verify(notices).record(eq("parent"), eq("child"), eq(id), eq(7L), eq("ip"), anyString(),
                eq("task"), eq("CANCELLED"), eq(""));
        verifyNoMoreInteractions(notices);
        verify(engine).initializeChildTools(eq(child), any(), eq(java.util.List.of()), eq(java.util.List.of()));
        verifyNoMoreInteractions(engine);
    }

    @Test void parentCancellationReturnsButChildRemainsFencedUntilItsCallbackExits() throws Exception {
        var owner = new OrchestrationRun();
        var worker = new AtomicReference<OrchestrationRun>();
        doAnswer(call -> {
            worker.set(OrchestrationRun.current());
            barrier();
            worker.get().append("late");
            return null;
        }).when(engine).executeAsSubAgent(any(), anyString(), any(), eq(child), any());
        String id = owner.call(this::delegate).runId();
        scheduled.remove().run();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            owner.cancel();
            assertThat(worker.get().isCancelled()).isTrue();
            assertFenced(id);
            verify(writer, never()).complete(any(), anyString(), anyString());
        } finally {
            release.countDown();
        }
        assertThat(ended.get(5, TimeUnit.SECONDS)).isEqualTo(new ChatRunEndedEvent("child", id, "CANCELLED", false, false));
        verify(writer).complete(child, "", "cancelled");
        verify(notices).record(eq("parent"), eq("child"), eq(id), eq(7L), eq("ip"), anyString(),
                eq("task"), eq("CANCELLED"), eq(""));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopCannotChangeTheDecisionOnceMessagePersistenceBegins(boolean waiting) throws Exception {
        var owner = new OrchestrationRun();
        doAnswer(call -> {
            if (waiting) OrchestrationRun.current().markWaitingInput();
            return null;
        }).when(engine).executeAsSubAgent(any(), anyString(), any(), eq(child), any());
        String audit = waiting ? "waiting_input" : "success";
        doAnswer(call -> { barrier(); return db.append(""); }).when(writer).complete(child, "", audit);
        String id = owner.call(this::delegate).runId();
        var subscription = CompletableFuture.runAsync(scheduled.remove());
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            runs.stop(id);
            owner.cancel();
            assertFenced(id);
            assertThat(runs.snapshot(id).status()).isEqualTo("RUNNING");
        } finally {
            release.countDown();
        }
        var status = waiting ? "WAITING_INPUT" : "COMPLETED";
        assertThat(ended.get(5, TimeUnit.SECONDS)).isEqualTo(new ChatRunEndedEvent("child", id, status, false, waiting));
        verify(writer).complete(child, "", audit);
        if (waiting) verifyNoInteractions(notices);
        else verify(notices).record(eq("parent"), eq("child"), eq(id), eq(7L), eq("ip"), anyString(),
                eq("task"), eq("COMPLETED"), eq(""));
        subscription.get(5, TimeUnit.SECONDS);
    }

    @Test void asyncDeliveryWaitsForAcknowledgementOfTheActualWorkerResponse() throws Exception {
        var delivered = new CompletableFuture<String>();
        doAnswer(call -> {
            call.<FluxSink<AgentEvent>>getArgument(4).next(AgentEvent.content("display only"));
            call.getArgument(2, OrchestrationRun.class).append("worker response");
            return null;
        }).when(engine).executeAsSubAgent(any(), anyString(), any(), eq(child), any());
        when(notices.record(eq("parent"), eq("child"), anyString(), eq(7L), eq("ip"), anyString(),
                eq("task"), eq("COMPLETED"), eq("worker response"))).thenReturn("notice");
        when(notices.deliverPending(anyString())).thenAnswer(call -> {
            delivered.complete(call.getArgument(0));
            return true;
        });
        doAnswer(call -> {
            var messageId = call.callRealMethod();
            barrier();
            return messageId;
        }).when(store).saveDelegatedTerminal(any(), any(), any());
        String id = delegate().runId();
        scheduled.remove().run();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(store.find(id).orElseThrow().finished()).isTrue();
            assertThat(runs.snapshot(id).finalized()).isFalse();
            assertThat(leases.isHeld("child")).isTrue();
            assertThat(ended).isNotDone();
            verify(notices, never()).deliverPending(anyString());
        } finally {
            release.countDown();
        }
        assertThat(delivered.get(5, TimeUnit.SECONDS)).isEqualTo("notice");
        assertThat(ended.get(5, TimeUnit.SECONDS).status()).isEqualTo("COMPLETED");
        assertThat(runs.snapshot(id).content()).isEqualTo("display only");
        assertThat(leases.isHeld("child")).isFalse();
        verify(notices).record(eq("parent"), eq("child"), eq(id), eq(7L), eq("ip"), anyString(),
                eq("task"), eq("COMPLETED"), eq("worker response"));
        verify(notices).deliverPending("notice");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void registrationOrSchedulingRejectionStillBindsOneFailedMessageAndReleasesOwnership(boolean scheduling) {
        rejectSchedule = scheduling;
        if (!scheduling) {
            var turns = spy(db.turns);
            doThrow(new RejectedExecutionException()).when(turns).publish(any());
            service.setExecutionServices(turns, notices, leases, db.jdbc);
        }
        var admission = delegate();
        if (scheduling) scheduled.remove().run();
        assertThat(scheduled).isEmpty();
        assertThat(ended).isCompleted();
        var snapshot = runs.snapshot(ended.getNow(null).runId());
        assertThat(admission).isEqualTo(new AiDelegatedSessionService.Result("child", snapshot.runId(), "ACCEPTED", ""));
        assertThat(snapshot.status()).isEqualTo("FAILED");
        assertThat(snapshot.assistantMessageId()).isEqualTo(42L);
        assertThat(leases.isHeld("child")).isFalse();
        verify(writer).complete(child, "", "failed");
        verify(engine).initializeChildTools(eq(child), any(), eq(java.util.List.of()), eq(java.util.List.of()));
        verifyNoMoreInteractions(engine);
    }

    private ServerToolInvocation.Captured<String> invokeTool() {
        var resolver = mock(AgentExecutionResolver.class);
        when(resolver.delegation("expert")).thenReturn(AiDelegatedSessionWriterTest.definition());
        var tool = new DelegateTaskTool(resolver, service).forContext(parent);
        return ServerToolInvocation.capture("call-1", parent, "delegateTask", () ->
                tool.delegateTask("expert", "task", "prompt"));
    }

    @Test void admissionRejectionBeforeRegistrationReleasesTheUnclaimedLease() {
        doThrow(new BusinessException(409, "unavailable")).when(engine)
                .initializeChildTools(eq(child), any(), anyList(), anyList());
        var call = invokeTool();
        assertThat(call.outcome()).isEqualTo(new ToolOutcome("call-1", "delegateTask",
                ToolOutcome.Status.REJECTED, "CHILD_OR_SELECTION_UNAVAILABLE"));
        assertThat(call.value()).contains("\"executed\":false").doesNotContain("childSessionId", "runId");
        assertThat(leases.isHeld("child")).isFalse();
        assertThat(store.latest("child")).isEmpty();
        assertThat(scheduled).isEmpty();
        verify(store).admit(any(), any());
        verifyNoInteractions(notices);
    }

    @Test void lostCommitReplyBeforeRegistrationRecoversOnlyTheAdmittedChildAndReleasesTheLease() {
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("private diagnostic");
        }).when(store).admit(any(), any());
        var call = invokeTool();
        assertThat(call.failure()).isNull();
        assertThat(call.admitted()).isTrue();
        assertThat(call.outcome()).isEqualTo(new ToolOutcome("call-1", "delegateTask",
                ToolOutcome.Status.ACCEPTED, "DELEGATION_ADMITTED"));
        assertThat(leases.isHeld("child")).isFalse();
        assertThat(runs.activeRunId("child")).isNull();
        assertThat(scheduled).isEmpty();
        verify(writer, never()).complete(any(), anyString(), anyString());
        verify(store).interruptAdmission(isNull(), anyString());
        var snapshot = store.latest("child").orElseThrow().snapshot();
        assertThat(call.value()).contains("\"childSessionId\":\"child\"", "\"runId\":\"" + snapshot.runId() + "\"",
                        "\"status\":\"ACCEPTED\"")
                .doesNotContain("private diagnostic", "prompt", "RUNNING", "COMPLETED");
        assertThat(snapshot.status()).isEqualTo("INTERRUPTED");
        verify(store).admit(any(), any());
        verify(writer).create(eq(parent), eq("child"), any(), eq("task"), eq("prompt"));
        db.assertDelegation(snapshot.runId());
        assertThat(db.jdbc.queryForList("SELECT role FROM ai_chat_message", String.class)).containsExactly("user");
        db.turns.reconcile();
        assertThat(db.turns.current("child").activeRunId()).isNull();
        verifyNoInteractions(notices);
        verify(engine).initializeChildTools(eq(child), any(), eq(java.util.List.of()), eq(java.util.List.of()));
        verifyNoMoreInteractions(engine);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE ai_chat_session SET user_id=8 WHERE id='child'",
            "UPDATE ai_chat_session SET parent_session_id='PARENT' WHERE id='child'",
            "UPDATE ai_chat_run_snapshot SET session_id='parent'",
            "UPDATE ai_chat_run_snapshot SET run_id='different'",
            "UPDATE ai_chat_run_attempt SET session_id='parent'",
            "UPDATE ai_chat_run_attempt SET attempt_no=2",
            "UPDATE ai_chat_turn SET user_id=8",
            "UPDATE ai_chat_input SET execution_user_id=8",
            "UPDATE ai_chat_input SET source_ref='PARENT'",
            "UPDATE ai_chat_input SET input_kind='CHAT'",
            "UPDATE ai_chat_message SET content='PROMPT' WHERE id=41",
            "DELETE FROM ai_chat_input"
    })
    void lostCommitReplyCannotCertifyDifferentOrIncompleteAdmission(String mutation) {
        doAnswer(call -> {
            call.callRealMethod();
            assertThat(db.jdbc.update(mutation)).isOne();
            throw new IllegalStateException("private diagnostic");
        }).when(store).admit(any(), any());
        var call = invokeTool();
        assertThat(call.failure()).isNull();
        assertThat(call.admitted()).isTrue();
        assertThat(call.outcome()).isEqualTo(new ToolOutcome("call-1", "delegateTask",
                ToolOutcome.Status.UNKNOWN, "OUTCOME_UNKNOWN"));
        assertThat(call.value()).contains("\"retryable\":false").doesNotContain("childSessionId", "runId", "private diagnostic");
        assertThat(scheduled).isEmpty();
        assertThat(leases.isHeld("child")).isFalse();
        verify(store).admit(any(), any());
        verify(writer).create(eq(parent), eq("child"), any(), eq("task"), eq("prompt"));
        verify(engine).initializeChildTools(eq(child), any(), anyList(), anyList());
        verifyNoMoreInteractions(engine, notices);
    }

    @Test void rolledBackFollowUpCannotBorrowAnEarlierReceiptForTheSameChildAndPrompt() throws Exception {
        var first = delegate();
        runs.stop(first.runId());
        scheduled.remove().run();
        db.turns.onRunEnded(ended.get(5, TimeUnit.SECONDS));
        var lost = new IllegalStateException("lost admission");
        when(writer.followUp(eq(parent), eq(child), any(), eq("prompt"))).thenAnswer(call -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) { throw lost; }
            });
            db.jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(43,'child','user','prompt')");
            var task = new AiChatMessage();
            task.setId(43L);
            task.setSessionId("child");
            task.setRole("user");
            task.setContent("prompt");
            return task;
        });
        assertThatThrownBy(() -> service.delegate(parent, AiDelegatedSessionWriterTest.definition(),
                "task", "prompt", "child", java.util.List.of(), java.util.List.of())).isSameAs(lost);
        db.assertDelegation(first.runId());
        verify(writer).followUp(eq(parent), eq(child), any(), eq("prompt"));
        verify(store, times(2)).admit(any(), any());
        assertThat(leases.isHeld("child")).isFalse();
        assertThat(scheduled).isEmpty();
    }

    @Test void missingCommitReplyAndUnavailableEvidenceLeaveOneUnconfirmedSubmission() {
        var unavailable = mock(JdbcTemplate.class);
        service.setExecutionServices(db.turns, notices, leases, unavailable);
        doThrow(new IllegalStateException("private lookup detail")).when(unavailable)
                .query(anyString(), org.mockito.ArgumentMatchers.<ResultSetExtractor<Boolean>>any(), any(Object[].class));
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("private commit detail");
        }).when(store).admit(any(), any());
        var call = invokeTool();
        assertThat(call.outcome().status()).isEqualTo(ToolOutcome.Status.UNKNOWN);
        assertThat(call.value()).contains("\"retryable\":false").doesNotContain("private", "runId", "childSessionId");
        verify(unavailable).query(anyString(), org.mockito.ArgumentMatchers.<ResultSetExtractor<Boolean>>any(), any(Object[].class));
        verifyNoMoreInteractions(unavailable);
        verify(store).admit(any(), any());
        assertThat(scheduled).isEmpty();
        assertThat(leases.isHeld("child")).isFalse();
        db.assertDelegation(store.latest("child").orElseThrow().snapshot().runId());
    }

    @Test void waitingChildRetainsItsLeaseThroughRetryWithoutNotifyingTheParent() throws Exception {
        doAnswer(call -> {
            OrchestrationRun.current().markWaitingInput();
            return null;
        }).when(engine).executeAsSubAgent(any(), anyString(), any(), eq(child), any());
        var attempts = new AtomicInteger();
        doAnswer(call -> {
            if (attempts.incrementAndGet() == 1) {
                entered.countDown();
                throw new IllegalStateException();
            }
            return call.callRealMethod();
        }).when(store).saveDelegatedTerminal(any(), any(), any());
        var receipt = delegate();
        assertThat(receipt.status()).isEqualTo("RUNNING");
        scheduled.remove().run();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertFenced(receipt.runId());
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> {
            runs.flushPending();
            return ended.isDone();
        });
        assertThat(ended).isCompletedWithValue(new ChatRunEndedEvent("child", receipt.runId(), "WAITING_INPUT", false, true));
        assertThat(store.find(receipt.runId()).orElseThrow().snapshot().status()).isEqualTo("WAITING_INPUT");
        assertThat(attempts).hasValue(2);
        assertThat(leases.isHeld("child")).isFalse();
        verify(writer).create(eq(parent), eq("child"), any(), eq("task"), eq("prompt"));
        db.assertDelegation(receipt.runId());
        verify(writer).complete(child, "", "waiting_input");
        verifyNoInteractions(notices);
    }

    @Test void alreadyCancelledParentCannotStrandTheCallerInsideTheTerminalSave() throws Exception {
        var owner = new OrchestrationRun();
        doAnswer(call -> {
            barrier();
            return call.callRealMethod();
        }).when(store).saveDelegatedTerminal(any(), any(), any());
        var receipt = owner.call(() -> {
            owner.cancel();
            return delegate();
        });
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(receipt.status()).isEqualTo("STOPPING");
            scheduled.remove().run();
            assertFenced(receipt.runId());
        } finally {
            release.countDown();
        }
        assertThat(ended.get(5, TimeUnit.SECONDS).status()).isEqualTo("CANCELLED");
        assertThat(leases.isHeld("child")).isFalse();
        verify(writer).complete(child, "", "cancelled");
        verify(engine).initializeChildTools(eq(child), any(), eq(java.util.List.of()), eq(java.util.List.of()));
        verifyNoMoreInteractions(engine);
    }

    @Test void terminalRetryAloneReleasesTheLeaseAndPublishesCancellation() {
        var attempts = new AtomicInteger();
        doAnswer(call -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException();
            return call.callRealMethod();
        }).when(store).saveDelegatedTerminal(any(), any(), any());
        var receipt = delegate();
        String id = receipt.runId();
        assertThat(receipt.status()).isEqualTo("RUNNING");
        runs.stop(id);
        scheduled.remove().run();
        assertFenced(id);
        assertThatThrownBy(() -> runs.start("child", Flux.empty(), new CompletableFuture<>(), () -> null))
                .isInstanceOf(BusinessException.class);
        runs.flushPending();
        assertThat(leases.isHeld("child")).isFalse();
        assertThat(runs.snapshot(id).assistantMessageId()).isEqualTo(42L);
        assertThat(store.find(id).orElseThrow().snapshot().status()).isEqualTo("CANCELLED");
        assertThat(ended).isCompletedWithValue(new ChatRunEndedEvent("child", id, "CANCELLED", true, false));
        assertThat(attempts).hasValue(2);
        verify(writer).complete(child, "", "cancelled");
        verify(notices).record(eq("parent"), eq("child"), eq(id), eq(7L), eq("ip"), anyString(),
                eq("task"), eq("CANCELLED"), eq(""));
        verify(engine).initializeChildTools(eq(child), any(), eq(java.util.List.of()), eq(java.util.List.of()));
        verifyNoMoreInteractions(engine);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unstartedOrdinaryAndResumedSourcesReleaseTheirLeaseWithoutSubscribing(boolean resume) {
        var finalized = new CompletableFuture<Void>();
        leases.reserveUntilFinalized("child", finalized);
        var subscriptions = new AtomicInteger();
        var source = Flux.<AgentEvent>empty().doOnSubscribe(ignored -> subscriptions.incrementAndGet());
        var row = mock(AiChatContinuationService.Row.class);
        when(row.sessionId()).thenReturn("child");
        when(row.id()).thenReturn("claim");
        var started = resume
                ? runs.startContinuation(row, source, finalized, () -> null, ignored -> {}, null, ignored -> true)
                : runs.startAdmitted("child", source, finalized, () -> null, ignored -> {}, null, ignored -> {});
        runs.stop(started.runId());
        scheduled.remove().run();
        assertThat(subscriptions).hasValue(0);
        assertThat(finalized).isCompleted();
        assertThat(leases.isHeld("child")).isFalse();
        assertThat(runs.snapshot(started.runId()).status()).isEqualTo("CANCELLED");
    }
}
