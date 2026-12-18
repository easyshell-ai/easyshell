package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.service.AiChatQueueRepository.Claim;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiChatQueueClaimTest {
    private final AiChatService chat = mock(AiChatService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger executed = new AtomicInteger();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AiChatQueueRepository queue;
    private AiChatSubmissionRepository ledger;
    private long id;

    @BeforeEach void setUp() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        queue = spy(new AiChatQueueRepository(jdbc));
        ledger = spy(new AiChatSubmissionRepository(jdbc, manager));
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',9,'chat',0)");
        id = queue.insert("chat", 9, "ip", """
                {"message":"draft","cancelQuestion":{"id":"stored","version":1}}
                """, Instant.now().minusSeconds(5));
    }

    @AfterEach void close() { jdbc.execute("SHUTDOWN"); }

    private AiChatQueueService dispatcher() {
        var actual = new SessionDeliveryGate(null, queue);
        var gate = spy(actual);
        doAnswer(call -> tx.execute(status -> actual.claimNextQueue("chat", call.getArgument(1))))
                .when(gate).claimNextQueue(eq("chat"), any());
        var submissions = new AiChatSubmissionService(ledger, chat, users, json);
        return new AiChatQueueService(queue, users, json, submissions, gate, null,
                mock(AiChatContinuationService.class), tx.getTransactionManager());
    }

    private void expire() {
        assertThat(jdbc.update("UPDATE ai_chat_queued_message SET updated_at=TIMESTAMPADD(SECOND,-601,CURRENT_TIMESTAMP(6)) "
                + "WHERE id=? AND state='SENDING'", id)).isOne();
    }

    private Claim claim() {
        return tx.execute(status -> {
            queue.requireSession("chat");
            return queue.claimQueue(queue.find(id, 9).orElseThrow());
        });
    }

    private void recover(Claim candidate) {
        tx.executeWithoutResult(status -> {
            queue.requireSession("chat");
            queue.reconcile(candidate, true);
        });
    }

    private AiChatRuns.Snapshot bind(BiConsumer<String, String> bind) {
        tx.executeWithoutResult(status -> {
            queue.requireSession("chat");
            jdbc.update("""
                    INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                        content,content_truncated,events_json,finished) VALUES('run','chat','RUNNING',1,0,'',FALSE,'[]',FALSE)
                    """);
            bind.accept("run", "chat");
        });
        executed.incrementAndGet();
        return new AiChatRuns.Snapshot("run", "chat", "RUNNING", 1, 0, "", false, List.of(), "PERSISTENT");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aChangedSessionOwnerFencesReservationAndAdmission(boolean afterReservation) {
        Runnable changeOwner = () -> assertThat(jdbc.update("UPDATE ai_chat_session SET user_id=10 WHERE id='chat'")).isOne();
        if (afterReservation) {
            when(chat.startQueuedRun(any(), eq(9L), eq("ip"), any(), eq(id))).thenAnswer(call -> {
                assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_submission", String.class)).isEqualTo("UNKNOWN");
                changeOwner.run();
                return bind(call.getArgument(3));
            });
        } else {
            doAnswer(call -> {
                changeOwner.run();
                return call.callRealMethod();
            }).when(ledger).claim(eq(9L), anyString(), anyString(), any());
        }
        var service = dispatcher();
        service.dispatchSession("chat");
        service.dispatchDue();
        assertThat(executed).hasValue(0);
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_run_snapshot")).isEmpty();
        assertThat(jdbc.queryForList("SELECT state FROM ai_chat_submission")).isEmpty();
        assertThat(queue.find(id, 9).orElseThrow().state()).isEqualTo("FAILED");
        if (afterReservation) verify(chat).startQueuedRun(any(), eq(9L), eq("ip"), any(), eq(id));
        else verifyNoInteractions(chat);
    }

    @Test void investigationTakingOverAfterReservationAllowsOnlyExactCleanup() {
        when(chat.startQueuedRun(any(), eq(9L), eq("ip"), any(), eq(id))).thenAnswer(call -> {
            assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_submission", String.class)).isEqualTo("UNKNOWN");
            doReturn(true).when(queue).investigation("chat");
            throw new ChatAdmissionRejection(409, "INVESTIGATION_SESSION_PROTECTED");
        });
        var service = dispatcher();
        service.dispatchSession("chat");
        service.dispatchDue();
        assertThat(jdbc.queryForList("SELECT state FROM ai_chat_submission")).isEmpty();
        assertThat(queue.find(id, 9).orElseThrow().state()).isEqualTo("FAILED");
        assertThatThrownBy(() -> service.retry(id, 9L)).isInstanceOf(BusinessException.class);
        verify(chat).startQueuedRun(any(), eq(9L), eq("ip"), any(), eq(id));
        verifyNoMoreInteractions(chat);
    }

    @Test void lateClientAndOldDispatcherCannotMutateANewerClaim() {
        var service = dispatcher();
        var first = claim();
        assertThatThrownBy(() -> service.take(id, 9L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.complete(id, 9L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.release(id, 9L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.remove(id, 9L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.edit(id, 9L, "changed")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.retry(id, 9L)).isInstanceOf(BusinessException.class);
        expire();
        var stale = queue.staleSending().get(0);
        recover(stale);
        var next = claim();
        assertThat(next.token()).isNotEqualTo(first.token());
        expire();
        recover(stale);
        assertThat(queue.complete(first)).isZero();
        assertThat(queue.release(first, Instant.now(), "late")).isZero();
        assertThat(queue.fail(first, "late")).isZero();
        assertThat(queue.fail(id, "pending only")).isZero();
        assertThat(queue.complete(next)).isOne();
    }

    @Test void legacyClientCanOnlyAcknowledgeItsOriginalTake() {
        var service = dispatcher();
        assertThat(service.take(id, 9L).getCancelQuestion()).isNull();
        assertThat(queue.completeTaken(id, 10)).isZero();
        assertThat(queue.delete(id, 9)).isZero();
        service.release(id, 9L);
        assertThatThrownBy(() -> service.take(id, 9L)).isInstanceOf(BusinessException.class);
        var next = claim();
        assertThat(queue.completeTaken(id, 9)).isZero();
        assertThat(queue.releaseTaken(id, 9)).isZero();
        assertThat(queue.complete(next)).isOne();
    }

    @Test void missingServerReceiptCannotDisproveAClientSend() {
        var service = dispatcher();
        service.take(id, 9L);
        expire();
        service.dispatchDue();
        assertThat(queue.find(id, 9).orElseThrow().state()).isEqualTo("FAILED");
        assertThat(queue.completeTaken(id, 9)).isZero();
        assertThat(queue.releaseTaken(id, 9)).isZero();
        assertThat(queue.retry(id, 9)).isZero();
        verifyNoInteractions(chat);
    }

    @Test void stalledWorkerCannotReserveTheStableKeyAfterRecoveryAndEdit() throws Exception {
        var paused = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var reclaimed = new CountDownLatch(1);
        var submit = new CountDownLatch(1);
        doAnswer(call -> {
            paused.countDown();
            assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).doAnswer(call -> {
            reclaimed.countDown();
            assertThat(submit.await(10, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(ledger).claim(eq(9L), anyString(), anyString(), any());
        var pool = Executors.newFixedThreadPool(2);
        try {
            var old = dispatcher();
            var delayed = pool.submit(() -> old.dispatchSession("chat"));
            assertThat(paused.await(10, TimeUnit.SECONDS)).isTrue();
            expire();
            recover(queue.staleSending().get(0));
            var fresh = dispatcher();
            fresh.edit(id, 9L, "replacement");
            fresh.dispatchNow(id, 9L);
            var replacement = pool.submit(() -> fresh.dispatchSession("chat"));
            assertThat(reclaimed.await(10, TimeUnit.SECONDS)).isTrue();
            resume.countDown();
            delayed.get(10, TimeUnit.SECONDS);
            assertThat(queue.find(id, 9).orElseThrow().state()).isEqualTo("SENDING");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isZero();
            verifyNoInteractions(chat);
            when(chat.startQueuedRun(any(), eq(9L), eq("ip"), any(), eq(id))).thenAnswer(call -> {
                var request = call.<AiChatRequest>getArgument(0);
                assertThat(request.getMessage()).isEqualTo("replacement");
                assertThat(request.getCancelQuestion()).isNull();
                return bind(call.getArgument(3));
            });
            submit.countDown();
            replacement.get(10, TimeUnit.SECONDS);
            assertThat(executed).hasValue(1);
            assertThat(queue.find(id, 9)).isEmpty();
        } finally {
            resume.countDown();
            submit.countDown();
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void staleUnknownQuarantinesAndFencesBothBindingAndLateRejection(boolean reject) {
        var recovery = dispatcher();
        when(chat.startQueuedRun(any(), eq(9L), eq("ip"), any(), eq(id))).thenAnswer(call -> {
            assertThat(call.<AiChatRequest>getArgument(0).getCancelQuestion()).isNull();
            expire();
            recovery.dispatchDue();
            assertThat(queue.find(id, 9).orElseThrow().state()).isEqualTo("FAILED");
            if (reject) throw new ChatAdmissionRejection(409, "late");
            return bind(call.getArgument(3));
        });
        dispatcher().dispatchSession("chat");
        assertThat(executed).hasValue(0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_snapshot", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_submission", String.class)).isEqualTo("UNKNOWN");
        assertThatThrownBy(() -> recovery.retry(id, 9L)).isInstanceOf(BusinessException.class);
        assertThat(queue.find(id, 9).orElseThrow().state()).isEqualTo("FAILED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"exact", "payload", "session", "digest", "token", "public"})
    void lostDeleteAfterConsentedSendOnlyConsumesTheExactAcceptedClaim(String fault) {
        var cancel = new AiChatRequest.CancelQuestion("live", 7);
        doReturn(true).when(queue).hasActiveContinuation("chat");
        doThrow(new DataAccessResourceFailureException("lost delete")).doCallRealMethod().when(queue).complete(any());
        when(chat.startQueuedRun(any(), eq(9L), eq("ip"), any(), eq(id))).thenAnswer(call -> {
            assertThat(call.<AiChatRequest>getArgument(0).getCancelQuestion()).isEqualTo(cancel);
            return bind(call.getArgument(3));
        });
        assertThat(dispatcher().sendNow(id, 9L, cancel).runId()).isEqualTo("run");
        assertThat(queue.find(id, 9).orElseThrow().requestJson()).doesNotContain("live");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_submission", String.class)).isEqualTo("ASSOCIATED");
        switch (fault) {
            case "payload" -> jdbc.update("UPDATE ai_chat_queued_message SET request_json='{}'");
            case "session" -> jdbc.update("UPDATE ai_chat_submission SET session_id='different'");
            case "digest" -> jdbc.update("UPDATE ai_chat_submission SET request_digest=?", "e".repeat(64));
            case "token" -> jdbc.update("UPDATE ai_chat_queued_message SET claim_token='different'");
            case "public" -> jdbc.update("UPDATE ai_chat_submission SET queue_binding=NULL");
        }
        expire();
        dispatcher().dispatchDue();
        if ("exact".equals(fault)) {
            assertThat(queue.find(id, 9)).isEmpty();
        } else {
            assertThat(queue.find(id, 9).orElseThrow().state()).isEqualTo("FAILED");
            assertThat(queue.retry(id, 9)).isZero();
        }
        verify(chat).startQueuedRun(any(), eq(9L), eq("ip"), any(), eq(id));
        assertThat(executed).hasValue(1);
    }
}
