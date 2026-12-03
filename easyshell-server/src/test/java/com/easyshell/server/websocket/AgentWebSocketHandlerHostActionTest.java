package com.easyshell.server.websocket;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.service.HostActionService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentWebSocketHandlerHostActionTest {

    private HostIdentityService identities;
    private AgentWebSocketHandler handler;
    private WebSocketSession session;

    @BeforeEach
    void setUp() {
        identities = mock(HostIdentityService.class);
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 3, true));
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        handler = new AgentWebSocketHandler(mock(TaskService.class), mock(JobRepository.class),
                mock(JdbcTemplate.class));
        handler.setSendProtocol(new AgentConnectionFence(identities, manager), mock(JobSendLedger.class));
        session = connection(3);
        handler.afterConnectionEstablished(session);
    }

    private WebSocketSession connection(long generation) {
        WebSocketSession result = mock(WebSocketSession.class, org.mockito.Mockito.withSettings()
                .extraInterfaces(org.springframework.web.socket.adapter.NativeWebSocketSession.class));
        var tomcat = mock(org.apache.tomcat.websocket.WsSession.class);
        when(tomcat.getUserProperties()).thenReturn(new HashMap<>());
        when(((org.springframework.web.socket.adapter.NativeWebSocketSession) result).getNativeSession())
                .thenReturn(tomcat);
        Map<String, Object> attributes = new HashMap<>();
        Instant expiry = Instant.now().plusSeconds(600);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_ID, "host");
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_GENERATION, generation);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_EXPIRES_AT, expiry);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_AUTH_KIND,
                WebSocketAuthInterceptor.AgentAuthKind.LEGACY);
        when(result.getAttributes()).thenReturn(attributes);
        when(result.isOpen()).thenReturn(true);
        return result;
    }

    @Test
    void sendsExactHostActionFrameOnTheAuthenticatedFencedConnection() throws Exception {
        String actionId = "123e4567-e89b-12d3-a456-426614174000";

        var outcome = handler.sendHostAction("host", actionId, "REBOOT_HOST", 3L);

        assertThat(outcome).isEqualTo(AgentWebSocketHandler.HostActionSendOutcome.SENT);
        var message = ArgumentCaptor.forClass(TextMessage.class);
        verify(session).sendMessage(message.capture());
        var json = new ObjectMapper().readTree(message.getValue().getPayload());
        assertThat(json.get("type").asText()).isEqualTo("host_action");
        assertThat(json.get("actionId").asText()).isEqualTo(actionId);
        assertThat(json.get("action").asText()).isEqualTo("REBOOT_HOST");
        assertThat(json.get("delaySeconds").asInt()).isEqualTo(1);
    }

    @Test
    void noLiveConnectionIsProvenNotSent() {
        handler.afterConnectionClosed(session, CloseStatus.NORMAL);

        assertThat(handler.sendHostAction("host", "123e4567-e89b-12d3-a456-426614174000", "SHUTDOWN_HOST", 3L))
                .isEqualTo(AgentWebSocketHandler.HostActionSendOutcome.NOT_SENT);
    }

    @Test
    void writeFailureIsUnknownBecauseTheFrameMayHaveReachedTheAgent() throws Exception {
        doThrow(new java.io.IOException("write acknowledgement lost"))
                .when(session).sendMessage(any());

        assertThat(handler.sendHostAction("host", "123e4567-e89b-12d3-a456-426614174000", "REBOOT_HOST", 3L))
                .isEqualTo(AgentWebSocketHandler.HostActionSendOutcome.UNKNOWN);
    }

    @Test
    void reconnectingAgentReconcilesPendingRestartActions() {
        handler.afterConnectionClosed(session, CloseStatus.NORMAL);
        var actions = mock(HostActionService.class);
        handler.setHostActionService(actions);

        handler.afterConnectionEstablished(connection(3));

        verify(actions).agentReconnected("host", 3);
    }

    @Test
    void resultFrameIsForwardedWithTheFencedGenerationAndValidatedByTheService() {
        var actions = mock(HostActionService.class);
        handler.setHostActionService(actions);
        String actionId = "123e4567-e89b-12d3-a456-426614174000";

        handler.handleTextMessage(session, new TextMessage("{\"type\":\"host_action_result\","
                + "\"actionId\":\"" + actionId + "\",\"status\":\"ACCEPTED\",\"detail\":\"systemd\"}"));

        verify(actions).applyResult("host", 3, actionId, "ACCEPTED", "systemd");
    }

    @Test
    void resultFrameWithoutActionIdIsStillHandedToValidationAndNotExecuted() {
        var actions = mock(HostActionService.class);
        handler.setHostActionService(actions);

        handler.handleTextMessage(session, new TextMessage(
                "{\"type\":\"host_action_result\",\"status\":\"ACCEPTED\"}"));

        verify(actions).applyResult("host", 3, "", "ACCEPTED", null);
    }
}
