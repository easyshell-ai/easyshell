package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Pure wire codec. The caller owns destination approval, authentication and transport. */
public final class ConnectorFormat {
    private ConnectorFormat() {}

    public record Mapping(String query, String topK, String cursor, String items, String id, String revision,
                          String title, String content, String score, String complete, String nextCursor,
                          Map<String, String> constants) {
        public Mapping {
            constants = constants == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(constants));
        }

        @Override public String toString() { return "Mapping[constantCount=" + constants.size() + "]"; }
    }

    public record Hit(String id, String revision, String title, String content, Double score, boolean complete) {
        @Override public String toString() { return "Hit[complete=" + complete + "]"; }
    }
    public record Page(List<Hit> items, String nextCursor, boolean truncated) {
        public Page {
            items = List.copyOf(items);
        }

        @Override public String toString() { return "Page[count=" + items.size() + ", truncated=" + truncated + "]"; }
    }

    private static final Mapping EMPTY = new Mapping(null, null, null, null, null, null, null, null,
            null, null, null, null);
    private static final int MAX_BYTES = 512 * 1024;
    private static final int MAX_CONTENT = 16_000;
    private static final Pattern KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,47}");
    private static final Pattern INDEX = Pattern.compile("\\[(?:0|[1-9][0-9]?)\\]");
    private static final Pattern RESERVED = Pattern.compile("(?i)__proto__|prototype|constructor|class");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)auth|bearer|cookie|credential|passw(?:or)?d|pwd|secret|token|key|signature|private|"
            + "^(?:sk[-_]|gh[pousr]_|github_pat_|akia|asia[0-9]|xox[baprs]-)|[a-z0-9_-]{32,}");
    private static final Pattern LABEL = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N} _-]{0,63}");
    private static final Pattern LINK = Pattern.compile(
            "(?i)(?:[a-z][a-z0-9+.-]{0,20}://|//|www\\.|\\b(?:https?|mailto|data|javascript):)\\S+");
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16)
                            .maxTokenCount(32_768).maxStringLength(65_536).maxNumberLength(64).maxNameLength(256).build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    public static String endpoint(String type, String endpoint, String datasetId) {
        boolean dify = dify(type);
        if (endpoint == null || endpoint.isBlank() || endpoint.length() > 2048 || !plain(endpoint)) {
            throw invalid("ENDPOINT");
        }
        if (!dify) {
            if (datasetId != null) throw invalid("DATASET");
            return endpoint;
        }
        if (datasetId == null || !datasetId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) throw invalid("DATASET");
        URI base;
        try {
            base = URI.create(endpoint);
        } catch (IllegalArgumentException malformed) {
            throw invalid("ENDPOINT");
        }
        if (!base.isAbsolute() || base.getHost() == null || base.getRawUserInfo() != null || base.getRawQuery() != null
                || base.getRawFragment() != null || !base.getRawPath().matches("(?:/[A-Za-z0-9_-]+){0,16}/v[1-9][0-9]{0,3}/?")) {
            throw invalid("ENDPOINT");
        }
        return endpoint + (endpoint.endsWith("/") ? "" : "/") + "datasets/" + datasetId + "/retrieve";
    }

    public static void validate(String type, Mapping mapping) {
        checked(type, mapping);
    }

    private static boolean dify(String type) {
        if ("DIFY".equals(type)) return true;
        if ("HTTP_JSON".equals(type)) return false;
        throw invalid("TYPE");
    }

    private static Mapping checked(String type, Mapping mapping) {
        Mapping m = mapping == null ? EMPTY : mapping;
        if (dify(type)) {
            if (!m.equals(EMPTY)) throw invalid("MAPPING");
            return m;
        }
        if (m.constants().size() > 8) throw invalid("MAPPING");
        var result = new Mapping(path(m.query(), "query", false), path(m.topK(), "topK", false),
                path(m.cursor(), "cursor", false), path(m.items(), "items", true), path(m.id(), "id", true),
                path(m.revision(), "revision", true), path(m.title(), "title", true), path(m.content(), "content", true),
                path(m.score(), "score", true), path(m.complete(), "complete", true),
                path(m.nextCursor(), "nextCursor", true), m.constants());
        for (var entry : m.constants().entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null || !LABEL.matcher(value).matches()
                    || SECRET.matcher(value).find() || SECRET.matcher(key).find()) throw invalid("MAPPING");
            path(key, null, false);
        }
        // Reserve even the optional cursor, so later pages cannot overwrite a query or constant.
        body(result, "", 1, "");
        return result;
    }

    private static String path(String value, String fallback, boolean response) {
        if (value == null) return fallback;
        if (value.isEmpty() || value.length() > 128) throw invalid("MAPPING");
        String[] parts = value.split("\\.", -1);
        if (parts.length > 8) throw invalid("MAPPING");
        for (String part : parts) {
            int index = part.indexOf('[');
            if (index >= 0) {
                if (!response || !INDEX.matcher(part.substring(index)).matches()) throw invalid("MAPPING");
                part = part.substring(0, index);
            }
            if (!KEY.matcher(part).matches() || RESERVED.matcher(part).matches()) throw invalid("MAPPING");
        }
        return value;
    }

    public static byte[] request(String type, Mapping mapping, String query, int limit, String cursor) {
        Mapping m = checked(type, mapping);
        boolean dify = dify(type);
        if (query == null) throw invalid("QUERY");
        if (query.length() > (dify ? 250 : 256)) throw BusinessException.coded(400, "EXTERNAL_QUERY_TOO_LONG");
        if (query.isBlank() || !text(query)) throw invalid("QUERY");
        if (cursor != null && (dify || !validCursor(cursor))) throw invalid("CURSOR");
        int count = count(limit);
        ObjectNode payload = dify ? JSON.createObjectNode().put("query", query) : body(m, query, count, cursor);
        try {
            return JSON.writeValueAsBytes(payload);
        } catch (IOException failure) {
            throw invalid("REQUEST");
        }
    }

    private static ObjectNode body(Mapping m, String query, int count, String cursor) {
        ObjectNode root = JSON.createObjectNode();
        put(root, m.query(), query);
        put(root, m.topK(), count);
        if (cursor != null) put(root, m.cursor(), cursor);
        new TreeMap<>(m.constants()).forEach((key, value) -> put(root, key, value));
        return root;
    }

    private static void put(ObjectNode node, String path, Object value) {
        String[] keys = path.split("\\.");
        for (int i = 0; i < keys.length - 1; i++) {
            JsonNode child = node.get(keys[i]);
            if (child == null) node = node.putObject(keys[i]);
            else if (child instanceof ObjectNode object) node = object;
            else throw invalid("MAPPING");
        }
        String key = keys[keys.length - 1];
        if (node.has(key)) throw invalid("MAPPING");
        if (value instanceof Integer number) node.put(key, number.intValue());
        else node.put(key, (String) value);
    }

    public static Page parse(String type, Mapping mapping, byte[] bytes, int limit) {
        Mapping m = checked(type, mapping);
        boolean dify = dify(type);
        int count = count(limit);
        if (bytes == null || bytes.length == 0) throw malformed();
        if (bytes.length > MAX_BYTES) throw BusinessException.coded(502, "EXTERNAL_RESPONSE_TOO_LARGE");
        JsonNode root;
        try {
            // Reading byte[] directly would also accept UTF-16 and UTF-32 via Jackson auto-detection.
            root = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (IOException failure) {
            throw malformed();
        }
        if (root == null || !root.isObject()) throw malformed();
        JsonNode rows = field(root, dify ? "records" : m.items());
        if (!rows.isArray()) throw malformed();
        String next = dify ? null : string(field(root, m.nextCursor()), 512);
        if (next != null && !validCursor(next)) throw malformed();
        var hits = new ArrayList<Hit>();
        for (JsonNode row : rows) {
            if (!row.isObject()) throw malformed();
            hits.add(dify ? difyHit(row) : httpHit(row, m));
        }
        if (hits.stream().allMatch(hit -> hit.score() != null)) {
            hits.sort(Comparator.comparingDouble(Hit::score).reversed());
        }
        return new Page(hits.subList(0, Math.min(count, hits.size())), next, hits.size() > count);
    }

    private static Hit httpHit(JsonNode row, Mapping m) {
        JsonNode complete = field(row, m.complete());
        if (!absent(complete) && !complete.isBoolean()) throw malformed();
        return hit(field(row, m.id()), field(row, m.revision()), field(row, m.title()), field(row, m.content()),
                field(row, m.score()), complete.isBoolean() && complete.booleanValue());
    }

    private static Hit difyHit(JsonNode row) {
        JsonNode segment = row.path("segment");
        if (!absent(segment)) {
            if (!segment.isObject()) throw malformed();
            return hit(segment.path("id"), segment.path("revision"), field(segment, "document.name"),
                    segment.path("content"), row.path("score"), false);
        }
        JsonNode metadata = row.path("metadata");
        if (!absent(metadata) && !metadata.isObject()) throw malformed();
        return hit(first(row.path("id"), metadata.path("id")), first(row.path("revision"), metadata.path("revision")),
                first(row.path("title"), metadata.path("document_name")), row.path("content"), row.path("score"), false);
    }

    private static Hit hit(JsonNode id, JsonNode revision, JsonNode title, JsonNode content, JsonNode score, boolean full) {
        if (!absent(score) && (!score.isNumber() || !Double.isFinite(score.doubleValue()))) throw malformed();
        String name = string(title, 512);
        String raw = string(content, MAX_CONTENT);
        if (raw == null || raw.isBlank()) throw malformed();
        String body = LINK.matcher(raw).replaceAll("[link]");
        String label = name == null || name.isBlank() ? "Untitled" : LINK.matcher(name).replaceAll("[link]");
        if (body.length() > MAX_CONTENT || label.length() > 512) throw malformed();
        return new Hit(identifier(id), identifier(revision), label,
                body, absent(score) ? null : score.doubleValue(), full && raw.equals(body));
    }

    private static JsonNode field(JsonNode node, String path) {
        for (String part : path.split("\\.")) {
            if (absent(node)) return node;
            if (!node.isObject()) throw malformed();
            int bracket = part.indexOf('[');
            node = node.path(bracket < 0 ? part : part.substring(0, bracket));
            if (bracket >= 0 && !absent(node)) {
                if (!node.isArray()) throw malformed();
                node = node.path(Integer.parseInt(part.substring(bracket + 1, part.length() - 1)));
            }
        }
        return node;
    }

    private static JsonNode first(JsonNode node, JsonNode fallback) {
        return absent(node) ? fallback : node;
    }

    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private static String identifier(JsonNode node) {
        if (node.isIntegralNumber()) return node.asText();
        String value = string(node, 256);
        if (value == null || value.isBlank()) return null;
        if (!plain(value) || LINK.matcher(value).find()) throw malformed();
        return value;
    }

    private static String string(JsonNode node, int max) {
        if (absent(node)) return null;
        if (!node.isTextual() || node.textValue().length() > max || !text(node.textValue())) throw malformed();
        return node.textValue();
    }

    private static boolean validCursor(String cursor) {
        return !cursor.isBlank() && cursor.length() <= 512 && plain(cursor) && !LINK.matcher(cursor).find();
    }

    private static boolean plain(String value) {
        return value.codePoints().noneMatch(Character::isISOControl) && StandardCharsets.UTF_8.newEncoder().canEncode(value);
    }

    private static boolean text(String value) {
        return value.codePoints().noneMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')
                && StandardCharsets.UTF_8.newEncoder().canEncode(value);
    }

    private static int count(int limit) {
        if (limit <= 0) throw invalid("LIMIT");
        return Math.min(limit, 10);
    }

    private static BusinessException invalid(String field) {
        return BusinessException.coded(400, "EXTERNAL_INVALID_" + field);
    }

    private static BusinessException malformed() {
        return BusinessException.coded(502, "EXTERNAL_INVALID_RESPONSE");
    }
}
