package com.easyshell.server.websocket;

import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.*;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.UserSessionsRevokedEvent;
import com.easyshell.server.workflow.engine.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.*;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkflowRunWebSocketHandlerTest {
    private final WorkflowRunRepository runs = mock(WorkflowRunRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final LiteUserAccess active = mock(LiteUserAccess.class);
    private final UserSessionAccess sessions = mock(UserSessionAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private WorkflowRunWebSocketHandler handler;

    @BeforeEach void setup() {
        handler = new WorkflowRunWebSocketHandler(runs, mock(WorkflowRepository.class), audit, users);
        handler.setUserSessionAccess(sessions);
        ReflectionTestUtils.setField(handler, "liteUsers", active);
    }

    private WebSocketSession session() {
        var session = mock(WebSocketSession.class);
        Map<String, Object> attrs = new HashMap<>(); attrs.put(UserSessionAccess.ATTR_USER_ID, 99L);
        attrs.put(UserSessionAccess.ATTR_USERNAME, "global-user");
        attrs.put(UserSessionAccess.ATTR_SESSION_GENERATION, 0L);
        attrs.put(UserSessionAccess.ATTR_SESSION_EXPIRES_AT, Instant.now().plusSeconds(300));
        when(session.getAttributes()).thenReturn(attrs);
        lenient().when(session.getUri()).thenReturn(URI.create("ws://localhost/ws/workflow/run/run?token=hidden"));
        lenient().when(session.isOpen()).thenReturn(true);
        when(sessions.isCurrent(attrs)).thenReturn(true);
        return session;
    }

    private WorkflowEvent event() {
        return new WorkflowEvent("NODE_STARTED", "run", "node", "started", null, Instant.now());
    }

    @ParameterizedTest @ValueSource(strings = {"viewer", "operator", "admin", "super_admin", "unknown", ""})
    void globalAccountReceivesOthersEventsAndPongRegardlessOfLegacyRole(String role) throws Exception {
        var run = new WorkflowRun(); run.setStartedBy(42L); run.setInputJson("{\"value\":1}");
        when(runs.findById("run")).thenReturn(Optional.of(run));
        var user = new User(); user.setRole(role); user.setStatus(1);
        when(active.requireActive(99L)).thenReturn(user);
        var session = session(); handler.afterConnectionEstablished(session);
        handler.broadcast(event()); handler.handleTextMessage(session, new TextMessage("PING"));
        verify(session, times(2)).sendMessage(any()); verify(session, never()).close(any());
    }

    @Test void unauthenticatedOrRevokedHandshakeNeverRegisters() throws Exception {
        var session = session(); when(sessions.isCurrent(session.getAttributes())).thenReturn(false);
        handler.afterConnectionEstablished(session); handler.broadcast(event());
        verify(session).close(CloseStatus.POLICY_VIOLATION); verify(session, never()).sendMessage(any());
        verifyNoInteractions(runs);
    }

    @Test void revokeEventClosesMatchingRunSubscriptions() throws Exception {
        when(runs.findById("run")).thenReturn(Optional.of(new WorkflowRun()));
        var session = session();
        handler.afterConnectionEstablished(session);
        when(sessions.isCurrent(anyMap())).thenReturn(false);

        handler.onUserSessionsRevoked(new UserSessionsRevokedEvent(99L));

        verify(session).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test void missingSessionAttributesFailClosedAtHandshake() throws Exception {
        var session = mock(WebSocketSession.class);
        when(session.getAttributes()).thenReturn(Map.of());
        handler.afterConnectionEstablished(session);
        verify(session).close(CloseStatus.POLICY_VIOLATION);
        verifyNoInteractions(runs);
    }

    @Test void boundedIdlePassEventuallyChecksEveryRegisteredSession() throws Exception {
        when(runs.findById("run")).thenReturn(Optional.of(new WorkflowRun()));
        List<WebSocketSession> all = new ArrayList<>();
        for (int i = 0; i < 205; i++) {
            var session = session(); all.add(session); handler.afterConnectionEstablished(session);
        }
        // All mock attribute maps compare equal; revoke the shared session state after registration.
        when(sessions.isCurrent(anyMap())).thenReturn(false);
        handler.validateIdleSessions();
        int first = 0;
        for (var session : all) {
            first += mockingDetails(session).getInvocations().stream().filter(call -> call.getMethod().getName().equals("close")).count();
        }
        assertThat(first).isEqualTo(200);
        handler.validateIdleSessions();
        for (var session : all) verify(session).close(CloseStatus.POLICY_VIOLATION);
    }

    @ParameterizedTest @ValueSource(strings = {"PING", "ignored", "broadcast", "idle"})
    void generationExpiryOrAccountRevocationClosesAndRemovesSubscription(String activity) throws Exception {
        when(runs.findById("run")).thenReturn(Optional.of(new WorkflowRun()));
        var session = session(); handler.afterConnectionEstablished(session);
        when(sessions.isCurrent(session.getAttributes())).thenReturn(false);
        switch (activity) {
            case "broadcast" -> handler.broadcast(event());
            case "idle" -> handler.validateIdleSessions();
            default -> handler.handleTextMessage(session, new TextMessage(activity));
        }
        handler.broadcast(event());
        verify(session).close(CloseStatus.POLICY_VIOLATION); verify(session, never()).sendMessage(any());
    }

    @Test void missingRunAndRepositoryFailureFailClosed() throws Exception {
        var missing = session(); handler.afterConnectionEstablished(missing);
        verify(missing).close(CloseStatus.POLICY_VIOLATION);
        when(runs.findById("run")).thenThrow(new IllegalStateException("unavailable"));
        var failed = session(); handler.afterConnectionEstablished(failed);
        verify(failed).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test void inactiveUserFailsClosedEvenIfSessionCheckPassed() throws Exception {
        var session = session();
        when(active.requireActive(99L)).thenThrow(new IllegalStateException("inactive"));
        handler.afterConnectionEstablished(session);
        verify(session).close(CloseStatus.POLICY_VIOLATION); verifyNoInteractions(runs);
    }

    @Test void broadcasterMasksMessagesAndNeverSendsNodePayload() throws Exception {
        when(runs.findById("run")).thenReturn(Optional.of(new WorkflowRun()));
        var session = session(); handler.afterConnectionEstablished(session);
        new WorkflowEventBroadcaster(handler, new SensitiveDataFilter()).accept(new WorkflowEvent(
                "NODE_FAILED", "run", "node", "password=secretvalue", Map.of("secret", "payloadvalue"), Instant.now()));
        var capture = org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(session).sendMessage(capture.capture());
        assertThat(capture.getValue().getPayload()).contains("password=***")
                .doesNotContain("secretvalue", "payloadvalue", "payload");
        handler.afterConnectionClosed(session, CloseStatus.NORMAL);
        handler.broadcast(event()); verify(session).sendMessage(any());
    }
}
