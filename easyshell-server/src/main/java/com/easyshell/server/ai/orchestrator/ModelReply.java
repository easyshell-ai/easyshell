package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.action.BusinessFormTools.Preparation;
import com.easyshell.server.ai.action.BusinessFormTools;
import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.ToolSnapshot;
import com.easyshell.server.ai.context.PlanToolPolicy;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.usage.ActualUsageRecorder;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** One provider attempt. Never carry partial arguments or progress across an empty retry. */
@RequiredArgsConstructor
final class ModelReply {
    final ToolSnapshot offered;
    private final boolean primary;
    private final boolean buffered;
    private final FluxSink<AgentEvent> sink;
    private final ToolCallAccumulator accumulator = new ToolCallAccumulator();
    private final StringBuilder text = new StringBuilder();
    private final Set<String> attempted = new LinkedHashSet<>();
    private final AtomicBoolean reasoningActive = new AtomicBoolean();
    private final AtomicBoolean invoked = new AtomicBoolean();
    private final AtomicBoolean providerFailed = new AtomicBoolean();
    private boolean actionable;
    private boolean form;

    void collect(TrackedModelStream stream, ActualUsageRecorder.Request evidence,
                 Supplier<Flux<ChatResponse>> invoke, boolean background, Consumer<ChatResponse> consume) {
        var chunks = stream.stream(() -> {
            // Count synchronous failures, but only after usage and run admission.
            invoked.set(true);
            return invoke.get();
        }, evidence);
        if (background) chunks = TrackedModelStream.boundOperationsModelStream(chunks,
                ChatModelFactory.OPERATIONS_MODEL_IDLE_TIMEOUT, ChatModelFactory.OPERATIONS_MODEL_DEADLINE);
        // Downstream access checks and evidence storage failures cannot authorize a factual fallback.
        chunks.doOnError(error -> providerFailed.set(!(error instanceof TrackedModelStream.RecordingFailure)))
                .doOnNext(consume).doOnTerminate(this::finishProgress).blockLast();
    }

    boolean invoked() { return invoked.get(); }
    boolean providerFailed() { return providerFailed.get(); }

    void accept(ChatResponse chunk, ChatOptions options, InferenceHistory inference, OrchestrationRun run) {
        accumulator.observe(chunk, options);
        AssistantMessage output = TrackedModelStream.actionableOutput(chunk);
        if (output == null) return;
        inference.accept(output);
        progress(output);
        if (output.getText() != null && !output.getText().isEmpty()) {
            if (buffered) {
                text.append(output.getText());
            } else {
                if (!run.accept(() -> {
                    text.append(output.getText());
                    run.append(output.getText());
                })) return;
                sink.next(AgentEvent.content(output.getText()));
            }
        }
        if (output.hasToolCalls()) {
            if (primary) {
                for (var call : output.getToolCalls()) attempted.add(Objects.toString(call.name(), ""));
            }
            accumulator.accumulate(output.getToolCalls());
        }
    }

    private void progress(AssistantMessage output) {
        if (org.springframework.util.StringUtils.hasText(output.getText()) || output.hasToolCalls()) {
            actionable = true;
            finishProgress();
        } else if (!actionable && output.getReasoning().stream()
                .anyMatch(part -> org.springframework.util.StringUtils.hasText(part.text()))
                && reasoningActive.compareAndSet(false, true)) {
            sink.next(AgentEvent.modelReasoning(true));
        }
    }

    void finishProgress() {
        if (reasoningActive.compareAndSet(true, false) && !sink.isCancelled()) sink.next(AgentEvent.modelReasoning(false));
    }

    /** Even unoffered names and invalid call IDs count when deciding whether to expose text. */
    boolean ready(boolean suppressWithTools) {
        if (!attempted.isEmpty()) {
            if (suppressWithTools) text.setLength(0);
            form = attempted.stream().map(offered.dispatch()::get).anyMatch(Preparation.class::isInstance);
        }
        return form || !text.toString().isBlank() || !accumulator.names().isEmpty();
    }

    String text() { return text.toString(); }
    boolean buffered() { return buffered; }
    boolean form() { return form; }
    List<String> names() { return accumulator.names(); }
    ToolCallAccumulator.Batch finish() { return accumulator.finish(); }

    Map<String, ToolCallback> dispatch(boolean invalid) {
        if (invalid) return Map.of();
        if (!mixedFormBatch(attempted, form)) return offered.dispatch();
        // A mixed form batch cannot execute, but a bound PLAN contract still reports its minimum mode.
        var dispatch = new LinkedHashMap<>(offered.dispatch());
        dispatch.values().removeIf(callback -> !(callback instanceof CapabilityRegistry.Denial));
        return dispatch;
    }

    private static boolean mixedFormBatch(Set<String> attempted, boolean offeredFormCalled) {
        if (attempted.stream().anyMatch(PlanToolPolicy::retired)) return true;
        if (attempted.stream().noneMatch(BusinessFormTools::isForm)) return false;
        // Discovery plus a guess at an unoffered form must still be able to stage the next snapshot.
        return attempted.stream().anyMatch(name -> !name.isEmpty() && !BusinessFormTools.isForm(name)
                && (offeredFormCalled || !Set.of("toolCatalog", "manageTools").contains(name)));
    }
}
