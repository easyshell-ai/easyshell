package com.easyshell.server.websocket;

import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.lang.reflect.Constructor;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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

    @ParameterizedTest
    @CsvSource({"0,0", "23,23", "-1,-1", "2147483647,2147483647", "-2147483648,-2147483648"})
    void exitCodePreservesJsonIntegers(String input, int expected) throws Exception {
        String fields = resultFieldsWithExitCode(input);
        JobSendLedger ledger = mock(JobSendLedger.class);
        handleResult(ledger, websocketResult(fields));

        assertThat(captureResult(ledger).getExitCode()).isEqualTo(expected);
        assertThat(new ObjectMapper().readValue("{" + fields + "}", JobResultRequest.class).getExitCode()).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"null", "\"0\"", "\"junk\"", "false", "true", "[]", "{}",
            "0.0", "0.9", "0e0", "2147483648", "-2147483649", "4294967296", "18446744073709551616"})
    void malformedOrMissingExitCodeCannotBecomeSuccess(String input) throws Exception {
        String fields = resultFieldsWithExitCode(input);
        JobSendLedger ledger = mock(JobSendLedger.class);
        handleResult(ledger, websocketResult(fields));

        var result = captureResult(ledger);
        assertThat(result.getStatus()).isEqualTo(2);
        assertThat(result.getExitCode()).isNull();
        assertThat(new ObjectMapper().readValue("{" + fields + "}", JobResultRequest.class).getExitCode()).isNull();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"\"2\"", "2.0", "2.9"})
    void malformedOrMissingStatusCannotBecomeSuccess(String input) throws Exception {
        String fields = "\"jobId\":\"job-1\",\"exitCode\":0" + (input == null ? "" : ",\"status\":" + input);
        JobSendLedger ledger = mock(JobSendLedger.class);
        handleResult(ledger, websocketResult(fields));

        assertThat(captureResult(ledger).getStatus()).isNull();
        assertThat(new ObjectMapper().readValue("{" + fields + "}", JobResultRequest.class).getStatus()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0,\"exitCode\":0", "\"0\",\"exitCode\":0", "0} {}"})
    void ambiguousWebSocketResultsDoNotReachTheLedger(String input) {
        JobSendLedger ledger = mock(JobSendLedger.class);
        var handler = new AgentWebSocketHandler(mock(TaskService.class), mock(JobRepository.class),
                mock(JdbcTemplate.class));
        var fence = mock(AgentConnectionFence.class);
        handler.setSendProtocol(fence, ledger);
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getAttributes()).thenReturn(Map.of(WebSocketAuthInterceptor.ATTR_AGENT_ID, "host"));

        handler.handleTextMessage(session, new TextMessage(websocketResult(resultFieldsWithExitCode(input))));

        verify(fence).afterRelease(any(Runnable.class));
        verifyNoInteractions(ledger);
    }

    private static String resultFieldsWithExitCode(String value) {
        return "\"jobId\":\"job-1\",\"status\":2" + (value == null ? "" : ",\"exitCode\":" + value);
    }

    private static String websocketResult(String fields) {
        return "{\"type\":\"result\"," + fields + "}";
    }

    private static JobResultRequest captureResult(JobSendLedger ledger) {
        ArgumentCaptor<JobResultRequest> captor = ArgumentCaptor.forClass(JobResultRequest.class);
        verify(ledger).result(captor.capture(), eq("host"), eq(3L), eq("c1"));
        return captor.getValue();
    }

    private static void handleResult(JobSendLedger ledger, String frame) throws Exception {
        var handler = new AgentWebSocketHandler(mock(TaskService.class), mock(JobRepository.class),
                mock(JdbcTemplate.class));
        handler.setSendProtocol(mock(AgentConnectionFence.class), ledger);
        WebSocketSession session = mock(WebSocketSession.class);
        registerConnection(handler, session, "c1", 3L);
        ReflectionTestUtils.invokeMethod(handler, "processMessage", session, new TextMessage(frame), "host");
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
