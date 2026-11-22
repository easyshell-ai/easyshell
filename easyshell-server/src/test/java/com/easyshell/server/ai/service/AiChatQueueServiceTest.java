package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("AiChatQueueService")
class AiChatQueueServiceTest {
    @Mock private AiChatQueueRepository queue;
    @Mock private AiChatSessionRepository sessions;
    @Mock private LiteUserAccess users;
    @Mock private AiChatSubmissionService submissions;

    private final ObjectMapper json = new ObjectMapper();
    private AiChatQueueService service;

    @BeforeEach
    void setUp() {
        service = new AiChatQueueService(queue, sessions, users, json, submissions);
        lenient().when(sessions.findByIdForUpdate(anyString()))
                .thenAnswer(call -> Optional.of(session(call.getArgument(0), 9L)));
    }

    @Test
    void enqueueRejectsChildSessionsAndFullQueues() {
        AiChatSession child = session("chat_child", 9L);
        child.setParentSessionId("chat_parent");
        when(sessions.findByIdForUpdate("chat_child")).thenReturn(Optional.of(child));
        assertThatThrownBy(() -> service.enqueue(request("chat_child", "hello"), 9L, "127.0.0.1"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("子 Agent");

        when(queue.pendingCount("chat_main", 9L)).thenReturn(20);
        assertThatThrownBy(() -> service.enqueue(request("chat_main", "hello"), 9L, "127.0.0.1"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("上限");
        verify(queue, never()).insert(anyString(), anyLong(), any(), anyString(), any());
    }

    @Test
    void dispatchNowOnlyPromotesPendingQueueItemsOwnedByTheUser() {
        when(queue.find(12L, 9L)).thenReturn(Optional.of(row(12L, "chat_main", 9L, "queue")));
        when(queue.dispatchNow(12L, 9L)).thenReturn(1);
        service.dispatchNow(12L, 9L);
        verify(queue).dispatchNow(12L, 9L);

        when(queue.find(13L, 9L)).thenReturn(Optional.of(row(13L, "chat_main", 9L, "queue")));
        when(queue.dispatchNow(13L, 9L)).thenReturn(0);
        assertThatThrownBy(() -> service.dispatchNow(13L, 9L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("发送");
    }

    @Test
    void dispatchNowRejectsSteerRows() {
        when(queue.find(14L, 9L)).thenReturn(Optional.of(row(14L, "chat_main", 9L, "steer")));

        assertThatThrownBy(() -> service.dispatchNow(14L, 9L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("插话");
        verify(queue, never()).dispatchNow(anyLong(), anyLong());
    }

    @Test
    void dispatcherCompletesAssociatedSubmission() {
        var row = row(7L, "chat_main", 9L, "queue");
        when(queue.due(any(), eq(20))).thenReturn(List.of(row));
        when(queue.hasUnfinishedRun("chat_main")).thenReturn(false);
        when(queue.hasActiveContinuation("chat_main")).thenReturn(false);
        when(queue.firstQueueForSessionForUpdate(eq("chat_main"), any(), eq(1))).thenReturn(List.of(row));
        when(queue.claimQueue(7L)).thenReturn(true);
        when(submissions.submit(any(), eq(9L), eq("chat-queue-0000000000000000007"), anyString()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run_1", "chat_main", null));

        service.dispatchDue();

        verify(queue).complete(7L);
        verify(queue, never()).fail(eq(7L), anyString());
    }

    @Test
    void dispatcherRetriesBusySessionWithBackoff() {
        var row = row(8L, "chat_main", 9L, "queue");
        when(queue.due(any(), eq(20))).thenReturn(List.of(row));
        when(queue.hasUnfinishedRun("chat_main")).thenReturn(false);
        when(queue.hasActiveContinuation("chat_main")).thenReturn(false);
        when(queue.firstQueueForSessionForUpdate(eq("chat_main"), any(), eq(1))).thenReturn(List.of(row));
        when(queue.claimQueue(8L)).thenReturn(true);
        when(submissions.submit(any(), eq(9L), anyString(), anyString()))
                .thenThrow(new BusinessException(409, "session busy"));

        service.dispatchDue();

        verify(queue).release(eq(8L), any(Instant.class), contains("busy"));
        verify(queue, never()).fail(eq(8L), anyString());
    }

    @Test
    void dispatcherNeverRetriesUnknownSubmission() {
        var row = row(9L, "chat_main", 9L, "queue");
        when(queue.due(any(), eq(20))).thenReturn(List.of(row));
        when(queue.hasUnfinishedRun("chat_main")).thenReturn(false);
        when(queue.hasActiveContinuation("chat_main")).thenReturn(false);
        when(queue.firstQueueForSessionForUpdate(eq("chat_main"), any(), eq(1))).thenReturn(List.of(row));
        when(queue.claimQueue(9L)).thenReturn(true);
        when(submissions.submit(any(), eq(9L), anyString(), anyString()))
                .thenReturn(new AiChatSubmissionService.Result("UNKNOWN", false, null, null, null));

        service.dispatchDue();

        verify(queue).fail(eq(9L), contains("未知"));
        verify(queue, never()).complete(9L);
    }

    @Test
    void dispatcherSkipsSessionsWithAnActiveRun() {
        when(queue.due(any(), eq(20))).thenReturn(List.of(row(10L, "chat_main", 9L, "queue")));
        when(queue.hasUnfinishedRun("chat_main")).thenReturn(true);

        service.dispatchDue();

        verify(queue, never()).claimQueue(anyLong());
        verifyNoInteractions(submissions);
    }

    @Test
    void editRejectsSteerRows() {
        when(queue.find(15L, 9L)).thenReturn(Optional.of(row(15L, "chat_main", 9L, "steer")));

        assertThatThrownBy(() -> service.edit(15L, 9L, "changed"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("插话");
        verify(queue, never()).edit(anyLong(), anyLong(), anyString());
    }

    @Test
    void sendingFailureSteerCannotBeRetriedThroughTheApi() {
        var failed = new AiChatQueueRepository.Row(16L, "chat_main", 9L, "127.0.0.1",
                requestJson("chat_main", "already in history"), "FAILED", 0, Instant.now(),
                ChatSteerService.SENDING_ENDED_ERROR, Instant.now(), Instant.now(), "steer");
        when(queue.find(16L, 9L)).thenReturn(Optional.of(failed));

        assertThatThrownBy(() -> service.retry(16L, 9L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("已写入历史");
        verify(queue, never()).retry(anyLong(), anyLong());
    }

    private AiChatSession session(String id, long userId) {
        AiChatSession session = new AiChatSession();
        session.setId(id);
        session.setUserId(userId);
        session.setProvider("default");
        session.setTitle("test");
        return session;
    }

    private AiChatRequest request(String sessionId, String message) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(sessionId);
        request.setMessage(message);
        return request;
    }

    private String requestJson(String sessionId, String message) {
        try {
            return json.writeValueAsString(request(sessionId, message));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private AiChatQueueRepository.Row row(long id, String sessionId, long userId, String delivery) {
        return new AiChatQueueRepository.Row(id, sessionId, userId, "127.0.0.1",
                requestJson(sessionId, "queued hello"), "PENDING", 0, Instant.now(), null,
                Instant.now(), Instant.now(), delivery);
    }
}
