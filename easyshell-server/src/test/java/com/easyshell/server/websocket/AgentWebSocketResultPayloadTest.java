package com.easyshell.server.websocket;

import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.TaskService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.lang.reflect.Constructor;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class AgentWebSocketResultPayloadTest {

    @Test
    void websocketResultCarriesPayloadIndependentlyOfOutput() throws Exception {
        JobSendLedger ledger = mock(JobSendLedger.class);
        var handler = new AgentWebSocketHandler(mock(TaskService.class), mock(JobRepository.class),
                mock(JdbcTemplate.class));
        handler.setSendProtocol(mock(AgentConnectionFence.class), ledger);
        WebSocketSession session = mock(WebSocketSession.class);
        registerConnection(handler, session, "c1", 3L);

        String payload = "{\"schemaVersion\":1,\"resultCode\":1,\"result\":\"ISSUE_NOT_FOUND\","
                + "\"summary\":\"not found\",\"evidence\":{}}";
        ReflectionTestUtils.invokeMethod(handler, "processMessage", session, new TextMessage(
                "{\"type\":\"result\",\"jobId\":\"job-1\",\"status\":2,\"exitCode\":0,"
                        + "\"output\":\"ordinary output\",\"resultPayload\":" + quote(payload) + "}"), "host");

        ArgumentCaptor<JobResultRequest> captor = ArgumentCaptor.forClass(JobResultRequest.class);
        verify(ledger).result(captor.capture(), eq("host"), eq(3L), eq("c1"));
        assertThat(captor.getValue().getResultPayload()).isEqualTo(payload);
        assertThat(captor.getValue().getOutput()).isEqualTo("ordinary output");
    }

    @Test
    void nonTextualPayloadIsReportedAsAbsent() throws Exception {
        JobSendLedger ledger = mock(JobSendLedger.class);
        var handler = new AgentWebSocketHandler(mock(TaskService.class), mock(JobRepository.class),
                mock(JdbcTemplate.class));
        handler.setSendProtocol(mock(AgentConnectionFence.class), ledger);
        WebSocketSession session = mock(WebSocketSession.class);
        registerConnection(handler, session, "c1", 3L);

        ReflectionTestUtils.invokeMethod(handler, "processMessage", session, new TextMessage(
                "{\"type\":\"result\",\"jobId\":\"job-2\",\"status\":2,\"exitCode\":0,"
                        + "\"output\":\"output\",\"resultPayload\":{\"not\":\"text\"}}"), "host");

        ArgumentCaptor<JobResultRequest> captor = ArgumentCaptor.forClass(JobResultRequest.class);
        verify(ledger).result(captor.capture(), eq("host"), eq(3L), eq("c1"));
        assertThat(captor.getValue().getResultPayload()).isNull();
    }

    private static void registerConnection(AgentWebSocketHandler handler, WebSocketSession session,
                                           String id, long generation) throws Exception {
        @SuppressWarnings("unchecked")
        Map<WebSocketSession, Object> connections = (Map<WebSocketSession, Object>)
                ReflectionTestUtils.getField(handler, "connections");
        Class<?> connectionClass = Class.forName(
                "com.easyshell.server.websocket.AgentWebSocketHandler$Connection");
        Constructor<?> constructor = connectionClass.getDeclaredConstructor(
                String.class, long.class, WebSocketAuthInterceptor.AgentAuthKind.class, Instant.class);
        constructor.setAccessible(true);
        connections.put(session, constructor.newInstance(id, generation,
                WebSocketAuthInterceptor.AgentAuthKind.LEGACY, Instant.now().plusSeconds(60)));
    }

    private static String quote(String value) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
    }
}
