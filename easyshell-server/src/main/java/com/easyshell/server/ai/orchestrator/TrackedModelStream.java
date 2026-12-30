package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.service.ModelCapabilities;
import com.easyshell.server.ai.usage.ActualUsageRecorder.Observation;
import com.easyshell.server.ai.usage.ActualUsageRecorder.Outcome;
import com.easyshell.server.ai.usage.ActualUsageRecorder;
import com.easyshell.server.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Each subscription admits exactly one provider invocation and owns its terminal evidence. */
@Slf4j
record TrackedModelStream(ActualUsageRecorder recorder, String sessionId, String agentId,
                          String provider, String modelName) {
    Flux<ChatResponse> stream(Supplier<Flux<ChatResponse>> invoke, ActualUsageRecorder.Request evidence) {
        return Flux.defer(() -> {
            var diagnostic = new StreamDiagnostic();
            var source = recorder == null ? runStream(invoke) : Flux.defer(() -> new Invocation().record(invoke, evidence));
            return source.doOnNext(diagnostic::accept)
                    .concatWith(Flux.defer(() -> {
                        if (diagnostic.reasoningOnlyLength()) return Flux.error(new ReasoningOutputLimitException());
                        return Flux.empty();
                    }))
                    .doFinally(signal -> {
                        if (diagnostic.firstTextChunks == 0 && diagnostic.firstToolFragments == 0) {
                            log.warn("{}; terminal={}; sessionId={}; provider={}; model={}", diagnostic.summary(),
                                    signal.name(), safeDiagnosticIdentifier(sessionId), safeDiagnosticIdentifier(provider), safeDiagnosticIdentifier(modelName));
                        }
                    });
        });
    }

    static final class RecordingFailure extends RuntimeException {
        RecordingFailure(OrchestrationRun lifetime, RuntimeException cause) {
            super("REQUEST_EVIDENCE_UNAVAILABLE", cause);
            if (lifetime != null) lifetime.fail();
        }
    }

    private final class Invocation {
        private final String id = "chat:" + UUID.randomUUID();
        private final java.time.Instant started = java.time.Instant.now();
        private final OrchestrationRun lifetime = OrchestrationRun.current();
        private final AtomicReference<Usage> latest = new AtomicReference<>();
        private final AtomicBoolean terminal = new AtomicBoolean();
        private final AtomicBoolean entered = new AtomicBoolean();
        private final AtomicBoolean received = new AtomicBoolean();

        Flux<ChatResponse> record(Supplier<Flux<ChatResponse>> invoke, ActualUsageRecorder.Request evidence) {
            var running = observation(Outcome.RUNNING, null, null);
            try {
                if (evidence == null) recorder.record(running);
                else recorder.admit(running, evidence);
            } catch (RuntimeException storageFailure) {
                throw new RecordingFailure(lifetime, storageFailure);
            }
            long callStarted = System.currentTimeMillis();
            return runStream(() -> {
                entered.set(true);
                return invoke.get();
            }).doOnNext(chunk -> {
                if (evidence != null && received.compareAndSet(false, true)) {
                    try {
                        recorder.received(id);
                    } catch (RuntimeException storageFailure) {
                        throw new RecordingFailure(lifetime, storageFailure);
                    }
                }
                var usage = chunk.getMetadata() == null ? null : chunk.getMetadata().getUsage();
                if (usage != null && usage.getNativeUsage() != null) latest.set(usage);
            }).doOnComplete(() -> settle(true))
                    .doOnError(error -> settle(false))
                    .doOnCancel(() -> settle(false))
                    .doFinally(signal -> {
                        if (lifetime != null) lifetime.addModelTime(System.currentTimeMillis() - callStarted);
                    });
        }

        private void settle(boolean completed) {
            if (!terminal.compareAndSet(false, true)) return;
            try {
                recorder.record(result(completed));
            } catch (RuntimeException storageFailure) {
                throw new RecordingFailure(lifetime, storageFailure);
            }
        }

        private Observation observation(Outcome outcome, Long input, Long output) {
            return new Observation(id, sessionId, agentId, provider, modelName, started, outcome, input, output);
        }

        private Observation result(boolean completed) {
            if (!entered.get()) return observation(Outcome.NOT_SENT, null, null);
            var usage = latest.get();
            if (completed && (lifetime == null || !lifetime.isCancelled()) && usage != null) {
                Object nativeUsage = usage.getNativeUsage();
                boolean present = nativeUsage != null
                        && (!(nativeUsage instanceof Map<?, ?> map) || !map.isEmpty())
                        && (!(nativeUsage instanceof String text) || !text.isBlank());
                if (present && usage.getPromptTokens() != null && usage.getCompletionTokens() != null
                        && usage.getTotalTokens() != null) {
                    long in = usage.getPromptTokens().longValue();
                    long out = usage.getCompletionTokens().longValue();
                    long total = usage.getTotalTokens().longValue();
                    if (in >= 0 && out >= 0 && in <= Long.MAX_VALUE - out && in + out == total) {
                        return observation(Outcome.REPORTED, in, out);
                    }
                }
            }
            return observation(Outcome.UNKNOWN, null, null);
        }
    }

    /** Providers may return the usable candidate in a later generation; never discard it. */
    static AssistantMessage actionableOutput(ChatResponse chunk) {
        AssistantMessage fallback = null;
        for (var generation : chunk.getResults()) {
            var output = generation.getOutput();
            if (output == null) continue;
            if (fallback == null) fallback = output;
            if ((output.getText() != null && !output.getText().isBlank()) || output.hasToolCalls()) return output;
        }
        return fallback;
    }

    static <T> Flux<T> boundOperationsModelStream(Flux<T> stream, Duration idle, Duration total) {
        var deadline = reactor.core.publisher.Mono.delay(total)
                .flatMap(tick -> reactor.core.publisher.Mono.error(new TimeoutException("Operations model deadline")));
        return stream.timeout(idle).takeUntilOther(deadline);
    }

    static final class StreamDiagnostic {
        long chunks, generations, textChunks, toolFragments, reasoningChunks, firstTextChunks, firstToolFragments;
        boolean lengthFinish;
        String finish = "unknown";
        final java.util.Set<String> finishes = new java.util.LinkedHashSet<>();
        Integer inputTokens, outputTokens;

        void accept(ChatResponse chunk) {
            chunks++;
            var usage = chunk.getMetadata() == null ? null : chunk.getMetadata().getUsage();
            if (usage != null && usage.getNativeUsage() != null) {
                inputTokens = usage.getPromptTokens();
                outputTokens = usage.getCompletionTokens();
            }
            var first = chunk.getResult();
            if (first != null && first.getOutput() != null) {
                var output = first.getOutput();
                if (output.getText() != null && !output.getText().isBlank()) firstTextChunks++;
                firstToolFragments += output.getToolCalls().size();
            }
            for (var generation : chunk.getResults()) {
                generations++;
                String reason = generation.getMetadata().getFinishReason();
                if (reason != null && !reason.isBlank()) finish = switch (reason.toLowerCase(java.util.Locale.ROOT)) {
                    case "stop", "length", "tool_calls", "function_call", "content_filter" -> reason.toLowerCase(java.util.Locale.ROOT);
                    default -> "other";
                };
                if ("length".equals(finish)) lengthFinish = true;
                finishes.add(finish);
                var output = generation.getOutput();
                if (output == null) continue;
                if (output.getText() != null && !output.getText().isBlank()) textChunks++;
                toolFragments += output.getToolCalls().size();
                if (output.getReasoning().stream().anyMatch(part -> org.springframework.util.StringUtils.hasText(part.text()))) {
                    reasoningChunks++;
                }
            }
        }

        boolean reasoningOnlyLength() {
            return textChunks == 0 && toolFragments == 0 && reasoningChunks > 0 && lengthFinish;
        }

        String summary() {
            return "Empty model output: finish=" + finishes + ", lengthObserved=" + lengthFinish
                    + ", chunks=" + chunks + ", generations=" + generations + ", textChunks=" + textChunks
                    + ", toolFragments=" + toolFragments + ", reasoningChunks=" + reasoningChunks
                    + ", firstTextChunks=" + firstTextChunks + ", firstToolFragments=" + firstToolFragments
                    + ", inputTokens=" + inputTokens + ", outputTokens=" + outputTokens;
        }
    }

    static final class ReasoningOutputLimitException extends RuntimeException {
    }

    static final class UnconsumedGenerationException extends RuntimeException {
    }

    private static String safeDiagnosticIdentifier(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}") ? value : "unknown";
    }

    static AgentEvent.Failure modelFailure(Throwable error) {
        Throwable current = reactor.core.Exceptions.unwrap(error);
        var visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
        for (int depth = 0; current != null && depth < 16 && visited.add(current); depth++) {
            if (current instanceof ReasoningOutputLimitException) return AgentEvent.Failure.MODEL_REASONING_OUTPUT_LIMIT;
            if (current instanceof UnconsumedGenerationException) return AgentEvent.Failure.MODEL_UNCONSUMED_GENERATION;
            if (current instanceof TurnToolContext.OfferTooLarge) return AgentEvent.Failure.MODEL_TOOL_LIMIT_EXCEEDED;
            if (current instanceof ModelCapabilities.UnsupportedMedia) return AgentEvent.Failure.MODEL_MEDIA_UNSUPPORTED;
            if (current instanceof RequestWindow.Exceeded) return AgentEvent.Failure.MODEL_CONTEXT_WINDOW_EXCEEDED;
            if (current instanceof BusinessException business
                    && AgentEvent.Failure.ATTACHMENT_MATERIAL_UNAVAILABLE.name().equals(business.getErrorCode())) {
                return AgentEvent.Failure.ATTACHMENT_MATERIAL_UNAVAILABLE;
            }
            if (current instanceof TimeoutException || current instanceof java.net.SocketTimeoutException
                    || current instanceof java.net.http.HttpTimeoutException) return AgentEvent.Failure.MODEL_STREAM_TIMEOUT;
            current = current.getCause();
        }
        return AgentEvent.Failure.MODEL_REQUEST_FAILED;
    }

    private static Flux<ChatResponse> runStream(Supplier<Flux<ChatResponse>> source) {
        OrchestrationRun run = OrchestrationRun.current();
        return run == null ? Flux.defer(source::get) : run.bind(source);
    }
}
