package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.service.CopilotResponsesChatModel;
import com.easyshell.server.ai.usage.ActualUsageRecorder;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TrackedModelStreamTest {
    private OrchestratorEngine engine(ActualUsageRecorder recorder) throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> mock(type)).toArray());
        engine.setActualUsageRecorder(recorder);
        return engine;
    }

    private ChatResponse chunk(int input, int output, Object nativeUsage) {
        var response = mock(ChatResponse.class, RETURNS_DEEP_STUBS);
        Usage usage = mock(Usage.class);
        when(usage.getPromptTokens()).thenReturn(input);
        when(usage.getCompletionTokens()).thenReturn(output);
        when(usage.getTotalTokens()).thenReturn(input + output);
        when(usage.getNativeUsage()).thenReturn(nativeUsage);
        when(response.getMetadata().getUsage()).thenReturn(usage);
        return response;
    }

    @Test void lastCumulativeUsageIsRecordedOnceWithStableIdentity() throws Exception {
        var recorder = mock(ActualUsageRecorder.class);
        var engine = engine(recorder);
        var model = mock(ChatModel.class);
        var first = chunk(4, 2, Map.of("native", true));
        var last = chunk(4, 5, Map.of("native", true));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(first, last));
        engine.trackedModelStream(model, new Prompt("task"), "session", "expert", "provider", "model").blockLast();
        var observations = ArgumentCaptor.forClass(ActualUsageRecorder.Observation.class);
        verify(recorder, times(2)).record(observations.capture());
        var start = observations.getAllValues().get(0);
        var end = observations.getAllValues().get(1);
        assertThat(start.outcome()).isEqualTo(ActualUsageRecorder.Outcome.RUNNING);
        assertThat(end.outcome()).isEqualTo(ActualUsageRecorder.Outcome.REPORTED);
        assertThat(end.inputTokens()).isEqualTo(4L);
        assertThat(end.outputTokens()).isEqualTo(5L);
        assertThat(end.invocationId()).startsWith("chat:").isEqualTo(start.invocationId());
        assertThat(end.startedAt()).isEqualTo(start.startedAt());
        assertThat(end.sessionId()).isEqualTo("session");
        assertThat(end.agentIdentityId()).isEqualTo("expert");
    }

    @Test void copilotReportsExplicitZeroButLeavesPartialUsageUnknown() throws Exception {
        var recorder = mock(ActualUsageRecorder.class);
        var engine = engine(recorder);
        var reports = new ArrayDeque<>(List.of(
                "{\"input_tokens\":0,\"output_tokens\":0,\"total_tokens\":0}",
                "{\"input_tokens\":5}"));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/responses", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = """
                        data: {"type":"response.output_text.delta","delta":"answer"}

                        data: {"type":"response.completed","response":{"usage":%s}}

                        """.formatted(reports.remove()).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var model = new CopilotResponsesChatModel("http://127.0.0.1:" + server.getAddress().getPort(),
                    "test-token", "test-model");
            for (int i = 0; i < 2; i++) {
                var text = engine.trackedModelStream(model, new Prompt("task"), "session", "expert",
                                "github-copilot", "test-model")
                        .map(chunk -> chunk.getResult().getOutput().getText()).collectList().block();
                assertThat(text).containsExactly("answer", "");
            }
        } finally {
            server.stop(0);
        }
        var observations = ArgumentCaptor.forClass(ActualUsageRecorder.Observation.class);
        verify(recorder, times(4)).record(observations.capture());
        var zero = observations.getAllValues().get(1);
        assertThat(zero.outcome()).isEqualTo(ActualUsageRecorder.Outcome.REPORTED);
        assertThat(zero.inputTokens()).isZero();
        assertThat(zero.outputTokens()).isZero();
        var partial = observations.getAllValues().get(3);
        assertThat(partial.outcome()).isEqualTo(ActualUsageRecorder.Outcome.UNKNOWN);
        assertThat(partial.inputTokens()).isNull();
        assertThat(partial.outputTokens()).isNull();
    }

    @Test void emptyNativeUsageAndTransportFailureRemainUnknown() throws Exception {
        var recorder = mock(ActualUsageRecorder.class);
        var engine = engine(recorder);
        var model = mock(ChatModel.class);
        var emptyUsage = chunk(0, 0, Map.of());
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(emptyUsage));
        engine.trackedModelStream(model, new Prompt("task"), "session", "expert", null, null).blockLast();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.error(new IllegalStateException("transport")));
        assertThatThrownBy(() -> engine.trackedModelStream(model, new Prompt("task"), "session", "expert", null, null).blockLast());
        verify(recorder, times(2)).record(argThat(o -> o.outcome() == ActualUsageRecorder.Outcome.UNKNOWN
                && o.inputTokens() == null && o.outputTokens() == null));
    }

    @Test void storageFailurePropagatesAndAdmissionFailurePreventsDispatch() throws Exception {
        var recorder = mock(ActualUsageRecorder.class);
        var engine = engine(recorder);
        var model = mock(ChatModel.class);
        doThrow(new IllegalStateException("storage")).when(recorder).record(any());
        assertThatThrownBy(() -> engine.trackedModelStream(model, new Prompt("task"), "session", "expert", null, null).blockLast())
                .hasMessage("REQUEST_EVIDENCE_UNAVAILABLE").hasRootCauseMessage("storage");
        verifyNoInteractions(model);
        reset(recorder);
        var reportedUsage = chunk(1, 2, Map.of("native", true));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(reportedUsage));
        doThrow(new IllegalStateException("terminal storage")).when(recorder)
                .record(argThat(o -> o.outcome() == ActualUsageRecorder.Outcome.REPORTED));
        assertThatThrownBy(() -> engine.trackedModelStream(model, new Prompt("task"), "session", "expert", null, null).blockLast())
                .hasMessage("REQUEST_EVIDENCE_UNAVAILABLE").hasRootCauseMessage("terminal storage");
        verify(model).stream(any(Prompt.class));
    }

    @Test void cancellationRecordsUnknownAndDoesNotReuseInvocationForNextRequest() throws Exception {
        var recorder = mock(ActualUsageRecorder.class);
        var engine = engine(recorder);
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.never());
        var subscription = engine.trackedModelStream(model, new Prompt("task"), "session", "expert", null, null).subscribe();
        subscription.dispose();
        var next = engine.trackedModelStream(model, new Prompt("task"), "session", "expert", null, null).subscribe();
        next.dispose();
        var observations = ArgumentCaptor.forClass(ActualUsageRecorder.Observation.class);
        verify(recorder, times(4)).record(observations.capture());
        assertThat(observations.getAllValues().get(1).outcome()).isEqualTo(ActualUsageRecorder.Outcome.UNKNOWN);
        assertThat(observations.getAllValues().get(0).invocationId())
                .isNotEqualTo(observations.getAllValues().get(2).invocationId());
    }
}
