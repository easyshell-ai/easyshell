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
        lenient().when(tasks.existsById("history")).thenReturn(true);
    }

    private WebSocketSession socket() {
        var socket=mock(WebSocketSession.class);
        when(socket.getAttributes()).thenReturn(new HashMap<>(Map.of(WebSocketAuthInterceptor.ATTR_USER_ID,2L)));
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

    @Test void unrelatedJobCannotInjectOutput() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        var job=new Job();job.setId("job");job.setTaskId("other");when(jobs.findById("job")).thenReturn(Optional.of(job));
        handler.sendLog("history","job","secret");
        verify(socket).close(CloseStatus.POLICY_VIOLATION);verify(socket,never()).sendMessage(any());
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

    @Test void credentialRevocationBeforePushBlocksRawOutputAndCleansSubscription() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        when(sessions.isCurrent(anyMap())).thenReturn(false);
        handler.sendLog("history","job","password=do-not-send");
        verify(socket).close(CloseStatus.POLICY_VIOLATION);verify(socket,never()).sendMessage(any());
        verifyNoInteractions(jobs);
        handler.sendLog("history","job","again");verify(socket,times(1)).close(any());
    }

    @Test void jobLookupFailureClosesEvenWhenAuditAndCloseThrow() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        when(jobs.findById("job")).thenThrow(new IllegalStateException("db-secret"));
        doThrow(new IllegalStateException("audit-secret")).when(audit).logSync(any(),any(),any(),any(),any(),any(),any(),any());
        doThrow(new java.io.IOException("close failed")).when(socket).close(any());
        handler.sendLog("history","job","raw-secret");
        verify(socket).close(CloseStatus.POLICY_VIOLATION);verify(socket,never()).sendMessage(any());
        handler.sendLog("history","job","raw-secret");verify(jobs,times(1)).findById("job");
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

    @Test void inactiveAccountIsRecheckedBeforeEachPush() throws Exception {
        var socket=socket();handler.afterConnectionEstablished(socket);
        var disabled=new User();disabled.setStatus(0);when(users.findById(2L)).thenReturn(Optional.of(disabled));
        handler.sendLog("history","job","raw-secret");verify(socket).close(CloseStatus.POLICY_VIOLATION);
        verify(socket,never()).sendMessage(any());verifyNoInteractions(jobs);
    }
}
