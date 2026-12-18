package com.easyshell.server.ai.ops;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.*;

/** Only already authorized, independently scheduled measurements can satisfy a request. */
record MonitorSourceMatcher(AiOpsStore store) {
    private static final ObjectReader JSON = new ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final String MANUAL = """
            SELECT id,version,collection_revision,name,kind,target,target_agent_id,target_generation,
                   interval_seconds,timeout_seconds,config_json,script_content,result_contract_json,
                   alert_json,trigger_mode
            FROM monitor_probe
            WHERE created_by=:actor AND managed=FALSE AND enabled=TRUE AND retired_at IS NULL
              AND trigger_mode<>'SHADOW' AND (kind<>'SHELL' OR consume_shell_version=collection_revision)
            """;

    record Probe(long id, long version, long revision, String name, String kind, String target,
                 String agent, Long generation, int interval, int timeout, JsonNode config, String script,
                 JsonNode contract, String alert, String mode) {
        boolean network(AiOpsNetworkEndpoint endpoint, boolean selected) {
            if (!endpoint.supports(kind) || !endpoint.target().equals(target) || agent != null || generation != null
                    || script != null || !contract.isEmpty()) return false;
            // No URL overrides, credentials, alternate locations or unrecognized transport settings.
            // A selected revision can specify its own sample size; discovery uses executor defaults.
            return switch (kind) {
                case "TCP" -> only(config, "port", "attempts")
                        && integer("port", 1, 65535, endpoint.port(), false) && config.has("port")
                        && integer("attempts", 1, 10, 3, selected);
                case "PING" -> only(config, "count") && integer("count", 1, 20, 5, selected);
                case "HTTP" -> only(config, "expectedStatus", "connectionMode")
                        && integer("expectedStatus", 100, 599, 200, true) && cold();
                case "BANDWIDTH" -> only(config, "maxBytes", "connectionMode")
                        && integer("maxBytes", 65536, 100 * 1024 * 1024, 10 * 1024 * 1024, selected) && cold();
                default -> false;
            };
        }

        private boolean cold() {
            return !config.has("connectionMode") || "COLD".equals(config.path("connectionMode").textValue());
        }

        private boolean integer(String field, int min, int max, int expected, boolean any) {
            var value = config.get(field);
            return value == null || value.isIntegralNumber() && value.canConvertToInt()
                    && value.intValue() >= min && value.intValue() <= max && (any || value.intValue() == expected);
        }

        boolean shell(String host, Long expectedGeneration, String expectedScript, boolean scalar,
                      String metric, String unit, boolean selected) {
            if (!host.equals(target) || !host.equals(agent) || !expectedGeneration.equals(generation)
                    || script == null || script.isBlank() || expectedScript != null && !script.equals(expectedScript)
                    || !config.isEmpty() || !only(contract, "metrics")) return false;
            var fields = contract.path("metrics");
            if (fields.isMissingNode() || fields.isArray() && fields.isEmpty()) {
                return "value".equals(metric) && (unit == null || unit.isEmpty()) && (selected || expectedScript != null);
            }
            if (!fields.isArray() || scalar && fields.size() != 1) return false;
            JsonNode match = null;
            for (var field : fields) {
                if (!metric.equals(field.path("key").asText())) continue;
                if (match != null || !only(field, "key", "unit", "jsonPath")
                        || !field.path("key").isTextual()
                        || field.has("unit") && !field.path("unit").isTextual()
                        || field.has("jsonPath") && !field.path("jsonPath").isTextual()) return false;
                match = field;
            }
            if (match == null) return false;
            String actual = match.path("unit").asText("");
            if (actual.length() > 32 || unit != null && !unit.equals(actual)) return false;
            String path = match.path("jsonPath").asText("");
            if (scalar) return "value".equals(metric) && (path.isEmpty() || "$".equals(path));
            // An explicit selection consumes the field as declared on that exact revision.
            return selected || path.equals("$." + metric) || path.equals(metric)
                    || "value".equals(metric) && (path.isEmpty() || "$".equals(path));
        }
    }

    private static boolean only(JsonNode node, String... keys) {
        var names = node.fieldNames();
        var allowed = List.of(keys);
        while (names.hasNext()) if (!allowed.contains(names.next())) return false;
        return true;
    }

    private static JsonNode object(String value) throws JsonProcessingException {
        if (value == null || value.isBlank()) return JsonNodeFactory.instance.objectNode();
        return JSON.readTree(value);
    }

    /** Resolve in one pass. On commit lock the chosen primary keys in order and repeat the full check. */
    List<Probe> candidates(long actor, Collection<String> targets, String kind, int interval, Long selected, boolean faster) {
        if (targets.isEmpty()) return List.of();
        var args = new HashMap<String, Object>();
        args.put("actor", actor);
        args.put("targets", targets);
        String sql = MANUAL + " AND target IN (:targets)";
        if (kind != null) {
            sql += faster ? " AND kind=:kind AND interval_seconds<=:interval" : " AND kind=:kind AND interval_seconds=:interval";
            args.put("kind", kind);
            args.put("interval", interval);
        } else {
            sql += " AND kind IN ('HTTP','TCP','PING','BANDWIDTH') AND trigger_mode='LEGACY'";
        }
        if (selected != null) {
            sql += " AND id=:selected";
            args.put("selected", selected);
        }
        return read(sql + (kind == null ? " ORDER BY id DESC LIMIT 100" : " ORDER BY interval_seconds DESC,id"), args);
    }

    List<Probe> lock(long actor, Collection<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return read(MANUAL + " AND id IN (:ids) ORDER BY id FOR UPDATE", Map.of("actor", actor, "ids", ids));
    }

    private List<Probe> read(String sql, Map<String, ?> args) {
        return new NamedParameterJdbcTemplate(store.jdbc).query(sql, args, (rs, n) -> {
            try {
                var config = object(rs.getString("config_json"));
                var contract = object(rs.getString("result_contract_json"));
                if (config == null || !config.isObject() || contract == null || !contract.isObject()) return null;
                return new Probe(rs.getLong("id"), rs.getLong("version"), rs.getLong("collection_revision"),
                        rs.getString("name"), rs.getString("kind"), rs.getString("target"),
                        rs.getString("target_agent_id"), rs.getObject("target_generation", Long.class),
                        rs.getInt("interval_seconds"), rs.getInt("timeout_seconds"), config,
                        rs.getString("script_content"), contract, rs.getString("alert_json"), rs.getString("trigger_mode"));
            } catch (JsonProcessingException invalidConfiguration) {
                return null;
            }
        }).stream().filter(Objects::nonNull).toList();
    }
}
