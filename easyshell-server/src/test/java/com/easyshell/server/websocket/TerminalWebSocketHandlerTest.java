package com.easyshell.server.websocket;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.UserSessionsRevokedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TerminalWebSocketHandlerTest {
    private static final String AGENT = "ag_demo_host_01";
    private static final String CONNECTION = "original-agent-connection";
    private static final long USER = 42L;
    @Mock private AgentWebSocketHandler agentHandler;
    @Mock private HostAclService acl;
    @Mock private AuditLogService audit;
    @Mock private com.easyshell.server.security.UserSessionAccess userSessions;
    private TerminalWebSocketHandler handler;

    @BeforeEach
    void setUp() {
        handler = new TerminalWebSocketHandler(agentHandler, acl, audit);
        org.springframework.test.util.ReflectionTestUtils.setField(handler,"userSessions",userSessions);
        lenient().when(userSessions.isCurrent(anyMap())).thenReturn(true);
        lenient().doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(agentHandler).afterTerminalConnectionFenceRelease(any());
    }

    @AfterEach
    void shutDown() {
        handler.stopRevocationChecks();
    }

    private WebSocketSession session() throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(WebSocketAuthInterceptor.ATTR_USER_ID, USER);
        when(session.getAttributes()).thenReturn(attributes);
        lenient().when(session.getUri()).thenReturn(new URI("/ws/terminal/" + AGENT + "?token=fake"));
        lenient().when(session.isOpen()).thenReturn(true);
        return session;
    }

    private void allowOpen() {
        when(acl.activeGeneration(USER, AGENT)).thenReturn(OptionalLong.of(3));
        when(acl.isActiveGeneration(USER, AGENT, 3)).thenReturn(true);
        when(agentHandler.terminalConnectionId(AGENT, 3)).thenReturn(CONNECTION);
        when(agentHandler.sendTerminalFrame(eq(AGENT), eq(3L), eq(CONNECTION), anyString(), any()))
                .thenAnswer(call -> call.<BooleanSupplier>getArgument(4).getAsBoolean());
    }

    private String open(WebSocketSession session) throws Exception {
        handler.afterConnectionEstablished(session);
        return (String) session.getAttributes().get("termSessionId");
    }

    private void denied(WebSocketSession session) throws Exception {
        verify(session).close(CloseStatus.POLICY_VIOLATION);
        verify(audit).logSync(eq(USER), anyString(), eq("WS_ACCESS_DENIED"), eq("agent"),
                eq(AGENT), anyString(), isNull(), eq("denied"));
    }

    @Test
    void activeAccountCanOpenTerminal() throws Exception {
        allowOpen();
        WebSocketSession session = session();
        open(session);
        verify(agentHandler).sendTerminalFrame(eq(AGENT), eq(3L), eq(CONNECTION), contains("terminal_open"), any());
        verify(acl).isActiveGeneration(USER, AGENT, 3);
    }

    @Test
    void revokeEventClosesTerminalsForThatUser() throws Exception {
        allowOpen();
        WebSocketSession session = session();
        open(session);
        when(userSessions.isCurrent(anyMap())).thenReturn(false);

        handler.onUserSessionsRevoked(new UserSessionsRevokedEvent(USER));

        verify(session, timeout(3000)).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    void missingHostAuthorizationIsDenied() throws Exception {
        WebSocketSession session = session();
        when(acl.activeGeneration(USER, AGENT)).thenReturn(OptionalLong.empty());
        open(session);
        denied(session);
        verify(agentHandler, never()).sendTerminalFrame(anyString(), anyLong(), anyString(), anyString(), any());
    }

    @Test
    void databaseFailureIsDenied() throws Exception {
        WebSocketSession session = session();
        when(acl.activeGeneration(USER, AGENT)).thenThrow(new IllegalStateException());
        open(session);
        denied(session);
        verify(agentHandler, never()).sendTerminalFrame(anyString(), anyLong(), anyString(), anyString(), any());
    }

    @Test
    void revocationStopsInputAndDisposesOriginalPtyOnlyOnce() throws Exception {
        allowOpen();
        WebSocketSession session = session();
        open(session);
        when(acl.isActiveGeneration(USER, AGENT, 3)).thenReturn(false);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"input\",\"data\":\"id\"}"));
        handler.afterConnectionClosed(session, CloseStatus.POLICY_VIOLATION);
        denied(session);
        verify(agentHandler, never()).sendTerminalFrame(eq(AGENT), anyLong(), anyString(), contains("terminal_input"), any());
        verify(agentHandler).sendTerminalFrame(eq(AGENT), eq(3L), eq(CONNECTION), contains("terminal_close"), any());
    }

    @Test
    void generationChangeOrDisabledUserStopsOutput() throws Exception {
        allowOpen();
        WebSocketSession session = session();
        String id = open(session);
        when(acl.isActiveGeneration(USER, AGENT, 3)).thenReturn(false);
        handler.handleAgentOutput(id, "secret");
        denied(session);
        verify(session, never()).sendMessage(any());
    }

    @Test
    void recheckFailureStopsReady() throws Exception {
        allowOpen();
        WebSocketSession session = session();
        String id = open(session);
        when(acl.isActiveGeneration(USER, AGENT, 3)).thenThrow(new IllegalStateException());
        handler.handleAgentReady(id);
        denied(session);
        verify(session, never()).sendMessage(any());
    }

    @Test
    void resizeIsRechecked() throws Exception {
        allowOpen();
        WebSocketSession session = session();
        open(session);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"resize\",\"cols\":80,\"rows\":24}"));
        verify(acl, times(2)).isActiveGeneration(USER, AGENT, 3);
        verify(agentHandler).sendTerminalFrame(eq(AGENT), eq(3L), eq(CONNECTION), contains("terminal_resize"), any());
    }

    @Test void expiredIdleSessionReleasesPtyOnOriginalHostAndStopsInput() throws Exception {
        allowOpen();var session=session();open(session);
        when(userSessions.isCurrent(session.getAttributes())).thenReturn(false);
        handler.expireIdleSessions();
        denied(session);
        verify(agentHandler).sendTerminalFrame(eq(AGENT), eq(3L), eq(CONNECTION), contains("terminal_close"), any());
        handler.handleTextMessage(session,new TextMessage("{\"type\":\"input\",\"data\":\"id\"}"));
        verify(agentHandler, never()).sendTerminalFrame(eq(AGENT), anyLong(), anyString(), contains("terminal_input"), any());
    }

    @Test
    void terminalOutputMustBelongToExactConnectionAndGeneration() throws Exception {
        allowOpen();
        String id = open(session());

        assertThat(handler.isSessionOwnedByAgent(id, AGENT, 3, CONNECTION)).isTrue();
        assertThat(handler.isSessionOwnedByAgent(id, AGENT, 4, CONNECTION)).isFalse();
        assertThat(handler.isSessionOwnedByAgent(id, AGENT, 3, "replacement-connection")).isFalse();
        assertThat(handler.isSessionOwnedByAgent(id, "another-agent", 3, CONNECTION)).isFalse();
    }

    @Test
    void ambiguousOpenClosesExactTargetAndDisallowsItsLateOpen() throws Exception {
        allowOpen();
        var browser = session();
        var permit = new java.util.concurrent.atomic.AtomicReference<BooleanSupplier>();
        when(agentHandler.sendTerminalFrame(eq(AGENT), eq(3L), eq(CONNECTION), contains("terminal_open"), any()))
                .thenAnswer(call -> {
                    permit.set(call.getArgument(4));
                    return false;
                });

        String id = open(browser);

        assertThat(permit.get().getAsBoolean()).isFalse();
        assertThat(handler.isSessionOwnedByAgent(id, AGENT, 3, CONNECTION)).isFalse();
        verify(browser).close(CloseStatus.NORMAL);
        verify(agentHandler).sendTerminalFrame(eq(AGENT), eq(3L), eq(CONNECTION),
                contains("\"sessionId\":\"" + id + "\""), argThat(BooleanSupplier::getAsBoolean));
        verify(agentHandler).sendTerminalFrame(eq(AGENT), eq(3L), eq(CONNECTION), contains("terminal_close"), any());
    }

    @Test void missingSessionCredentialsCannotOpenTerminal() throws Exception {
        var session=session();when(userSessions.isCurrent(anyMap())).thenReturn(false);
        open(session);
        verify(session).close(CloseStatus.POLICY_VIOLATION);
        verify(audit).logSync(isNull(),anyString(),eq("WS_ACCESS_DENIED"),eq("agent"),eq(AGENT),anyString(),isNull(),eq("denied"));
        verify(agentHandler, never()).sendTerminalFrame(anyString(), anyLong(), anyString(), anyString(), any());
    }
}
