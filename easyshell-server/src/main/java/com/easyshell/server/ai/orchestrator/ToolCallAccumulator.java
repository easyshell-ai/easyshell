package com.easyshell.server.ai.orchestrator;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.FinishReasonCategory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ToolCallAccumulator {

    private static final ObjectMapper ARGUMENTS = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Map<String, PartialToolCall> partials = new LinkedHashMap<>();
    private boolean invalid;

    /** A late finish or a metadata-only chunk can invalidate previously assembled calls. */
    void observeFinish(FinishReasonCategory category) {
        switch (category) {
            case TRUNCATED, FILTERED, OTHER -> invalid = true;
            case UNSPECIFIED, COMPLETED, TOOL_CALL -> { }
        }
    }

    public void accumulate(List<AssistantMessage.ToolCall> toolCalls) {
        if (toolCalls == null) return;
        for (AssistantMessage.ToolCall tc : toolCalls) {
            String id = tc.id();
            if (id == null || id.isBlank()) {
                if (tc.name() != null && !tc.name().isBlank()
                        || tc.arguments() != null && !tc.arguments().isBlank()) invalid = true;
                continue;
            }
            var partial = partials.computeIfAbsent(id, PartialToolCall::new);
            if (tc.type() != null && !tc.type().isBlank()) {
                if (partial.type != null && !partial.type.equals(tc.type())) invalid = true;
                partial.type = tc.type();
            }
            if (tc.name() != null && !tc.name().isBlank()) {
                if (partial.name != null && !partial.name.equals(tc.name())) invalid = true;
                partial.name = tc.name();
            }
            if (tc.arguments() != null) {
                partial.arguments.append(tc.arguments());
            }
        }
    }

    public List<AssistantMessage.ToolCall> getCompleted() {
        List<AssistantMessage.ToolCall> result = new ArrayList<>();
        for (PartialToolCall p : partials.values()) {
            if (p.name != null && !p.name.isBlank()) {
                result.add(new AssistantMessage.ToolCall(
                        p.id, p.type, p.name, p.arguments.toString()));
            }
        }
        return result;
    }

    List<String> names() {
        return partials.values().stream().filter(p -> p.name != null).map(p -> p.name).toList();
    }

    record Batch(List<AssistantMessage.ToolCall> calls, boolean invalid) {}

    Batch finish() {
        var calls = getCompleted();
        if (!invalid && calls.size() == partials.size() && calls.stream().allMatch(ToolCallAccumulator::validArguments)) {
            return new Batch(List.copyOf(calls), false);
        }
        // Keep provider call/result pairs without replaying invalid arguments.
        return new Batch(calls.stream().map(call ->
                new AssistantMessage.ToolCall(call.id(), call.type(), call.name(), "{}")).toList(), true);
    }

    /** Validate only the final assembled objects, before any sibling can run. */
    private static boolean validArguments(AssistantMessage.ToolCall call) {
        try {
            return ARGUMENTS.readTree(call.arguments()).isObject();
        } catch (JsonProcessingException malformed) {
            return false;
        }
    }

    public void reset() {
        partials.clear();
        invalid = false;
    }

    private static class PartialToolCall {
        final String id;
        String type;
        String name;
        final StringBuilder arguments = new StringBuilder();

        PartialToolCall(String id) {
            this.id = id;
        }
    }
}
