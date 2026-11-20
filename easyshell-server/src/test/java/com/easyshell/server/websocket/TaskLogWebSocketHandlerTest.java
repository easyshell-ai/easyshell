package com.easyshell.server.websocket;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.service.*;
import com.easyshell.server.security.UserSessionAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;
import java.net.URI;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class TaskLogWebSocketHandlerTest {
    private final TaskRepository tasks=mock(TaskRepository.class);
    private final JobRepository jobs=mock(JobRepository.class);
    private final UserRepository users=mock(UserRepository.class);
    private final UserSessionAccess sessions=mock(UserSessionAccess.class);
    private final AuditLogService audit=mock(AuditLogService.class);
    private TaskLogWebSocketHandler handler;

    @BeforeEach void setup() {
        handler=new TaskLogWebSocketHandler(tasks,mock(TaskTargetSnapshotRepository.class),mock(HostAclService.class),users,jobs,audit);
        org.springframework.test.util.ReflectionTestUtils.setField(handler,"userSessions",sessions);
        org.springframework.test.util.ReflectionTestUtils.setField(handler,"sensitiveDataFilter",new com.easyshell.server.ai.security.SensitiveDataFilter());
        lenient().when(sessions.isCurrent(anyMap())).thenReturn(true);
        var user=new User();user.setId(2L);user.setStatus(1);user.setRole("viewer");
        lenient().when(users.findById(2L)).thenReturn(Optional.of(user));
        var other=new User();other.setId(3L);other.setStatus(1);other.setRole("viewer");
        lenient().when(users.findById(3L)).thenReturn(Optional.of(other));
        lenient().when(tasks.existsById("history")).thenReturn(true);
    }

    private WebSocketSession socket() {
        return socket(2L, java.time.Instant.now().plusSeconds(300));
    }

    private WebSocketSession socket(Long userId, java.time.Instant expiresAt) {
        var socket=mock(WebSocketSession.class);
        var attributes=new HashMap<String,Object>();
        attributes.put(WebSocketAuthInterceptor.ATTR_USER_ID,userId);
        attributes.put(WebSocketAuthInterceptor.ATTR_SESSION_EXPIRES_AT,expiresAt);
        when(socket.getAttributes()).thenReturn(attributes);
        when(socket.getUri()).thenReturn(URI.create("/ws/task/log/history"));
        lenient().when(socket.isOpen()).thenReturn(true);return socket;
    }

    @Test void globalHistoryNeedsNeitherCreatorNorLiveHostSnapshot() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        var job=new Job();job.setId("job");job.setTaskId("history");
        when(jobs.findById("job")).thenReturn(Optional.of(job));
        handler.sendLog("history","job","line");
        verify(socket).sendMessage(argThat((TextMessage message)->message.getPayload().contains("line")));
        verify(socket,never()).close(any());
    }

    @Test void nullJobIdIsDroppedWithoutLookupOrSend() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        handler.sendLog("history",null,"secret");
        verify(socket,never()).sendMessage(any());
        verifyNoInteractions(jobs);
    }

    @Test void expiredIdleCredentialsCloseAndUnregister() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        when(sessions.isCurrent(anyMap())).thenReturn(false);handler.expireIdleSessions();
        verify(socket).close(CloseStatus.POLICY_VIOLATION);
        handler.sendLog("history","job","secret");verify(socket,never()).sendMessage(any());
    }

    @Test void missingCredentialsAndUnknownResourcesFailClosed() throws Exception {
        var socket=socket();when(sessions.isCurrent(anyMap())).thenReturn(false);
        handler.afterConnectionEstablished(socket);verify(socket).close(CloseStatus.POLICY_VIOLATION);
        var second=socket();when(sessions.isCurrent(anyMap())).thenReturn(true);when(tasks.existsById("history")).thenReturn(false);
        handler.afterConnectionEstablished(second);verify(second).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test void databaseFailureCannotOpenSubscription() throws Exception {
        var socket=socket();when(tasks.existsById("history")).thenThrow(new IllegalStateException());
        handler.afterConnectionEstablished(socket);verify(socket).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test void disabledAccountClosesWithinRecheckAndStopsPushes() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        when(sessions.isCurrent(anyMap())).thenReturn(false);
        handler.expireIdleSessions();
        verify(socket).close(CloseStatus.POLICY_VIOLATION);
        handler.sendLog("history","job","password=do-not-send");
        verify(socket,never()).sendMessage(any());
        verifyNoInteractions(jobs);
    }

    @Test void expiredSessionStopsPushesWithoutWaitingForTheScheduler() throws Exception {
        var socket=socket(2L, java.time.Instant.now().minusSeconds(1));
        handler.afterConnectionEstablished(socket);
        handler.sendLog("history","job","secret");
        verify(socket).close(CloseStatus.POLICY_VIOLATION);
        verify(socket,never()).sendMessage(any());
        verifyNoInteractions(jobs);
    }

    @Test void revokeEventClosesOnlyThatUsersSubscriptions() throws Exception {
        var revoked=socket(2L, java.time.Instant.now().plusSeconds(300));
        var other=socket(3L, java.time.Instant.now().plusSeconds(300));
        handler.afterConnectionEstablished(revoked);
        handler.afterConnectionEstablished(other);

        handler.onUserSessionsRevoked(new UserSessionsRevokedEvent(2L));

        verify(revoked).close(CloseStatus.POLICY_VIOLATION);
        verify(other,never()).close(any());
        var job=new Job();job.setTaskId("history");when(jobs.findById("job")).thenReturn(Optional.of(job));
        handler.sendLog("history","job","still-delivered");
        verify(other).sendMessage(argThat((TextMessage message)->message.getPayload().contains("still-delivered")));
    }

    @Test void normalDisconnectUnregistersAndCannotReceiveFurtherEvents() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        handler.afterConnectionClosed(socket,CloseStatus.NORMAL);
        handler.sendLog("history","job","raw-secret");verifyNoInteractions(jobs);verify(socket,never()).sendMessage(any());
    }

    @Test void pushesUseSharedMaskingInsteadOfRawCredentials() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        var job=new Job();job.setTaskId("history");when(jobs.findById("job")).thenReturn(Optional.of(job));
        String raw="password=do-not-send";
        String masked=new com.easyshell.server.ai.security.SensitiveDataFilter().filter(raw);
        handler.sendLog("history","job",raw);
        verify(socket).sendMessage(argThat((TextMessage event)->!event.getPayload().contains("do-not-send")
                && event.getPayload().contains(masked)));
    }

}
