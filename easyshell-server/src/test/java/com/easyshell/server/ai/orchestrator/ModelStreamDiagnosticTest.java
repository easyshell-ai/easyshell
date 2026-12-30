package com.easyshell.server.ai.orchestrator;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.easyshell.server.ai.usage.ActualUsageRecorder;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ModelStreamDiagnosticTest {
    private Generation generation(String text, String reasoning, String finish) {
        var message = AssistantMessage.builder().content(text);
        if (!reasoning.isEmpty()) message.reasoning(ReasoningPart.of(reasoning));
        return new Generation(message.build(), ChatGenerationMetadata.builder().finishReason(finish).build());
    }

    @Test void reasoningLimitKeepsReportedUsageAndNeverLogsPayload() throws Exception {
        var recorder = mock(ActualUsageRecorder.class);
        var model = mock(ChatModel.class);
        var response = new ChatResponse(List.of(generation("", "private-reasoning-marker", "length")),
                ChatResponseMetadata.builder().usage(new DefaultUsage(7405, 1024, 8429, Map.of("native", true))).build());
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(response));
        Logger logger = (Logger) LoggerFactory.getLogger(TrackedModelStream.class);
        var logs = new ListAppender<ILoggingEvent>(); logs.start(); logger.addAppender(logs);
        try {
            assertThatThrownBy(() -> new TrackedModelStream(recorder, "session", "security", "openai", "step-5-preview")
                    .stream(() -> model.stream(new Prompt("private-prompt-marker")), null).blockLast())
                    .isInstanceOf(TrackedModelStream.ReasoningOutputLimitException.class);
            verify(recorder).record(argThat(o -> o.outcome() == ActualUsageRecorder.Outcome.REPORTED
                    && o.inputTokens() == 7405 && o.outputTokens() == 1024));
            verify(recorder, times(2)).record(any());
            verify(model, times(1)).stream(any(Prompt.class));
            assertThat(logs.list).hasSize(1).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).contains("finish=[length]", "reasoningChunks=1", "step-5-preview")
                        .doesNotContain("private-reasoning-marker", "private-prompt-marker");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally { logger.detachAppender(logs); logs.stop(); }
    }

    @Test void otherGenerationOutputIsConsumedInsteadOfTreatedAsEmpty() {
        var response = new ChatResponse(List.of(
                generation("", "", "stop"), generation("private-answer-marker", "", "stop")));
        assertThat(TrackedModelStream.actionableOutput(response).getText()).isEqualTo("private-answer-marker");
    }

    @Test void lengthWithoutReasoningDoesNotInventReasoningExhaustion() {
        var diagnostic = new TrackedModelStream.StreamDiagnostic();
        diagnostic.accept(new ChatResponse(List.of(generation("", "", "length"))));
        assertThat(diagnostic.reasoningOnlyLength()).isFalse();
        diagnostic.accept(new ChatResponse(List.of(generation("answer", "private-reasoning", "length"))));
        assertThat(diagnostic.reasoningOnlyLength()).isFalse();
    }

    @Test void wrappedKnownFailuresAreRecognizedButArbitraryErrorsAreNotExposed() {
        var known = new TrackedModelStream.ReasoningOutputLimitException();
        assertThat(TrackedModelStream.modelFailure(new RuntimeException(new RuntimeException(known))))
                .isEqualTo(AgentEvent.Failure.MODEL_REASONING_OUTPUT_LIMIT);
        assertThat(TrackedModelStream.modelFailure(new RuntimeException("private-error")))
                .isEqualTo(AgentEvent.Failure.MODEL_REQUEST_FAILED);
    }

    @Test void onlyTypedDeadlinesIndicateATimeoutRegardlessOfProviderWording() {
        var timeout = new java.net.SocketTimeoutException("cancelled");
        assertThat(TrackedModelStream.modelFailure(new RuntimeException("Stream failed", timeout)))
                .isEqualTo(AgentEvent.Failure.MODEL_STREAM_TIMEOUT);
        assertThat(TrackedModelStream.modelFailure(new java.io.InterruptedIOException("timeout")))
                .isEqualTo(AgentEvent.Failure.MODEL_REQUEST_FAILED);
    }

    @Test void operationsStreamsHaveSeparateIdleAndTotalDeadlines() {
        var source = Flux.just("reasoning fragment").concatWith(Flux.never());
        var fragments = new java.util.ArrayList<String>();
        assertThatThrownBy(() -> TrackedModelStream.boundOperationsModelStream(source,
                        java.time.Duration.ofSeconds(1), java.time.Duration.ofMillis(25))
                .doOnNext(fragments::add).blockLast(java.time.Duration.ofSeconds(3)))
                .hasRootCauseMessage("Operations model deadline");
        assertThat(fragments).containsExactly("reasoning fragment");
        assertThatThrownBy(() -> TrackedModelStream.boundOperationsModelStream(Flux.<String>never(),
                        java.time.Duration.ofMillis(25), java.time.Duration.ofSeconds(1))
                .blockLast(java.time.Duration.ofSeconds(3)))
                .hasRootCauseInstanceOf(java.util.concurrent.TimeoutException.class)
                .hasMessageNotContaining("Operations model deadline");
        assertThat(TrackedModelStream.boundOperationsModelStream(Flux.just("answer"),
                java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(2))
                .blockLast(java.time.Duration.ofSeconds(3))).isEqualTo("answer");
    }

    @Test void successfulTextProducesNoEmptyDiagnostic() throws Exception {
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(generation("answer", "", "stop")))));
        Logger logger = (Logger) LoggerFactory.getLogger(TrackedModelStream.class);
        var logs = new ListAppender<ILoggingEvent>(); logs.start(); logger.addAppender(logs);
        try {
            new TrackedModelStream(mock(ActualUsageRecorder.class), "session", "expert", "openai", "model")
                    .stream(() -> model.stream(new Prompt("task")), null).blockLast();
            assertThat(logs.list).isEmpty();
        } finally { logger.detachAppender(logs); logs.stop(); }
    }
}
