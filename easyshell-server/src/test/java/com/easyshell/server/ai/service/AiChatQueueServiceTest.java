package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.TaskScheduler;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiChatQueueServiceTest {
    private static final long USER = 9L;
    private static final String CHAT = "chat";
    private static final AiChatRequest.CancelQuestion CONSENT = new AiChatRequest.CancelQuestion("question", 7L);
    private final AiChatRuns runs = mock(AiChatRuns.class);
    private final AiChatSubmissionService submissions = mock(AiChatSubmissionService.class);
    private final AiChatContinuationService continuations = mock(AiChatContinuationService.class);
    private final TaskScheduler scheduler = mock(TaskScheduler.class);
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private AiChatQueueRepository queue;
    private SessionDeliveryGate gate;
    private AiChatQueueService service;

    @BeforeEach
    void setUp() {
        var ds = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(ds);
        queue = spy(new AiChatQueueRepository(jdbc));
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,provider) VALUES(?,?,'test',0,'default')",
                CHAT, USER);
        gate = new SessionDeliveryGate(runs, queue);
        service = new AiChatQueueService(queue, mock(LiteUserAccess.class), json, submissions,
                gate, scheduler, continuations, new DataSourceTransactionManager(ds));
    }

    @AfterEach
    void close() {
        jdbc.execute("SHUTDOWN");
    }

    @Test
    void childCannotQueueAndMixedCapacityRejectsWithoutEviction() throws Exception {
        jdbc.update("UPDATE ai_chat_session SET parent_session_id='parent' WHERE id=?", CHAT);
        assertThatThrownBy(() -> service.enqueue(request(), USER, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThat(queue.list(USER, CHAT)).isEmpty();
        jdbc.update("UPDATE ai_chat_session SET parent_session_id=NULL WHERE id=?", CHAT);
        SteerRunFixture.start(jdbc, CHAT, "run", USER);
        for (int i = 0; i < 10; i++) {
            service.enqueue(request(), USER, "ip");
            assertThat(queue.promoteToSteer(due(), USER)).isOne();
        }
        var original = queue.list(USER, CHAT);
        assertThat(original).hasSize(20).filteredOn(row -> row.delivery().equals("steer")).hasSize(10);
        assertThat(queue.pendingCount(CHAT, USER)).isEqualTo(20);
        assertThatThrownBy(() -> service.enqueue(request(), USER, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(429));
        assertThat(queue.list(USER, CHAT)).isEqualTo(original);
    }

    @Test
    void queryConsentCannotBeQueuedOrRecoveredFromStoredDrafts() throws Exception {
        var input = request();
        input.setConnectorId("a".repeat(32) + ":3");
        input.setConnectorQueryIds(List.of("502", "gateway"));
        assertThatThrownBy(() -> service.enqueue(input, USER, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThat(queue.list(USER, CHAT)).isEmpty();
        String payload = json.writeValueAsString(input);
        long id = queue.insert(CHAT, USER, "ip", payload, Instant.now().plusSeconds(3600));
        var taken = service.take(id, USER);
        assertThat(taken.getConnectorId()).isEqualTo(input.getConnectorId());
        assertThat(taken.getConnectorQueryIds()).isNull();
        service.complete(id, USER);
        long due = queue.insert(CHAT, USER, "ip", payload, Instant.now().minusSeconds(1));
        accept();
        service.dispatchDue();
        assertThat(assertSentOnce(due).getConnectorQueryIds()).isNull();
    }

    @Test
    void onlyOwnerCanMakeAnUnclaimedRowDueAndWakeItOnce() throws Exception {
        long id = queue.insert(CHAT, USER, "ip", json.writeValueAsString(request()), Instant.now().plusSeconds(3600));
        var original = row(id);
        assertThat(service.sendNow(id, USER + 1).action()).isEqualTo("REJECTED");
        assertThatThrownBy(() -> service.dispatchNow(id, USER + 1))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThat(row(id)).isEqualTo(original);
        verifyNoInteractions(scheduler);

        var result = service.sendNow(id, USER);
        assertThat(result.action()).isEqualTo("DISPATCHED");
        assertThat(result.runId()).isNull();
        assertThat(queue.due(Instant.now().plusSeconds(1), 1)).extracting(AiChatQueueRepository.Row::id)
                .containsExactly(id);
        verifyNoInteractions(submissions);
        var wake = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(wake.capture(), any(Instant.class));
        accept();
        wake.getValue().run();
        assertSentOnce(id);
        assertThat(service.sendNow(id, USER).action()).isEqualTo("REJECTED");
    }

    @Test
    void editChecksTheSerializedRequestAndKeepsTheLastAcceptedDraft() throws Exception {
        var input = request();
        input.setAttachmentIds(List.of("keep"));
        long id = service.enqueue(input, USER, "ip").id();
        String draft = "  saved\n";
        assertThat(service.edit(id, USER, draft).message()).isEqualTo(draft);
        var saved = row(id);
        assertThat(json.readValue(saved.requestJson(), AiChatRequest.class).getAttachmentIds()).containsExactly("keep");
        String escaped = "\"".repeat(AiChatQueueAdmission.MAX_REQUEST_BYTES / 2);
        input.setMessage(escaped);
        assertThatThrownBy(() -> service.enqueue(input, USER, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThatThrownBy(() -> service.edit(id, USER, escaped))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThat(queue.list(USER, CHAT)).containsExactly(saved);
    }

    @Test
    void expediteWhileClosingMakesABackedOffMessageDueWithoutStartingIt() throws Exception {
        SteerRunFixture.start(jdbc, CHAT, "run", USER);
        long id = due();
        var claim = queue.claimQueue(row(id));
        assertThat(queue.release(claim, Instant.now().plusSeconds(3600), "busy")).isOne();
        assertThat(service.sendNow(id, USER).action()).isEqualTo("QUEUED_AFTER_RUN");
        assertThat(queue.due(Instant.now().plusSeconds(1), 1)).containsExactly(row(id));
        assertThat(row(id).attempts()).isOne();
        service.dispatchDue();
        verifyNoInteractions(submissions);
        SteerRunFixture.finish(jdbc, "run");
        accept();
        service.dispatchDue();
        assertSentOnce(id);
    }

    @Test
    void validQueueDraftBeyondSteerCapacityKeepsItsOwnTurn() throws Exception {
        SteerRunFixture.start(jdbc, CHAT, "run", USER);
        when(runs.acceptsSteer(CHAT)).thenReturn(true);
        var input = request();
        input.setMessage("x".repeat(ChatSteerService.MAX_MESSAGE_CHARS + 1));
        long id = service.enqueue(input, USER, "ip").id();
        assertThat(service.sendNow(id, USER).action()).isEqualTo("QUEUED_AFTER_RUN");
        assertThat(row(id).delivery()).isEqualTo("queue");
        SteerRunFixture.finish(jdbc, "run");
        when(runs.acceptsSteer(CHAT)).thenReturn(false);
        accept();
        service.dispatchDue();
        assertSentOnce(id, input.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner", "archived", "child", "alias"})
    void pendingDeliveryRequiresTheSameWritableRootAfterTheSessionLock(String change) throws Exception {
        long id = due();
        var original = row(id);
        long client = due();
        service.take(client, USER);
        switch (change) {
            case "owner" -> jdbc.update("UPDATE ai_chat_session SET user_id=? WHERE id=?", USER + 1, CHAT);
            case "archived" -> jdbc.update("UPDATE ai_chat_session SET archived_at=NOW(6) WHERE id=?", CHAT);
            case "child" -> jdbc.update("UPDATE ai_chat_session SET parent_session_id='parent' WHERE id=?", CHAT);
            case "alias" -> doReturn(Optional.of(new AiChatQueueRepository.DeliverySession(
                    CHAT.toUpperCase(Locale.ROOT), USER, null, false, "default", null, null, false)))
                    .when(queue).lockSession(CHAT);
            default -> throw new AssertionError(change);
        }
        assertThat(service.sendNow(id, USER).action()).isEqualTo("REJECTED");
        assertThatThrownBy(() -> service.dispatchNow(id, USER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.edit(id, USER, "replacement")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.take(id, USER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.release(client, USER)).isInstanceOf(BusinessException.class);
        assertThat(row(id)).isEqualTo(original);
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_queued_message WHERE send_now=TRUE")).isEmpty();
        service.dispatchDue();
        assertThat(row(id).state()).isEqualTo("FAILED");
        assertThatThrownBy(() -> service.retry(id, USER)).isInstanceOf(BusinessException.class);
        service.remove(id, USER);
        service.complete(client, USER);
        assertThat(queue.list(USER, CHAT)).isEmpty();
        verifyNoInteractions(scheduler, submissions);
    }

    @Test
    void clientLeaseCannotBeStolenByEitherImmediateSendPath() throws Exception {
        var id = due();
        assertThatThrownBy(() -> service.complete(id, USER)).isInstanceOf(BusinessException.class);
        assertThat(service.take(id, USER).getMessage()).isEqualTo("queued");
        var lease = row(id);
        assertThat(lease.state()).isEqualTo("SENDING");
        assertThat(service.sendNow(id, USER).action()).isEqualTo("REJECTED");
        assertThatThrownBy(() -> service.dispatchNow(id, USER))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(row(id)).isEqualTo(lease);
        service.complete(id, USER);
        assertThat(queue.find(id, USER)).isEmpty();
        verifyNoInteractions(scheduler, submissions);
    }

    @Test
    void promotedSteerCannotBeEditedRedispatchedOrRetriedAfterWritingHistory() throws Exception {
        SteerRunFixture.start(jdbc, CHAT, "run", USER);
        when(runs.acceptsSteer(CHAT)).thenReturn(true);
        long id = due();
        assertThat(service.sendNow(id, USER).action()).isEqualTo("STEER");
        var steer = row(id);
        assertThat(steer.steerRunId()).isEqualTo("run");
        var replay = service.sendNow(id, USER);
        assertThat(replay.action()).isEqualTo("REJECTED");
        assertThat(replay.delivery()).isEqualTo("steer");
        assertThatThrownBy(() -> service.dispatchNow(id, USER))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> service.edit(id, USER, "changed"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(row(id)).isEqualTo(steer);
        assertThat(queue.claimSteer(id)).isTrue();
        assertThat(queue.failSteerSending(CHAT, "unconfirmed")).isOne();
        assertThatThrownBy(() -> service.retry(id, USER))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(row(id).state()).isEqualTo("FAILED");
        verifyNoInteractions(scheduler, submissions);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closingRunOrAttachmentDefersIntactMessageUntilRunEnds(boolean withAttachment) throws Exception {
        SteerRunFixture.start(jdbc, CHAT, "run", USER);
        when(runs.acceptsSteer(CHAT)).thenReturn(withAttachment);
        var input = request();
        if (withAttachment) input.setAttachmentIds(List.of("file-1"));
        long id = queue.insert(CHAT, USER, "ip", json.writeValueAsString(input), Instant.now().minusSeconds(1));
        var original = row(id);
        var result = service.sendNow(id, USER);
        assertThat(result.action()).isEqualTo("QUEUED_AFTER_RUN");
        assertThat(result.delivery()).isEqualTo("queue");
        assertThat(jdbc.queryForList("""
                SELECT id FROM ai_chat_queued_message WHERE offered_as='queue' AND send_now=TRUE
                """, Long.class)).containsExactly(id);
        var expedited = row(id);
        assertThat(expedited).usingRecursiveComparison().ignoringFields("updatedAt", "nextAttemptAt").isEqualTo(original);
        assertThat(expedited.updatedAt()).isAfterOrEqualTo(original.updatedAt());
        assertThat(expedited.nextAttemptAt()).isEqualTo(expedited.updatedAt());
        service.dispatchDue();
        assertThat(row(id)).isEqualTo(expedited);
        verifyNoInteractions(submissions);
        SteerRunFixture.finish(jdbc, "run");
        when(runs.acceptsSteer(CHAT)).thenReturn(false);
        accept();
        service.dispatchDue();
        assertThat(assertSentOnce(id).getAttachmentIds()).isEqualTo(input.getAttachmentIds());
    }

    @Test
    void waitingAndResumingBlockDispatchAndStaleConsentNeverBecomesANewTurn() throws Exception {
        waitForQuestion();
        long id = due();
        var original = row(id);
        assertThat(service.sendNow(id, USER).action()).isEqualTo("REJECTED");
        for (String state : List.of("WAITING", "READY", "RESUMING")) {
            jdbc.update("UPDATE ai_chat_continuation SET state=? WHERE session_id=?", state, CHAT);
            assertThat(queue.hasActiveRun(CHAT)).isTrue();
            service.dispatchDue();
            assertThat(row(id)).isEqualTo(original);
            assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_continuation WHERE session_id=?", String.class, CHAT))
                    .isEqualTo(state);
        }
        jdbc.update("UPDATE ai_chat_continuation SET state='RESUMED' WHERE session_id=?", CHAT);
        assertThat(queue.hasActiveRun(CHAT)).isFalse();
        assertThat(service.sendNow(id, USER, CONSENT).action()).isEqualTo("REJECTED");
        SteerRunFixture.start(jdbc, CHAT, "run", USER);
        when(runs.acceptsSteer(CHAT)).thenReturn(true);
        assertThat(service.sendNow(id, USER, CONSENT).action()).isEqualTo("REJECTED");
        assertThat(row(id)).isEqualTo(original);
        verifyNoInteractions(continuations, submissions, scheduler);
        SteerRunFixture.finish(jdbc, "run");
        when(runs.acceptsSteer(CHAT)).thenReturn(false);
        accept();
        service.dispatchDue();
        assertThat(assertSentOnce(id).getCancelQuestion()).isNull();
    }

    @Test
    void onlyLiveConsentCanReleaseAWaitingMessage() throws Exception {
        waitForQuestion();
        long id = due();
        doAnswer(call -> {
            assertThat(row(id).state()).isEqualTo("PENDING");
            return null;
        }).when(continuations).checkMessage(CHAT, USER, CONSENT);
        accept();
        var result = service.sendNow(id, USER, CONSENT);
        assertThat(result.action()).isEqualTo("DISPATCHED");
        assertThat(result.runId()).isEqualTo("next");
        assertThat(result.sessionId()).isEqualTo(CHAT);
        verify(continuations).checkMessage(CHAT, USER, CONSENT);
        assertThat(assertSentOnce(id).getCancelQuestion()).isEqualTo(CONSENT);
    }

    @ParameterizedTest
    @CsvSource({"409,PENDING", "500,FAILED"})
    void rejectionAfterConsentReportsCancellationRiskAndPersistsOutcome(int code, String state) throws Exception {
        waitForQuestion();
        long id = due();
        var start = Instant.now();
        when(submissions.submit(any(), eq(USER), anyString(), anyString(), any()))
                .thenThrow(new BusinessException(code, "provider-error"));
        var result = service.sendNow(id, USER, CONSENT);
        assertThat(result.action()).isEqualTo("REJECTED");
        var stored = row(id);
        assertThat(stored.state()).isEqualTo(state);
        assertThat(stored.lastError()).isEqualTo("provider-error");
        assertThat(stored.delivery()).isEqualTo("queue");
        assertThat(json.readValue(stored.requestJson(), AiChatRequest.class).getCancelQuestion()).isNull();
        if (code == 409) {
            assertThat(stored.attempts()).isOne();
            assertThat(stored.nextAttemptAt()).isAfter(start);
        }
        // Until the public response has a dedicated field, check the user-visible warning separately.
        assertThat(result.reason()).contains("提问可能已取消", code == 409 ? "已回到队列" : "已标记失败")
                .doesNotContain("稍后重试");
        verify(submissions).submit(any(), eq(USER), anyString(), eq("ip"), any());
    }

    @Test
    void unknownResultNeverGetsRedispatchedByAnotherTick() throws Exception {
        var id = due();
        when(submissions.submit(any(), eq(USER), anyString(), anyString(), any()))
                .thenReturn(new AiChatSubmissionService.Result("UNKNOWN", false, null, null, null));
        service.dispatchDue();
        service.dispatchDue();
        assertThat(row(id).state()).isEqualTo("FAILED");
        verify(submissions).submit(any(), eq(USER), anyString(), eq("ip"), any());
    }

    @Test
    void stopWaitBlocksImmediateSendWithoutMutatingTheQueue() throws Exception {
        var id = due();
        var original = row(id);
        gate.onRunEnded(new ChatRunEndedEvent(CHAT, "run", "CANCELLED", true, false));
        assertThat(service.sendNow(id, USER).action()).isEqualTo("REJECTED");
        assertThat(row(id)).isEqualTo(original);
        verifyNoInteractions(submissions, scheduler);
    }

    private void waitForQuestion() {
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,
                    wait_ref,pending_tool_call_id,pending_tool_name,state,version,payload_version,
                    context_fingerprint,created_at,expires_at)
                VALUES('c',?,?,'prior','MAIN','QUESTION','question','call','askUser','WAITING',7,1,
                    'fingerprint',CURRENT_TIMESTAMP(6),DATEADD('HOUR',1,CURRENT_TIMESTAMP(6)))
                """, CHAT, USER);
    }

    private AiChatRequest request() {
        var request = new AiChatRequest();
        request.setSessionId(CHAT);
        request.setMessage("queued");
        return request;
    }

    private long due() throws Exception {
        return queue.insert(CHAT, USER, "ip", json.writeValueAsString(request()), Instant.now().minusSeconds(1));
    }

    private AiChatQueueRepository.Row row(long id) {
        return queue.find(id, USER).orElseThrow();
    }

    private void accept() {
        when(submissions.submit(any(), eq(USER), anyString(), eq("ip"), any())).thenAnswer(call -> {
            AiChatSubmissionService.QueueBinding binding = call.getArgument(4);
            assertThat(row(binding.claim().row().id()).state()).isEqualTo("SENDING");
            binding.accept("next", CHAT);
            return new AiChatSubmissionService.Result("ASSOCIATED", false, "next", CHAT, null);
        });
    }

    private AiChatRequest assertSentOnce(long id) {
        return assertSentOnce(id, "queued");
    }

    private AiChatRequest assertSentOnce(long id, String expectedMessage) {
        assertThat(queue.find(id, USER)).isEmpty();
        service.dispatchDue();
        var input = ArgumentCaptor.forClass(AiChatRequest.class);
        verify(submissions).submit(input.capture(), eq(USER), eq(String.format(Locale.ROOT, "chat-queue-%019d", id)), eq("ip"), any());
        verifyNoMoreInteractions(submissions);
        assertThat(input.getValue().isQueuedChat()).isTrue();
        assertThat(input.getValue().getMessage()).isEqualTo(expectedMessage);
        return input.getValue();
    }
}
