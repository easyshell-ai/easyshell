package com.easyshell.server.ai.team.execution;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;

/** Exact JSON objects only: no fences, coercion, duplicate fields, trailing JSON or text routing. */
public final class TeamCoordinatorDecisionParser {
    private final ObjectMapper json = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());

    public ParsedDecision parse(String text) {
        if (text == null || text.length() > MAX_DECISION_BYTES
                || text.getBytes(StandardCharsets.UTF_8).length > MAX_DECISION_BYTES) throw invalid();
        try (var parser = json.createParser(text)) {
            JsonNode node = json.readTree(parser);
            if (node == null || !node.isObject() || parser.nextToken() != null) throw invalid();
            String type = string(node, "type");
            Decision decision;
            if ("DIRECT".equals(type)) {
                exact(node, Set.of("type", "answer")); decision = new Direct(string(node, "answer"));
            } else if ("CONSULT".equals(type)) {
                exact(node, Set.of("type", "resourceQuestion", "safetyQuestion"));
                decision = new Consult(string(node, "resourceQuestion"), string(node, "safetyQuestion"));
            } else throw invalid();
            return new ParsedDecision(decision, digest(decision));
        } catch (Exception e) { throw invalid(); }
    }

    /** Fixed field order/version; no trim, Unicode normalization or mutable mapper configuration. */
    public String digest(Decision decision) {
        try {
            List<String> canonical = decision instanceof Direct d ? List.of("1", "DIRECT", d.answer())
                    : List.of("1", "CONSULT", ((Consult) decision).resourceQuestion(), ((Consult) decision).safetyQuestion());
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(canonical)));
        } catch (Exception e) { throw invalid(); }
    }
    private static String string(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual()) throw invalid();
        return value.textValue();
    }
    private static void exact(JsonNode node, Set<String> keys) {
        Set<String> actual = new HashSet<>(); node.fieldNames().forEachRemaining(actual::add);
        if (!actual.equals(keys)) throw invalid();
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("INVALID_COORDINATOR_DECISION"); }
}
