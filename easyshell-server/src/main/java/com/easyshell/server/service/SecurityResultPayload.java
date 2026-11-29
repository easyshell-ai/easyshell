package com.easyshell.server.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Validates and sanitizes the optional H-2 result payload independently from job output.
 *
 * <p>The payload is a small closed schema at schemaVersion 1. Invalid, ambiguous or
 * oversized payloads become {@code null}; the execution result itself is still recorded.
 * Serialization is canonical so the persisted value never contains hostile raw text that
 * failed to parse or duplicate keys that different parsers could resolve differently.</p>
 */
public final class SecurityResultPayload {

    public static final int MAX_PAYLOAD_BYTES = 64 * 1024;
    public static final int MAX_SUMMARY_CODE_POINTS = 2000;
    public static final int MAX_EVIDENCE_DEPTH = 64;

    private static final String MASK = "***";
    private static final Set<String> FIELDS = Set.of(
            "schemaVersion", "resultCode", "result", "summary", "evidence");
    private static final Map<Integer, String> RESULTS = Map.of(
            0, "ISSUE_PRESENT",
            1, "ISSUE_NOT_FOUND",
            2, "INCONCLUSIVE");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private SecurityResultPayload() {
    }

    /** @return canonical bounded JSON, or null when the payload must be stored as absent. */
    public static String sanitize(String raw, SensitiveDataFilter filter) {
        if (raw == null || raw.isBlank() || filter == null
                || raw.length() > MAX_PAYLOAD_BYTES
                || raw.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(raw);
            if (root == null || !root.isObject()) return null;
            Iterator<String> names = root.fieldNames();
            while (names.hasNext()) {
                if (!FIELDS.contains(names.next())) return null;
            }
            JsonNode version = root.get("schemaVersion");
            JsonNode code = root.get("resultCode");
            JsonNode result = root.get("result");
            JsonNode summary = root.get("summary");
            JsonNode evidence = root.get("evidence");
            if (version == null || !version.isIntegralNumber() || !version.canConvertToInt()
                    || version.asInt() != 1
                    || code == null || !code.isIntegralNumber() || !code.canConvertToInt()
                    || !RESULTS.containsKey(code.asInt())
                    || result == null || !result.isTextual()
                    || !RESULTS.get(code.asInt()).equals(result.asText())
                    || summary == null || !summary.isTextual()
                    || evidence == null || !evidence.isObject()) {
                return null;
            }
            String safeSummary = filter.filter(summary.asText());
            if (safeSummary == null
                    || safeSummary.codePointCount(0, safeSummary.length()) > MAX_SUMMARY_CODE_POINTS) {
                return null;
            }
            JsonNode safeEvidence = sanitizeEvidence(evidence, filter, 0);
            ObjectNode canonical = JSON.createObjectNode();
            canonical.put("schemaVersion", 1);
            canonical.put("resultCode", code.asInt());
            canonical.put("result", result.asText());
            canonical.put("summary", safeSummary);
            canonical.set("evidence", safeEvidence);
            byte[] encoded = JSON.writeValueAsBytes(canonical);
            return encoded.length > MAX_PAYLOAD_BYTES ? null : new String(encoded, StandardCharsets.UTF_8);
        } catch (Exception invalid) {
            return null;
        }
    }

    /**
     * Field-level masking only. The whole JSON payload is never passed to
     * {@link SensitiveDataFilter#filter(String)} because that would fail closed to
     * {@code ***} for any payload the filter does not fully parse as JSON.
     */
    private static JsonNode sanitizeEvidence(JsonNode node, SensitiveDataFilter filter, int depth) {
        if (depth > MAX_EVIDENCE_DEPTH) throw new InvalidPayload();
        if (node.isObject()) {
            ObjectNode out = JSON.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String name = field.getKey();
                if (filter.isSensitiveField(name)) {
                    Object value = field.getValue().isValueNode()
                            ? field.getValue().asText() : field.getValue().toString();
                    Object masked = filter.filterField(name, value);
                    out.set(name, JSON.valueToTree(masked == null ? MASK : masked));
                } else {
                    out.set(name, sanitizeEvidence(field.getValue(), filter, depth + 1));
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = JSON.createArrayNode();
            for (JsonNode item : node) out.add(sanitizeEvidence(item, filter, depth + 1));
            return out;
        }
        if (node.isTextual()) {
            String filtered = filter.filter(node.asText());
            return TextNode.valueOf(filtered == null ? "" : filtered);
        }
        return node.deepCopy();
    }

    private static final class InvalidPayload extends RuntimeException {
        private InvalidPayload() {
            super(null, null, false, false);
        }
    }
}
