package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.dto.AiChatRequest.CancelQuestion;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static com.easyshell.server.ai.service.ChatWaitFixture.CONSENT;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiChatMessageAdmissionTest {
    private final ObjectMapper json = new ObjectMapper();
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private ChatWaitFixture f;

    @AfterEach void close() {
        if (f != null) f.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE ai_chat_question SET request_type='MCP_APPROVAL'",
            "UPDATE ai_chat_question SET request_version=8",
            "UPDATE ai_chat_question SET requested_by=99",
            "UPDATE ai_chat_question SET resolved_by=9",
            "UPDATE ai_chat_question SET run_id='another'",
            "UPDATE ai_chat_question SET expires_at='2000-01-01 00:00:00'",
            "UPDATE ai_chat_continuation SET state='READY',answer_json='{}'",
            "UPDATE ai_chat_continuation SET state='RESUMING'",
            "UPDATE ai_chat_continuation SET wait_kind='RISK_CONFIRMATION'",
            "UPDATE ai_chat_continuation SET wait_kind='REPEATED_CALL'",
            "UPDATE ai_chat_continuation SET pending_tool_name='approve'",
            "UPDATE ai_chat_continuation SET payload_json=NULL",
            "UPDATE ai_chat_continuation SET payload_version=999",
            "UPDATE ai_chat_continuation SET expires_at=DATEADD('HOUR',1,expires_at)",
            "UPDATE ai_chat_continuation SET parent_link_required=TRUE",
            "UPDATE ai_chat_continuation SET loop_kind='SUBAGENT'",
            "UPDATE ai_chat_continuation SET loop_kind='PLAN_CONFIRM', wait_kind='PLAN_CONFIRMATION'",
            "UPDATE ai_chat_continuation SET successor_run_id='other'",
            "UPDATE ai_chat_continuation SET user_id=99",
            "UPDATE ai_chat_turn SET question_id='other'",
            "UPDATE ai_chat_turn SET user_id=99",
            "UPDATE ai_chat_run_attempt SET status='RUNNING'",
            "UPDATE ai_chat_run_attempt SET last_error='SUPERSEDED_BY_RESUME'",
            "UPDATE ai_chat_session SET user_id=99",
            "INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id,created_at) "
                    + "VALUES('earlier','chat',9,'RUNNING','other','2000-01-01')",
            "INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id) "
                    + "VALUES('foreign','other',9,'RUNNING','origin')",
            "INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,run_id,status) "
                    + "VALUES('other',1,1,9,'origin','WAITING')",
            "INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,ai_run_id,submission_key_digest,"
                    + "request_digest,status,request_snapshot_json) VALUES('MANUAL',9,'other','origin','a','b','WAITING','{}')",
            "UPDATE ai_chat_session SET review_incident_ref='incident'"
    })
    void rechecksAllWaitFactsAfterPreflightAndBeforeBinding(String change) {
        f = new ChatWaitFixture("chat", 9L);
        f.continuations.checkMessage("chat", 9L, CONSENT);
        assertThat(f.jdbc.update(change)).isOne();
        var wait = f.continuations.find("c1");
        var turn = f.turns.current("chat");
        assertThatThrownBy(() -> f.admit(CONSENT, "next",
                () -> fail("Must not associate this run"))).isInstanceOf(ChatAdmissionRejection.class);
        assertThat(f.questionState()).isEqualTo("PENDING");
        assertThat(f.continuations.find("c1")).isEqualTo(wait);
        assertThat(f.turns.current("chat")).isEqualTo(turn);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ops_config_plan", "ops_incident_1", "scan_1"})
    void protectedSessionCannotReplaceEvenAnExactAsk(String session) {
        f = new ChatWaitFixture(session, 9L);
        switch (session) {
            case "ops_config_plan" -> f.jdbc.update("""
                    INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status)
                    VALUES(?,1,1,9,'WAITING')
                    """, session);
            case "ops_incident_1" -> f.jdbc.update("""
                    INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                        session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                    VALUES(1,1,1,1,9,'{}','OPEN',?,'{}','{}','[]',NOW(),NOW())
                    """, session);
            case "scan_1" -> f.jdbc.update("""
                    INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,submission_key_digest,
                        request_digest,status,request_snapshot_json) VALUES('MANUAL',9,?,'a','b','WAITING','{}')
                    """, session);
            default -> throw new AssertionError(session);
        }
        assertThatThrownBy(() -> f.admit(CONSENT, "next", null))
                .isInstanceOf(ChatAdmissionRejection.class);
        assertThat(f.questionState()).isEqualTo("PENDING");
        assertThat(f.continuations.find("c1").state()).isEqualTo("WAITING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ops_config_plan", "ops_incident_1", "scan_1", "chat"})
    void legacyAskWithoutSnapshotOrBusinessLinkUsesExactFactsRegardlessOfId(String session) {
        f = new ChatWaitFixture(session, 9L);
        f.continuations.checkMessage(session, 9L, CONSENT);
        f.admit(CONSENT, "next", null);
        assertThat(f.questionState()).isEqualTo("CANCELLED");
        assertThat(f.runStore().find("origin")).isEmpty();
        assertThat(f.turns.current(session).activeRunId()).isEqualTo("next");
    }

    @ParameterizedTest
    @CsvSource({"INTERRUPTED,true,chat", "STOPPING,false,chat", "RUNNING,false,chat",
            "WAITING_INPUT,false,chat", "WAITING_INPUT,true,foreign", "COMPLETED,true,chat", "FAILED,true,chat"})
    void aChangedSnapshotInvalidatesThePreflight(String status, boolean finished, String session) {
        f = new ChatWaitFixture("chat", 9L);
        suspendedSnapshot();
        f.continuations.checkMessage("chat", 9L, CONSENT);
        assertThat(f.jdbc.update("UPDATE ai_chat_run_snapshot SET session_id=?,status=?,finished=? WHERE run_id='origin'",
                session, status, finished)).isOne();
        assertReplacementRefused();
        assertThat(f.runStore().find("origin").orElseThrow().snapshot().status()).isEqualTo(status);
    }

    @ParameterizedTest
    @CsvSource({"RUNNING,", "SUSPENDED,", "SUSPENDED,SUPERSEDED_BY_RESUME"})
    void onlyAnExplicitlySupersededSuspensionMayPrecedeTheCurrentAttempt(String status, String reason) {
        f = new ChatWaitFixture("chat", 9L);
        suspendedSnapshot();
        f.continuations.checkMessage("chat", 9L, CONSENT);
        f.jdbc.update("UPDATE ai_chat_run_attempt SET attempt_no=2 WHERE run_id='origin'");
        f.jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,last_error)
                SELECT 'earlier',turn_id,session_id,1,?,? FROM ai_chat_run_attempt WHERE run_id='origin'
                """, status, reason);
        if (reason == null) {
            assertReplacementRefused();
        } else {
            f.admit(CONSENT, "next", null);
            assertThat(f.questionState()).isEqualTo("CANCELLED");
            assertThat(f.turns.current("chat").activeRunId()).isEqualTo("next");
        }
        assertThat(f.jdbc.queryForObject("SELECT status FROM ai_chat_run_attempt WHERE run_id='earlier'", String.class))
                .isEqualTo(status);
    }

    private void suspendedSnapshot() {
        f.jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished)
                VALUES('origin','chat','WAITING_INPUT',1,0,'',FALSE,'[]',TRUE)
                """);
    }

    private void assertReplacementRefused() {
        assertThatThrownBy(() -> f.admit(CONSENT, "next", () -> fail("Unexpected binding")))
                .isInstanceOf(ChatAdmissionRejection.class);
        assertThat(f.questionState()).isEqualTo("PENDING");
        assertThat(f.continuations.find("c1").state()).isEqualTo("WAITING");
        assertThat(f.turns.current("chat").activeRunId()).isEqualTo("origin");
        assertThat(f.jdbc.queryForObject("SELECT status FROM ai_chat_run_attempt WHERE run_id='origin'", String.class))
                .isEqualTo("SUSPENDED");
    }

    @Test void aFailedTurnInsertRollsBackAssociationCancellationAndNotification() {
        f = new ChatWaitFixture("chat", 9L);
        suspendedSnapshot();
        var notifications = mock(ChatNotificationService.class);
        ReflectionTestUtils.setField(f.continuations, "notifications", notifications);
        var store = new AiChatSubmissionRepository(f.jdbc, f.manager);
        String key = "a".repeat(64);
        String intent = "b".repeat(64);
        assertThat(store.claim(9L, key, intent)).isTrue();
        var first = f.turns.current("chat");
        // Reusing the origin's attempt id fails after the cancellation writes.
        assertThatThrownBy(() -> f.admit(CONSENT, "origin",
                () -> store.associate(9L, key, intent, "origin", "chat"))).isInstanceOf(DuplicateKeyException.class);
        assertThat(store.find(9L, key).orElseThrow().state()).isEqualTo("UNKNOWN");
        assertThat(f.questionState()).isEqualTo("PENDING");
        assertThat(f.runStore().find("origin").orElseThrow().snapshot().status()).isEqualTo("WAITING_INPUT");
        assertThat(f.continuations.find("c1").payloadJson()).isEqualTo("private");
        assertThat(f.jdbc.queryForList("SELECT * FROM ai_chat_input")).isEmpty();
        assertThat(f.turns.current("chat")).isEqualTo(first);
        verifyNoInteractions(notifications);

        var publish = f.transaction.execute(tx -> f.continuations.admitMessage("chat", 9L, CONSENT, "next", null, null,
                () -> store.associate(9L, key, intent, "next", "chat")));
        assertThat(store.find(9L, key).orElseThrow().runId()).isEqualTo("next");
        assertThat(f.questionState()).isEqualTo("CANCELLED");
        assertThat(f.runStore().find("origin").orElseThrow().snapshot().status()).isEqualTo("CANCELLED");
        assertThat(f.jdbc.queryForList("""
                SELECT source_ref FROM ai_chat_input WHERE session_id='chat' AND run_id='origin'
                    AND continuation_id='c1' AND requested_by=9 AND execution_user_id=9
                    AND input_kind='ASK' AND delivery='DECISION' AND decision='CANCELLED'
                """, String.class)).containsExactly("q1");
        verifyNoInteractions(notifications);
        publish.run();
        verify(notifications).resolveRequest("q1");
        f.runStore().interruptActive();
        var restarted = new AiChatContinuationService(f.jdbc, json, f.manager);
        restarted.interruptResuming();
        restarted.repairOrphanedWaitingRuns();
        assertThat(f.runStore().find("origin").orElseThrow().snapshot().status()).isEqualTo("CANCELLED");
        assertThat(f.turns.current("chat").activeRunId()).isEqualTo("next");
    }

    @Test void aMissingSuccessorCannotConsumeConsentOrBind() {
        f = new ChatWaitFixture("chat", 9L);
        assertThatThrownBy(() -> f.admit(CONSENT, null, () -> fail("Unexpected binding")))
                .isInstanceOf(ChatAdmissionRejection.class);
        assertThat(f.questionState()).isEqualTo("PENDING");
        assertThat(f.continuations.find("c1").state()).isEqualTo("WAITING");
        assertThat(f.turns.current("chat").activeRunId()).isEqualTo("origin");
    }

    @ParameterizedTest
    @ValueSource(strings = {"startup", "repair", "failed", "mismatch"})
    void historicalReplacementRequiresTheExactDecisionAndAStillWaitingSnapshot(String scenario) {
        f = new ChatWaitFixture("chat", 9L);
        // Reproduce a previous admission that committed the decision without settling its snapshot.
        f.admit(CONSENT, "next", null);
        suspendedSnapshot();
        if ("failed".equals(scenario)) f.jdbc.update("UPDATE ai_chat_run_snapshot SET status='FAILED'");
        if ("mismatch".equals(scenario)) f.jdbc.update("UPDATE ai_chat_question SET resolved_by=10");
        if ("repair".equals(scenario)) f.continuations.repairOrphanedWaitingRuns();
        else f.runStore().interruptActive();
        String expected = switch (scenario) {
            case "failed" -> "FAILED";
            case "mismatch" -> "WAITING_INPUT";
            default -> "CANCELLED";
        };
        assertThat(f.runStore().find("origin").orElseThrow().snapshot().status()).isEqualTo(expected);
        assertThat(f.turns.current("chat").activeRunId()).isEqualTo("next");
    }

    @Test void simultaneousAnswerAndReplacementHaveOnlyOneWinner() throws Exception {
        f = new ChatWaitFixture("chat", 9L);
        suspendedSnapshot();
        var filter = mock(SensitiveDataFilter.class);
        when(filter.filter("yes")).thenReturn("yes");
        when(users.requireActive(9L)).thenReturn(new User());
        var questions = new AiChatQuestionService(f.jdbc, json, users, mock(AiSessionAccess.class),
                mock(AuditLogService.class), filter, f.manager);
        ReflectionTestUtils.setField(questions, "continuations", f.continuations);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var answer = pool.submit(() -> {
                barrier.await();
                try {
                    questions.answer("q1", new AiChatQuestionService.AnswerRequest("ANSWER", null, "yes", 7), 9L, "ip");
                    return true;
                } catch (BusinessException rejected) {
                    assertThat(rejected.getCode()).isEqualTo(409);
                    return false;
                }
            });
            var replace = pool.submit(() -> {
                barrier.await();
                try {
                    f.admit(CONSENT, "next", null);
                    return true;
                } catch (ChatAdmissionRejection rejected) {
                    return false;
                }
            });
            boolean answered = answer.get(10, TimeUnit.SECONDS);
            assertThat(replace.get(10, TimeUnit.SECONDS)).isNotEqualTo(answered);
            assertThat(f.questionState()).isEqualTo(answered ? "ANSWERED" : "CANCELLED");
            assertThat(f.continuations.find("c1").state()).isEqualTo(answered ? "READY" : "CANCELLED");
            assertThat(f.runStore().find("origin").orElseThrow().snapshot().status())
                    .isEqualTo(answered ? "WAITING_INPUT" : "CANCELLED");
            assertThat(f.turns.current("chat").activeRunId()).isEqualTo(answered ? "origin" : "next");
            assertThat(f.jdbc.queryForList("SELECT decision FROM ai_chat_input", String.class))
                    .containsExactly(answered ? "ANSWERED" : "CANCELLED");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void sendNowCommitsClaimBeforeDispatchAndNeverReusesStoredConsent() {
        f = new ChatWaitFixture("chat", 9L);
        var queue = new AiChatQueueRepository(f.jdbc);
        var chat = mock(AiChatService.class);
        var store = new AiChatSubmissionRepository(f.jdbc, f.manager);
        var submissions = new AiChatSubmissionService(store, chat, users, json);
        var gate = spy(new SessionDeliveryGate(null, queue));
        var service = new AiChatQueueService(queue, users, json, submissions, gate, null,
                f.continuations, f.manager);
        long id = queue.insert("chat", 9, "ip", """
                {"message":"new","cancelQuestion":{"id":"q1","version":7},
                 "deliveryKey":"11111111-1111-1111-1111-111111111111"}
                """, Instant.now());
        var row = queue.find(id, 9L).orElseThrow();
        assertThat(service.sendNow(id, 9L).action()).isEqualTo("REJECTED");
        assertThat(service.sendNow(id, 9L, new CancelQuestion("q1", 6)).action()).isEqualTo("REJECTED");
        assertThat(service.sendNow(id, 9L, new CancelQuestion("other", 7)).action()).isEqualTo("REJECTED");
        assertThat(queue.find(id, 9L)).contains(row);
        verifyNoInteractions(chat);

        when(chat.startQueuedRun(any(), eq(9L), eq("ip"), any(), eq(id))).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(queue.find(id, 9L).orElseThrow().state()).isEqualTo("SENDING");
            AiChatRequest request = call.getArgument(0);
            assertThat(request.getDeliveryKey()).isNull();
            BiConsumer<String, String> bind = call.getArgument(3);
            f.admit(request.getCancelQuestion(), "next", () -> bind.accept("next", "chat"));
            return new AiChatRuns.Snapshot("next", "chat", "RUNNING", 1, 0, "", false, java.util.List.of(), "MEMORY");
        });
        // Simulate an automatic claim that won the queue lock just before the wait was published.
        var claim = queue.claimQueue(row);
        assertThat(claim).isNotNull();
        doReturn(claim).when(gate).claimNextQueue(eq("chat"), any());
        service.dispatchSession("chat");
        assertThat(queue.find(id, 9L).orElseThrow().state()).isEqualTo("PENDING");
        assertThat(f.questionState()).isEqualTo("PENDING");
        assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isZero();

        var dispatched = service.sendNow(id, 9L, CONSENT);
        assertThat(dispatched.runId()).isEqualTo("next");
        assertThat(queue.find(id, 9L)).isEmpty();
        assertThat(f.questionState()).isEqualTo("CANCELLED");
        assertThat(f.jdbc.queryForObject("SELECT run_id FROM ai_chat_submission", String.class)).isEqualTo("next");
    }
}
