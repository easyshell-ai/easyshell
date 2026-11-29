package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.TaskScheduler;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** MD-4 send-now: one server-side call with the full action matrix. */
@ExtendWith(MockitoExtension.class)
@DisplayName("AiChatQueueService send-now (MD-3/MD-4)")
class AiChatQueueSendNowTest {
    @Mock private AiChatQueueRepository queue;
    @Mock private AiChatSessionRepository sessions;
    @Mock private LiteUserAccess users;
    @Mock private AiChatSubmissionService submissions;
    @Mock private AiChatRuns runs;
    @Mock private TaskScheduler scheduler;

    private final ObjectMapper json = new ObjectMapper();
    private SessionDeliveryGate gate;
    private AiChatQueueService service;

    @BeforeEach
    void setUp() {
        gate = new SessionDeliveryGate(runs, queue, sessions);
        service = new AiChatQueueService(queue, sessions, users, json, submissions, gate, scheduler);
        lenient().when(sessions.findByIdForUpdate("chat")).thenReturn(Optional.of(session()));
    }

    @Test
    void openRunPromotesTheQueueRowToSteer() {
        when(queue.find(12L, 9L)).thenReturn(Optional.of(row(12L, "PENDING", false)));
        when(queue.hasUnfinishedRun("chat")).thenReturn(true);
        when(runs.acceptsSteer("chat")).thenReturn(true);
        when(queue.promoteToSteer(12L, 9L)).thenReturn(1);

        var result = service.sendNow(12L, 9L);

        assertThat(result.action()).isEqualTo("STEER");
        assertThat(result.delivery()).isEqualTo("steer");
        assertThat(result.id()).isEqualTo(12L);
        verify(queue).promoteToSteer(12L, 9L);
        verify(queue, never()).complete(anyLong());
        verifyNoInteractions(submissions);
    }

    @Test
    void attachmentRowStaysQueuedWhileRunningEvenWhenTheRunIsOpen() {
        var row = row(17L, "PENDING", true);
        when(queue.find(17L, 9L)).thenReturn(Optional.of(row));
        when(queue.hasUnfinishedRun("chat")).thenReturn(true);
        when(runs.acceptsSteer("chat")).thenReturn(true);

        var result = service.sendNow(17L, 9L);

        assertThat(result.action()).isEqualTo("QUEUED_AFTER_RUN");
        assertThat(result.delivery()).isEqualTo("queue");
        assertThat(row.requestJson()).contains("attachment-1");
        verify(queue, never()).promoteToSteer(anyLong(), anyLong());
        verify(queue, never()).claimQueue(anyLong());
        verifyNoInteractions(submissions);
    }

    @Test
    void closingRunKeepsTheRowQueued() {
        when(queue.find(18L, 9L)).thenReturn(Optional.of(row(18L, "PENDING", false)));
        when(queue.hasUnfinishedRun("chat")).thenReturn(true);
        when(runs.acceptsSteer("chat")).thenReturn(false);

        var result = service.sendNow(18L, 9L);

        assertThat(result.action()).isEqualTo("QUEUED_AFTER_RUN");
        verify(queue, never()).promoteToSteer(anyLong(), anyLong());
    }

