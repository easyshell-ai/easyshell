package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Detects the same tool call repeating across a whole user turn, not only adjacent calls. */
public final class RepeatedToolCallGuard {
    static final String STOPPED_MESSAGE = "The user stopped the repeated tool call.";

    record Decision(boolean stop, String message, String waitKind, String waitRef) {
        Decision(boolean stop, String message) { this(stop, message, null, null); }
        boolean suspended() { return waitKind != null && waitRef != null; }
    }

    private final int threshold;
    private final Set<String> whitelist;
    private final Map<String, Integer> counts = new HashMap<>();
    private final Set<String> prompted = new HashSet<>();
    private final ObjectMapper json = new ObjectMapper();

    public RepeatedToolCallGuard(int threshold, Set<String> whitelist) {
        this.threshold = threshold;
        this.whitelist = whitelist == null ? Set.of() : Set.copyOf(whitelist);
    }

    void restore(Map<String,Integer> savedCounts, java.util.Collection<String> savedPrompted) {
        counts.clear();
        if (savedCounts != null) counts.putAll(savedCounts);
        prompted.clear();
        if (savedPrompted != null) prompted.addAll(savedPrompted);
    }

    Map<String,Integer> counts() { return new LinkedHashMap<>(counts); }
    java.util.List<String> prompted() { return List.copyOf(prompted); }

    Decision check(String toolName, String arguments, AiToolContext context,
                   AiChatQuestionService questions) {
        return check(toolName, arguments, context, questions, false);
    }

    Decision check(String toolName, String arguments, AiToolContext context,
                   AiChatQuestionService questions, boolean allowSuspension) {
        if (threshold <= 0 || toolName == null || whitelist.contains(toolName)) return new Decision(false, null);
        String key = toolName + ":" + normalize(arguments);
        int count = counts.merge(key, 1, Integer::sum);
        if (count < threshold || prompted.contains(key)) return new Decision(false, null);
        prompted.add(key);
        String answer = questions == null ? null : questions.ask(context,
                "The AI has called `" + toolName + "` " + count + " times with the same arguments. It may be stuck in a loop. Continue or stop?",
                List.of("Continue", "Stop"), false, false, false, null);
        if (answer != null && questions != null && questions.isWaitingResult("askUser", answer)) {
            String waitRef = questions.waitingQuestionId(context, "askUser", answer);
            if (allowSuspension && waitRef != null)
                return new Decision(false, null, "REPEATED_CALL", waitRef);
            return new Decision(true, "The confirmation for the repeated tool call is unavailable. This turn has stopped.");
        }
        if (answer != null && choseStop(answer)) {
            return new Decision(true, STOPPED_MESSAGE);
        }
        if (answer == null || answer.contains("TIMEOUT") || answer.contains("CANCELLED")) {
            return new Decision(true, "No answer was received for the repeated tool call. This turn has stopped.");
        }
        return new Decision(false, null);
    }

    // Unresolved questions from older sessions can still contain the previous labels.
    static boolean choseContinue(String answer) {
        return answer != null && (answer.contains("\"Continue\"") || answer.contains("继续")) && !choseStop(answer);
    }

    private static boolean choseStop(String answer) {
        return answer.contains("\"Stop\"") || answer.contains("停止");
    }

    private String normalize(String arguments) {
        if (arguments == null || arguments.isBlank()) return "";
        try {
            return canonical(json.readTree(arguments)).toString();
        } catch (Exception ignored) {
            return arguments.trim();
        }
    }

    private JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), canonical(entry.getValue())));
            ObjectNode result = json.createObjectNode();
            sorted.forEach(result::set);
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = json.createArrayNode();
            node.forEach(item -> result.add(canonical(item)));
            return result;
        }
        return node;
    }
}
