package com.easyshell.server.ai.service;

import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.ai.model.dto.AiChatRequest.CancelQuestion;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@DisplayName("Chat turn is the single user-visible lifecycle")
class ChatTurnServiceTest {
    private JdbcTemplate jdbc;
    private ChatTurnService service;
    private AiChatContinuationService continuations;
    private ApplicationEventPublisher events;
    private TransactionTemplate admission;

    @BeforeEach
    void setup() {
        var dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        events = mock(ApplicationEventPublisher.class);
        var transactions = new DataSourceTransactionManager(dataSource);
        admission = new TransactionTemplate(transactions);
        service = new ChatTurnService(jdbc, transactions, events);
        continuations = new AiChatContinuationService(jdbc, new ObjectMapper(), transactions);
        org.springframework.test.util.ReflectionTestUtils.setField(continuations, "chatTurns", service);
    }

    @Test
    void lateContinuationCannotBeSupersededByAReview() {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES"
                + "('chat',9,'chat',0),('separate',10,'review',0)");
        service.onRunStarted("chat", 9L, "main", "auth", "runtime", true);
        var original = service.current("chat");
        assertThatThrownBy(() -> admission.execute(tx -> service.startFollowUp("chat", 9L, "review")))
                .isInstanceOf(BusinessException.class);
        assertThat(service.current("chat")).isEqualTo(original);
        service.onRunEnded(new ChatRunEndedEvent("chat", "main", "COMPLETED", false, false));
        continuation("chat", "main", "RISK_CONFIRMATION", "pending", "READY");
        assertThatThrownBy(() -> admission.execute(tx -> service.startFollowUp("chat", 9L, "review")))
                .isInstanceOf(BusinessException.class);
        assertThat(service.current("chat").id()).isEqualTo(original.id());
        assertThat(service.attempts(original.id())).hasSize(1);
        assertThat(continuations.findActiveBySession("chat").state()).isEqualTo("READY");
        clearInvocations(events);
        var started = admission.execute(tx -> service.startFollowUp("separate", 10L, "isolated"));
        verifyNoInteractions(events);
        service.publish(started);
        verify(events).publishEvent(any(ChatTurnChangedEvent.class));
        assertThat(service.current("separate").activeRunId()).isEqualTo("isolated");
        assertThat(service.current("chat").id()).isEqualTo(original.id());
    }

    @Test
    void newUserTurnCreatesRunningTurnAndAttempt() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);

        var turn = service.current("chat");
        assertThat(turn.status()).isEqualTo("RUNNING");
        assertThat(turn.activeRunId()).isEqualTo("run-1");
        assertThat(service.attempts(turn.id())).singleElement()
                .satisfies(attempt -> {
                    assertThat(attempt.runId()).isEqualTo("run-1");
                    assertThat(attempt.attemptNo()).isEqualTo(1);
                    assertThat(attempt.status()).isEqualTo("RUNNING");
                });
        verify(events, atLeastOnce()).publishEvent(any(ChatTurnChangedEvent.class));
    }

    @Test
    void approvalWaitSuspendsAttemptAndResumeKeepsOneTurn() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "run-1", "RISK_CONFIRMATION", "task-high", "WAITING");
        snapshot("chat", "run-1", "WAITING_INPUT", false, 1);

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        var waiting = service.current("chat");
        assertThat(waiting.status()).isEqualTo("WAITING_APPROVAL");
        assertThat(waiting.approvalTaskId()).isEqualTo("task-high");

        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", false);
        var resumed = service.current("chat");
        assertThat(resumed.id()).isEqualTo(waiting.id());
        assertThat(resumed.status()).isEqualTo("RUNNING");
        assertThat(resumed.activeRunId()).isEqualTo("run-2");
        assertThat(resumed.approvalTaskId()).isNull();

        // The suspended run's terminal event must not overwrite the resumed attempt.
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        assertThat(service.current("chat").status()).isEqualTo("RUNNING");
        assertThat(service.current("chat").activeRunId()).isEqualTo("run-2");

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-2", "COMPLETED", false, false));
        var completed = service.current("chat");
        assertThat(completed.status()).isEqualTo("COMPLETED");
        assertThat(completed.finishedAt()).isNotNull();
        assertThat(service.attempts(completed.id()))
                .extracting(ChatTurnService.Attempt::status)
                .containsExactly("SUSPENDED", "COMPLETED");
    }

    @Test
    void onlyExplicitConsentCancelsTheExactWaitingTurnAndStartsANewOne() {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',9,'chat',0)");
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "run-1", "QUESTION", "q1", "WAITING");
        var expiry = StorageTime.now().plusHours(1);
        jdbc.update("""
                UPDATE ai_chat_continuation SET pending_tool_name='askUser',payload_json='sensitive',expires_at=?
                WHERE wait_ref='q1'
                """, expiry);
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,requested_by,request_type,question_text,schema_json,
                    state,request_version,expires_at) VALUES('q1','chat','run-1',9,'ASK','Proceed?','{}','PENDING',3,?)
                """, expiry);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        var first = service.current("chat");

        assertThatThrownBy(() -> service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", true))
                .isInstanceOf(ChatAdmissionRejection.class);
        assertThatThrownBy(() -> admission.execute(tx ->
                continuations.admitMessage("chat", 9L, null, "run-2", "auth", "runtime", null)))
                .isInstanceOf(ChatAdmissionRejection.class);
        assertThat(service.current("chat")).isEqualTo(first);
        var consent = new CancelQuestion("q1", 3);
        clearInvocations(events);
        var publish = admission.execute(tx ->
                continuations.admitMessage("chat", 9L, consent, "run-2", "auth", "runtime", null));
        verifyNoInteractions(events);
        publish.run();
        verify(events, times(2)).publishEvent(any(ChatTurnChangedEvent.class));

        var second = service.current("chat");
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(second.status()).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_turn WHERE id=?",
                String.class, first.id())).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_run_attempt WHERE run_id=?",
                String.class, "run-1")).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("CANCELLED");
        var cancelled = continuations.findByWaitRef("q1");
        assertThat(cancelled.state()).isEqualTo("CANCELLED");
        assertThat(cancelled.payloadJson()).isNull();
        assertThatThrownBy(() -> admission.execute(tx ->
                continuations.admitMessage("chat", 9L, consent, "run-3", "auth", "runtime", null)))
                .isInstanceOf(ChatAdmissionRejection.class);
        assertThat(service.current("chat")).isEqualTo(second);
    }

    @Test
    void waitingInputWithoutAnActiveContinuationFailsInsteadOfStayingWaiting() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        snapshot("chat", "run-1", "WAITING_INPUT", false, 1);

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));

        var turn = service.current("chat");
        assertThat(turn.status()).isEqualTo("FAILED");
        assertThat(turn.lastError()).isEqualTo("WAITING_WITHOUT_CONTINUATION");
    }

    @Test
    void scheduledReconcileClosesAWaitWhoseContinuationExpired() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "run-1", "QUESTION", "q1", "WAITING");
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        jdbc.update("UPDATE ai_chat_continuation SET state='EXPIRED' WHERE session_id='chat'");

        service.reconcile();

        var turn = service.current("chat");
        assertThat(turn.status()).isEqualTo("CANCELLED");
        assertThat(turn.lastError()).isEqualTo("WAIT_EXPIRED");
    }

    @Test
    void lateWaitEventAndReconcileFailOnlyTheOwningDelegation() {
        for (String session : java.util.List.of("event", "missed", "changed-actor", "new-attempt")) {
            String run = session + "-run";
            service.onRunStarted(session, 9L, run, null, null, true);
            continuation(session, run, "QUESTION", "child:" + session, "WAITING");
            jdbc.update("UPDATE ai_chat_continuation SET pending_tool_name='delegateTask' WHERE session_id=?", session);
            if (!"event".equals(session)) {
                service.onRunEnded(new ChatRunEndedEvent(session, run, "WAITING_INPUT", false, true));
            }
        }
        service.onRunStarted("new-attempt", 9L, "successor", null, null, false);
        jdbc.update("UPDATE ai_chat_continuation SET user_id=8 WHERE session_id='changed-actor'");
        jdbc.update("UPDATE ai_chat_continuation SET state='EXPIRED'");
        service.onRunEnded(new ChatRunEndedEvent("event", "event-run", "WAITING_INPUT", false, true));
        service.onRunEnded(new ChatRunEndedEvent("new-attempt", "new-attempt-run", "WAITING_INPUT", false, true));
        service.reconcile();

        for (String session : java.util.List.of("event", "missed")) {
            var turn = service.current(session);
            assertThat(turn.status()).isEqualTo("FAILED");
            assertThat(turn.lastError()).isEqualTo("WAIT_EXPIRED");
            assertThat(service.attempts(turn.id())).singleElement()
                    .satisfies(a -> assertThat(a.status()).isEqualTo("FAILED"));
        }
        assertThat(service.current("changed-actor").status()).isEqualTo("WAITING_QUESTION");
        assertThat(service.current("new-attempt").activeRunId()).isEqualTo("successor");
    }

    @Test
    void resumeStartedBeforeTheOldRunFinalizerLeavesTheOldAttemptSuspended() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "run-1", "RISK_CONFIRMATION", "task-high", "READY");

        // Auto-approval resumes before run-1 publishes WAITING_INPUT.
        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", false);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));

        assertThat(service.current("chat").status()).isEqualTo("RUNNING");
        assertThat(service.attempts(service.current("chat").id()))
                .extracting(ChatTurnService.Attempt::status)
                .containsExactly("SUSPENDED", "RUNNING");

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-2", "COMPLETED", false, false));
        assertThat(service.current("chat").status()).isEqualTo("COMPLETED");
    }

    @Test
    void markRunFailedOnlyAffectsTheOwningAttempt() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", false);

        service.markRunFailed("chat", "run-1", "STALE");

        assertThat(service.current("chat").status()).isEqualTo("RUNNING");
        assertThat(service.current("chat").activeRunId()).isEqualTo("run-2");
    }

    @Test
    void orphanRepairPreservesAHandedOffRunEvenAfterTheSuccessorCompletes() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "run-1", "RISK_CONFIRMATION", "task-high", "WAITING");
        snapshot("chat", "run-1", "WAITING_INPUT", true, 1);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", false);
        jdbc.update("UPDATE ai_chat_continuation SET state='RESUMED' WHERE suspended_run_id='run-1'");
        snapshot("chat", "run-2", "COMPLETED", true, 2);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-2", "COMPLETED", false, false));

        continuations.repairOrphanedWaitingRuns();
        service.reconcile();

        assertThat(snapshotStatus("run-1")).isEqualTo("WAITING_INPUT");
        assertThat(service.current("chat").status()).isEqualTo("COMPLETED");
    }

    @Test
    void oldOrphanRepairCannotCloseTheNewTurnsApproval() {
        snapshot("chat", "orphan", "WAITING_INPUT", true, 1);
        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", true);
        continuation("chat", "run-2", "RISK_CONFIRMATION", "new-approval", "WAITING");
        snapshot("chat", "run-2", "WAITING_INPUT", true, 2);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-2", "WAITING_INPUT", false, true));

        continuations.repairOrphanedWaitingRuns();
        service.reconcile();

        assertThat(snapshotStatus("orphan")).isEqualTo("FAILED");
        assertThat(snapshotStatus("run-2")).isEqualTo("WAITING_INPUT");
        assertThat(service.current("chat").approvalTaskId()).isEqualTo("new-approval");
    }

    @Test
    void orphanRepairClosesOnlyTheMatchingWait() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "run-1", "QUESTION", "q1", "WAITING");
        snapshot("chat", "run-1", "WAITING_INPUT", true, 1);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        jdbc.update("DELETE FROM ai_chat_continuation WHERE suspended_run_id='run-1'");
        continuation("another-chat", "run-1", "QUESTION", "unrelated", "RESUMED");

        continuations.repairOrphanedWaitingRuns();
        service.reconcile();

        assertThat(snapshotStatus("run-1")).isEqualTo("FAILED");
        assertThat(service.current("chat").status()).isEqualTo("FAILED");
    }

    @Test
    void repairAndReconcileLeaveReadyAndClaimedApprovalsWaitingForAdmission() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "run-1", "RISK_CONFIRMATION", "task-high", "WAITING");
        snapshot("chat", "run-1", "WAITING_INPUT", true, 1);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        String id = continuations.findByWaitRef("task-high").id();

        jdbc.update("UPDATE ai_chat_continuation SET state='READY' WHERE id=?", id);
        continuations.repairOrphanedWaitingRuns();
        service.reconcile();
        assertThat(snapshotStatus("run-1")).isEqualTo("WAITING_INPUT");
        assertThat(service.current("chat").status()).isEqualTo("WAITING_APPROVAL");

        assertThat(continuations.claimReady(id)).isNotNull();
        continuations.repairOrphanedWaitingRuns();
        service.reconcile();
        assertThat(snapshotStatus("run-1")).isEqualTo("WAITING_INPUT");
        assertThat(service.current("chat").status()).isEqualTo("WAITING_APPROVAL");
    }

    @Test
    void runningReconcileIgnoresAnUnrelatedNewerSnapshot() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        snapshot("chat", "run-1", "COMPLETED", true, 1);
        snapshot("chat", "other-run", "FAILED", true, 2);

        service.reconcile();

        assertThat(service.current("chat").status()).isEqualTo("COMPLETED");
    }

    @Test
    void restartInterruptsOnlyTheClaimedWaitAndLeavesTheNewTurnAlone() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "run-1", "QUESTION", "old-question", "RESUMING");
        service.markRunFailed("chat", "run-1", "INTERRUPTED");
        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", true);
        continuation("chat", "run-2", "QUESTION", "new-question", "WAITING");
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-2", "WAITING_INPUT", false, true));

        assertThat(continuations.interruptResuming()).isEqualTo(1);

        assertThat(continuations.findByWaitRef("old-question").state()).isEqualTo("INTERRUPTED");
        assertThat(service.current("chat").questionId()).isEqualTo("new-question");
    }

    @Test
    void expiryFromAnOldRunCannotCloseANewerQuestion() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "CANCELLED", false, false));
        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", true);
        continuation("chat", "run-2", "QUESTION", "new-question", "WAITING");
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-2", "WAITING_INPUT", false, true));

        service.markQuestionExpired("chat", "run-1", "old-question");
        service.markQuestionExpired("chat", "run-2", "different-question");

        assertThat(service.current("chat").questionId()).isEqualTo("new-question");
        service.markQuestionExpired("chat", "run-2", "new-question");
        assertThat(service.current("chat").status()).isEqualTo("CANCELLED");
    }

    @Test
    void healthyWaitsDoNotFillTheReconciliationBatchAheadOfAnOrphan() {
        for (int i = 0; i < 100; i++) {
            String session = "healthy-" + i;
            String run = "run-healthy-" + i;
            String question = "question-healthy-" + i;
            continuation(session, run, "QUESTION", question, "WAITING");
            jdbc.update("""
                    INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id,question_id,updated_at)
                    VALUES(?,?,9,'WAITING_QUESTION',?,?,DATEADD('DAY',-1,NOW(6)))
                    """, session, session, run, question);
        }
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "run-1", "QUESTION", "orphan", "WAITING");
        snapshot("chat", "run-1", "WAITING_INPUT", true, 1);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        jdbc.update("DELETE FROM ai_chat_continuation WHERE wait_ref='orphan'");

        continuations.repairOrphanedWaitingRuns();
        service.reconcile();

        assertThat(service.current("chat").status()).isEqualTo("FAILED");
        assertThat(service.current("healthy-0").status()).isEqualTo("WAITING_QUESTION");
    }

    private void continuation(String session, String runId, String kind, String ref, String state) {
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,
                  wait_ref,pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                VALUES(?,?,9,?,'MAIN',?,?,'call-1','testTool',?,'auth',DATEADD('MINUTE',10,NOW(6)))
                """, "c-" + UUID.randomUUID(), session, runId, kind, ref, state);
    }

    private void snapshot(String session, String runId, String status, boolean finished, long order) {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,finished,run_order,oldest_sequence,
                  latest_sequence,content,content_truncated,events_json)
                VALUES(?,?,?,?,?,1,1,'',FALSE,'[]')
                """, runId, session, status, finished, order);
    }

    private String snapshotStatus(String runId) {
        return jdbc.queryForObject("SELECT status FROM ai_chat_run_snapshot WHERE run_id=?", String.class, runId);
    }
}