    @Test
    void waitingAnswerClaimsQueueOnlyAndDispatchesSynchronously() {
        var row = row(13L, "PENDING", false);
        when(queue.find(13L, 9L)).thenReturn(Optional.of(row));
        when(queue.hasUnfinishedRun("chat")).thenReturn(false);
        when(queue.hasActiveContinuation("chat")).thenReturn(true);
        when(queue.claimQueue(13L)).thenReturn(true);
        when(submissions.submit(any(), eq(9L), eq("chat-queue-0000000000000000013"), anyString()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run-9", "chat", null));

        var result = service.sendNow(13L, 9L);

        assertThat(result.action()).isEqualTo("DISPATCHED");
        assertThat(result.runId()).isEqualTo("run-9");
        assertThat(result.sessionId()).isEqualTo("chat");
        verify(queue).claimQueue(13L);
        verify(queue).complete(13L);
        verify(queue, never()).dispatchNow(anyLong(), anyLong());
        verify(queue, never()).promoteToSteer(anyLong(), anyLong());
    }

    @Test
    void waitingAnswerSubmissionFailureReportsThatTheQuestionMayBeCancelled() {
        var pending = row(18L, "PENDING", false);
        var failed = row(18L, "FAILED", false);
        when(queue.find(18L, 9L)).thenReturn(Optional.of(pending), Optional.of(pending), Optional.of(failed));
        when(queue.hasUnfinishedRun("chat")).thenReturn(false);
        when(queue.hasActiveContinuation("chat")).thenReturn(true);
        when(queue.claimQueue(18L)).thenReturn(true);
        when(submissions.submit(any(), eq(9L), anyString(), anyString()))
                .thenThrow(new BusinessException(500, "provider unavailable"));

        var result = service.sendNow(18L, 9L);

        assertThat(result.action()).isEqualTo("REJECTED").isNotEqualTo("DISPATCHED");
        assertThat(result.reason())
                .contains("立即发送失败", "已标记失败", "提问可能已取消")
                .doesNotContain("稍后重试");
        verify(queue).claimQueue(18L);
        verify(queue).fail(eq(18L), contains("provider unavailable"));
        verify(queue, never()).complete(anyLong());
    }

    @Test
    void waitingAnswerRetryableFailureReportsTheReleasedRowAndCancelledQuestionRisk() {
        var pending = row(19L, "PENDING", false);
        when(queue.find(19L, 9L)).thenReturn(Optional.of(pending), Optional.of(pending), Optional.of(pending));
        when(queue.hasUnfinishedRun("chat")).thenReturn(false);
        when(queue.hasActiveContinuation("chat")).thenReturn(true);
        when(queue.claimQueue(19L)).thenReturn(true);
        when(submissions.submit(any(), eq(9L), anyString(), anyString()))
                .thenThrow(new BusinessException(409, "session busy"));

        var result = service.sendNow(19L, 9L);

        assertThat(result.action()).isEqualTo("REJECTED").isNotEqualTo("DISPATCHED");
        assertThat(result.reason())
                .contains("立即发送失败", "已回到队列", "提问可能已取消")
                .doesNotContain("稍后重试");
        verify(queue).claimQueue(19L);
        verify(queue).release(eq(19L), any(Instant.class), contains("session busy"));
        verify(queue, never()).complete(anyLong());
    }

    @Test
    void idleSessionPromotesTheRowAndWakesTheDispatcher() {
        when(queue.find(14L, 9L)).thenReturn(Optional.of(row(14L, "PENDING", false)));
        when(queue.hasUnfinishedRun("chat")).thenReturn(false);
        when(queue.hasActiveContinuation("chat")).thenReturn(false);
        when(queue.dispatchNow(14L, 9L)).thenReturn(1);

        var result = service.sendNow(14L, 9L);

        assertThat(result.action()).isEqualTo("DISPATCHED");
        assertThat(result.runId()).isNull();
        verify(queue).dispatchNow(14L, 9L);
        verify(queue, never()).claimQueue(anyLong());
        verify(scheduler).schedule(any(Runnable.class), any(Instant.class));
        verifyNoInteractions(submissions);
    }

    @Test
    void steerRowsAreRejectedWithAlreadySteer() {
        when(queue.find(15L, 9L)).thenReturn(Optional.of(row(15L, "PENDING", false, "steer")));

        var result = service.sendNow(15L, 9L);

        assertThat(result.action()).isEqualTo("REJECTED");
        assertThat(result.delivery()).isEqualTo("steer");
        assertThat(result.reason()).contains("ALREADY_STEER");
        verify(queue, never()).promoteToSteer(anyLong(), anyLong());
        verify(queue, never()).claimQueue(anyLong());
        verifyNoInteractions(submissions);
    }

    @Test
    void nonPendingRowsAreRejectedWithoutDeletingThem() {
        when(queue.find(15L, 9L)).thenReturn(Optional.of(row(15L, "SENDING", false)));

        var result = service.sendNow(15L, 9L);

        assertThat(result.action()).isEqualTo("REJECTED");
        assertThat(result.reason()).contains("只有待发送");
        verify(queue, never()).delete(anyLong(), anyLong());
        verify(queue, never()).complete(anyLong());
        verify(queue, never()).claimQueue(anyLong());
        verifyNoInteractions(submissions);
    }

    @Test
    void missingRowsAreRejected() {
        when(queue.find(16L, 9L)).thenReturn(Optional.empty());

        var result = service.sendNow(16L, 9L);

        assertThat(result.action()).isEqualTo("REJECTED");
        assertThat(result.reason()).contains("不存在");
        verify(queue, never()).delete(anyLong(), anyLong());
    }

    @Test
    void stopWaitWindowRejectsSendNow() {
        when(queue.find(20L, 9L)).thenReturn(Optional.of(row(20L, "PENDING", false)));
        when(queue.hasUnfinishedRun("chat")).thenReturn(false);
        when(queue.hasActiveContinuation("chat")).thenReturn(false);
        gate.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "CANCELLED", true, false));

        var result = service.sendNow(20L, 9L);

        assertThat(result.action()).isEqualTo("REJECTED");
        assertThat(result.reason()).contains("刚停止");
        verify(queue, never()).dispatchNow(anyLong(), anyLong());
    }

    private AiChatSession session() {
        AiChatSession session = new AiChatSession();
        session.setId("chat");
        session.setUserId(9L);
        session.setProvider("default");
        session.setTitle("test");
        return session;
    }

    private AiChatQueueRepository.Row row(long id, String state, boolean attachment) {
        return row(id, state, attachment, "queue");
    }

    private AiChatQueueRepository.Row row(long id, String state, boolean attachment, String delivery) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId("chat");
        request.setMessage("queued hello");
        if (attachment) request.setAttachmentIds(List.of("attachment-1"));
        try {
            return new AiChatQueueRepository.Row(id, "chat", 9L, "127.0.0.1",
                    json.writeValueAsString(request), state, 0, Instant.now(), null,
                    Instant.now(), Instant.now(), delivery);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
