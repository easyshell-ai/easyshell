package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContinuationAdmissionTest {
    private static final String SESSION = "chat_recovery";
    private static final String ORIGIN = "suspended-run";
    private static final String WAIT_REF = "wait-ref";

    private JdbcTemplate jdbc;
    private TransactionTemplate decision;
    private AiChatContinuationService continuations;
    private ChatTurnService turns;
    private JdbcChatRunStore store;
    private AiChatRuns runs;
    private AiChatService chat;
    private ContinuationResumer resumer;
    private final AtomicInteger subscriptions = new AtomicInteger();
    private final CompletableFuture<String> subscribed = new CompletableFuture<>();
    private final CompletableFuture<Void> finalized = new CompletableFuture<>();

    @BeforeEach void setup() {
        var dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,1,'test',0)", SESSION);
        var manager = new DataSourceTransactionManager(dataSource);
        decision = new TransactionTemplate(manager);
        var json = new ObjectMapper();
        continuations = new AiChatContinuationService(jdbc, json, manager);
        turns = new ChatTurnService(jdbc, manager, ignored -> {});
        store = new JdbcChatRunStore(new ChatRunRepository(jdbc), json, manager);
        runs = new AiChatRuns(store);
        chat = mock(AiChatService.class);
        resumer = new ContinuationResumer(continuations, chat);
        resumer.onStartup();
        turns.onRunStarted(SESSION, 1L, ORIGIN, null, null, true);
        store.save(new ChatRunRecord(new AiChatRuns.Snapshot(ORIGIN, SESSION, "WAITING_INPUT", 1, 0,
                "", false, List.of(), "PERSISTENT"), true));
        when(chat.resumeChatRun(any(AiChatContinuationService.Row.class)))
                .thenAnswer(call -> start(call.getArgument(0), runs));
    }

    @Test void acknowledgementLostAfterTheSourceStartsDoesNotScheduleAnotherRun() throws Exception {
        String id = waitFor("MAIN", "QUESTION", WAIT_REF);
        ready(WAIT_REF, "QUESTION");
        when(chat.resumeChatRun(any(AiChatContinuationService.Row.class))).thenAnswer(call -> {
            start(call.getArgument(0), runs);
            subscribed.get(5, TimeUnit.SECONDS);
            throw new IllegalStateException("lost start acknowledgement");
        });

        assertThat(resumer.tryResume(id)).isNull();
        String successor = subscribed.get(5, TimeUnit.SECONDS);
        resumer.retryReady();
        assertThat(resumer.tryResume(id)).isNull();
        assertHandoff(id, successor);
        assertThat(subscriptions).hasValue(1);
        finalized.complete(null);
    }

    @Test void acknowledgementLostOnTheDatabaseCommitInterruptsTheExactSuccessor() {
        String id = waitFor("MAIN", "RISK_CONFIRMATION", WAIT_REF);
        ready(WAIT_REF, "RISK_CONFIRMATION");
        var lostAckStore = new JdbcChatRunStore(new ChatRunRepository(jdbc), new ObjectMapper(),
                decision.getTransactionManager()) {
            @Override public boolean admit(ChatRunRecord record, BooleanSupplier register) {
                super.admit(record, register);
                throw new IllegalStateException("lost commit acknowledgement");
            }
        };
        var lostAck = new AiChatRuns(lostAckStore);
        when(chat.resumeChatRun(any(AiChatContinuationService.Row.class)))
                .thenAnswer(call -> start(call.getArgument(0), lostAck));

        assertThat(resumer.tryResume(id)).isNull();
        String successor = continuations.find(id).successorRunId();
        assertHandoff(id, successor);
        assertThat(store.find(successor).orElseThrow().snapshot().status()).isEqualTo("INTERRUPTED");
        turns.reconcile();
        resumer.retryReady();
        assertThat(turns.current(SESSION).status()).isEqualTo("FAILED");
        assertThat(turns.current(SESSION).lastError()).isEqualTo("INTERRUPTED");
        assertThat(continuations.find(id).successorRunId()).isEqualTo(successor);
        assertThat(subscriptions).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rolledBackRegistrationIsRetryableWithoutLeavingAnAttemptOrSuccessor(boolean rejectAttempt) throws Exception {
        String id = waitFor("MAIN", "QUESTION", WAIT_REF);
        ready(WAIT_REF, "QUESTION");
        String table = rejectAttempt ? "ai_chat_run_attempt" : "ai_chat_run_snapshot";
        String check = rejectAttempt ? "attempt_no=1" : "run_id='" + ORIGIN + "'";
        jdbc.execute("ALTER TABLE " + table + " ADD CONSTRAINT reject_successor CHECK (" + check + ")");

        assertThat(resumer.tryResume(id)).isNull();
        assertThat(continuations.find(id).state()).isEqualTo("READY");
        assertThat(continuations.find(id).successorRunId()).isNull();
        assertThat(turns.current(SESSION).activeRunId()).isEqualTo(ORIGIN);
        assertThat(turns.attempts(turns.current(SESSION).id())).hasSize(1);
        assertThat(subscriptions).hasValue(0);

        jdbc.execute("ALTER TABLE " + table + " DROP CONSTRAINT reject_successor");
        String successor = resumer.tryResume(id);
        assertThat(subscribed.get(5, TimeUnit.SECONDS)).isEqualTo(successor);
        assertHandoff(id, successor);
        finalized.complete(null);
    }

    @Test void restartInterruptsTheCommittedSuccessorWithoutReplayingTheWait() {
        String id = waitFor("MAIN", "QUESTION", WAIT_REF);
        ready(WAIT_REF, "QUESTION");
        var claim = continuations.claimReady(id);
        String successor = "committed-before-crash";
        var snapshot = new AiChatRuns.Snapshot(successor, SESSION, "RUNNING", 1, 0, "", false,
                List.of(), "PERSISTENT");
        assertThat(store.admit(new ChatRunRecord(snapshot, false), () -> {
            if (!continuations.bindSuccessor(claim, successor)) return false;
            turns.registerResume(claim, successor, null, null);
            return true;
        })).isTrue();

        var restarted = new AiChatRuns(store);
        resumer.onStartup();
        turns.reconcile();

        assertHandoff(id, successor);
        assertThat(restarted.snapshot(successor).status()).isEqualTo("INTERRUPTED");
        assertThat(turns.current(SESSION).lastError()).isEqualTo("INTERRUPTED");
        assertThat(resumer.tryResume(id)).isNull();
        assertThat(subscriptions).hasValue(0);
    }

    @Test void newerTurnIsNotAdoptedByAnOldClaim() {
        String id = waitFor("MAIN", "QUESTION", WAIT_REF);
        ready(WAIT_REF, "QUESTION");
        var claim = continuations.claimReady(id);
        turns.markRunFailed(SESSION, ORIGIN, "INTERRUPTED");
        turns.onRunStarted(SESSION, 1L, "new-user-run", null, null, true);

        assertThatThrownBy(() -> start(claim, runs)).isInstanceOf(ChatTurnService.SupersededResume.class);
        assertThat(continuations.find(id).successorRunId()).isNull();
        assertThat(turns.current(SESSION).activeRunId()).isEqualTo("new-user-run");
        assertThat(turns.attempts(turns.current(SESSION).id())).hasSize(1);
        assertThat(subscriptions).hasValue(0);
    }

    @Test void staleClaimCannotOverwriteANewerClaimOrAdmitAfterCancellation() {
        String id = waitFor("MAIN", "QUESTION", WAIT_REF);
        ready(WAIT_REF, "QUESTION");
        var stale = continuations.claimReady(id);
        assertThat(continuations.revertToReady(stale)).isTrue();
        var current = continuations.claimReady(id);

        assertThat(continuations.revertToReady(stale)).isFalse();
        assertThat(start(stale, runs)).isNull();
        continuations.cancelClaim(current);
        assertThat(start(current, runs)).isNull();
        assertThat(continuations.find(id).state()).isEqualTo("CANCELLED");
        assertThat(continuations.find(id).successorRunId()).isNull();
        assertThat(subscriptions).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ANSWERED", "SKIPPED", "REJECTED"})
    void claimedAskRequiresTheSameQuestionAndDecisionAtAdmission(String state) throws Exception {
        String id = waitFor("MAIN", "QUESTION", WAIT_REF);
        decision.executeWithoutResult(tx -> QuestionWaitFixture.decide(jdbc, continuations, WAIT_REF, state));
        var claim = continuations.claimReady(id);
        var other = "REJECTED".equals(state) ? "SKIPPED" : "REJECTED";
        for (String change : List.of(
                "UPDATE ai_chat_question SET state='" + other + "'",
                "UPDATE ai_chat_question SET requested_by=2",
                "UPDATE ai_chat_question SET resolved_by=2",
                "UPDATE ai_chat_question SET resolved_at=NULL",
                "UPDATE ai_chat_question SET run_id='other'",
                "UPDATE ai_chat_question SET answer_json='{\"values\":[\"b\"],\"text\":\"detail\"}'",
                "UPDATE ai_chat_question SET answer_json='{\"values\":[\"a\"],\"text\":\"changed\"}'",
                "UPDATE ai_chat_input SET decision='" + other + "'",
                "UPDATE ai_chat_input SET source_ref='other'",
                "UPDATE ai_chat_input SET execution_user_id=2",
                "UPDATE ai_chat_input SET requested_by=2",
                "DELETE FROM ai_chat_input",
                "DELETE FROM ai_chat_question",
                "UPDATE ai_chat_continuation SET answer_json='{}'")) {
            decision.executeWithoutResult(tx -> {
                assertThat(jdbc.update(change)).isOne();
                assertThat(continuations.bindSuccessor(claim, "invalid")).as(change).isFalse();
                tx.setRollbackOnly();
            });
        }
        jdbc.update("UPDATE ai_chat_question SET resolved_by=2");
        assertThat(start(claim, runs)).isNull();
        assertThat(continuations.find(id)).isEqualTo(claim);
        assertThat(subscriptions).hasValue(0);
        assertThat(turns.attempts(turns.current(SESSION).id())).hasSize(1);

        jdbc.update("UPDATE ai_chat_question SET resolved_by=1");
        assertThat(start(claim, runs)).isEqualTo(subscribed.get(5, TimeUnit.SECONDS));
        assertThat(subscriptions).hasValue(1);
        finalized.complete(null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ANSWERED", "SKIPPED", "REJECTED"})
    void claimedEnvelopeCannotInventAnAnswerOrChangeTheQuestion(String state) {
        String id = waitFor("MAIN", "QUESTION", WAIT_REF);
        QuestionWaitFixture.decide(jdbc, continuations, WAIT_REF, state);
        String valid = continuations.find(id).answerJson();
        String prefix = "{\"status\":\"" + state + "\",\"questionId\":\"wait-ref\"";
        for (String envelope : List.of(valid.replace("wait-ref", "WAIT-REF"), valid + " {}",
                valid.replace("{\"status\"", "{\"status\":\"other\",\"status\""),
                prefix + ",\"answer\":{\"values\":[\"b\"],\"text\":\"detail\"}}",
                prefix + ",\"answer\":null}", prefix + ",\"extra\":true}")) {
            jdbc.update("UPDATE ai_chat_continuation SET answer_json=? WHERE id=?", envelope, id);
            var claim = continuations.claimReady(id);
            assertThat(start(claim, runs)).as(envelope).isNull();
            assertThat(continuations.revertToReady(claim)).isTrue();
        }
        assertThat(subscriptions).hasValue(0);
        assertThat(continuations.find(id).successorRunId()).isNull();
    }

    @Test void preLedgerQuestionStillRequiresTheExactResolvingActorAndAnswer() {
        String id = waitFor("MAIN", "QUESTION", WAIT_REF);
        ready(WAIT_REF, "QUESTION");
        jdbc.update("DELETE FROM ai_chat_input");
        jdbc.update("UPDATE ai_chat_question SET requested_by=NULL,resolved_by=2");
        var claim = continuations.claimReady(id);
        assertThat(start(claim, runs)).isNull();
        jdbc.update("UPDATE ai_chat_question SET resolved_by=1,answer_json='{\"values\":[\"a\"], \"text\":\"detail\"}'");
        decision.executeWithoutResult(tx -> assertThat(continuations.bindSuccessor(claim, "legacy")).isTrue());
    }

    @Test void successorCanSuspendAgainImmediately() throws Exception {
        String id = waitFor("MAIN", "QUESTION", WAIT_REF);
        ready(WAIT_REF, "QUESTION");
        when(chat.resumeChatRun(any(AiChatContinuationService.Row.class))).thenAnswer(call ->
                start(call.getArgument(0), runs, successor -> approval(successor, "next-approval", "call-2")));

        String successor = resumer.tryResume(id);
        assertThat(subscribed.get(5, TimeUnit.SECONDS)).isEqualTo(successor);
        assertHandoff(id, successor);
        var next = continuations.findActiveBySession(SESSION);
        assertThat(next.state()).isEqualTo("WAITING");
        assertThat(next.suspendedRunId()).isEqualTo(successor);
        assertThat(next.waitRef()).isEqualTo("next-approval");
        finalized.complete(null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RISK_CONFIRMATION", "QUESTION"})
    void theSourceObservesTheCommittedSuccessorForEveryDecisionPath(String kind) throws Exception {
        String id = waitFor("MAIN", kind, WAIT_REF);
        decision.executeWithoutResult(tx -> {
            ready(WAIT_REF, kind);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    assertThat(resumer.tryResume(id)).isNotBlank();
                }
            });
        });
        assertHandoff(id, subscribed.get(5, TimeUnit.SECONDS));
        assertThat(subscriptions).hasValue(1);
        finalized.complete(null);
    }

    private String start(AiChatContinuationService.Row claim, AiChatRuns runService) {
        return start(claim, runService, ignored -> {});
    }

    private String start(AiChatContinuationService.Row claim, AiChatRuns runService, Consumer<String> onSubscribed) {
        Flux<AgentEvent> source = Flux.defer(() -> {
            subscriptions.incrementAndGet();
            var persisted = continuations.find(claim.id());
            String successor = persisted.successorRunId();
            assertThat(persisted.state()).isEqualTo("RESUMED");
            assertThat(store.find(successor)).isPresent();
            assertThat(turns.current(SESSION).activeRunId()).isEqualTo(successor);
            onSubscribed.accept(successor);
            subscribed.complete(successor);
            return Flux.empty();
        });
        var admitted = runService.startContinuation(claim, source, finalized, () -> null, ignored -> {},
                null, id -> {
                    if (!continuations.bindSuccessor(claim, id)) return false;
                    turns.registerResume(claim, id, null, null);
                    return true;
                });
        return admitted == null ? null : admitted.runId();
    }

    private void assertHandoff(String id, String successor) {
        var continuation = continuations.find(id);
        assertThat(successor).isNotBlank().isNotEqualTo(ORIGIN);
        assertThat(continuation.successorRunId()).isEqualTo(successor);
        assertThat(continuation.state()).isEqualTo("RESUMED");
        assertThat(continuation.payloadJson()).isNull();
        assertThat(turns.attempts(turns.current(SESSION).id()))
                .extracting(ChatTurnService.Attempt::runId).containsExactly(ORIGIN, successor);
        continuations.repairOrphanedWaitingRuns();
        assertThat(store.find(ORIGIN).orElseThrow().snapshot().status()).isEqualTo("WAITING_INPUT");
    }

    private String waitFor(String loopKind, String waitKind, String waitRef) {
        String id = "RISK_CONFIRMATION".equals(waitKind) ? approval(ORIGIN, waitRef, "call-1")
                : continuations.createWaiting(SESSION, 1L, ORIGIN, loopKind, waitKind, waitRef, "call-1",
                        "askUser", QuestionWaitFixture.ask("call-1"), "fp", expiresAt());
        turns.onRunEnded(new ChatRunEndedEvent(SESSION, ORIGIN, "WAITING_INPUT", false, true));
        return id;
    }

    private String approval(String run, String task, String call) {
        ApprovalWaitFixture.pending(jdbc, task, 1L);
        var invocation = ApprovalWaitFixture.bind(jdbc, task, 1L, SESSION, run);
        return continuations.createWaiting(SESSION, 1L, run, "MAIN", "RISK_CONFIRMATION", task,
                call, "executeScript", ApprovalWaitFixture.payload(call, invocation), "fp", null);
    }

    private void ready(String waitRef, String kind) {
        decision.executeWithoutResult(tx -> {
            if ("QUESTION".equals(kind)) QuestionWaitFixture.decide(jdbc, continuations, waitRef, "ANSWERED");
            else assertThat(continuations.markReady(waitRef, kind, "{\"status\":\"ANSWERED\"}")).isNotNull();
        });
    }

    private static LocalDateTime expiresAt() {
        return StorageTime.now().plusMinutes(5);
    }
}
