package com.easyshell.server.ai.activity;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Closed projection of numeric measurements. Targets, passive members and source keys stay in the owner domain. */
@Component
final class OpsMeasurements {
    private static final Pattern LABEL = Pattern.compile("[\\p{L}\\p{M}\\p{N} ._()（）\\[\\]#-]{1,128}");
    private static final Pattern KEY = Pattern.compile("[\\p{L}\\p{N}._%-]{1,64}");
    private static final Set<String> COMPARATORS = Set.of("GT", "GTE", "LT", "LTE", "EQ", "NE");
    private static final Set<String> KINDS = Set.of("SHELL", "PING", "HTTP", "TCP", "BANDWIDTH", "HEARTBEAT", "CLUSTER");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SensitiveDataFilter filter;

    OpsMeasurements(JdbcTemplate jdbc, ObjectMapper json, SensitiveDataFilter filter) {
        this.jdbc = jdbc;
        this.json = json;
        this.filter = filter;
    }

    String label(String raw) { return safe(raw, LABEL); }
    String key(String raw) { return safe(raw, KEY); }

    private String safe(String raw, Pattern allowed) {
        if (raw == null || raw.isBlank() || !allowed.matcher(raw).matches() || filter.isSensitiveField(raw)
                || !raw.equals(filter.filter(raw))) return null;
        return raw;
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.length() > 65536) return null;
        try {
            return json.readTree(raw);
        } catch (JsonProcessingException malformed) {
            return null;
        }
    }

    Map<String, Object> sample(String raw) { return sample(parse(raw)); }

    List<Map<String, Object>> samples(String raw) {
        var node = parse(raw);
        if (node == null || !node.isArray() || node.size() > 16) return List.of();
        var result = new ArrayList<Map<String, Object>>();
        for (var item : node) {
            var sample = sample(item);
            if (sample != null) result.add(sample);
        }
        return result;
    }

    private Map<String, Object> sample(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        var result = new LinkedHashMap<String, Object>();
        String metric = key(node.path("metric").textValue());
        var value = node.path("value");
        if (metric == null || !value.isNumber() || !Double.isFinite(value.doubleValue())) return null;
        result.put("metric", metric);
        result.put("value", value.doubleValue());
        result.put("unit", key(node.path("unit").textValue()));
        result.put("observedAt", observedAt(node.path("observedAt")));
        for (String field : List.of("probeId", "probeVersion", "runId", "version")) {
            if (node.path(field).isIntegralNumber() && node.path(field).canConvertToLong()) {
                result.put("version".equals(field) ? "probeVersion" : field, node.path(field).longValue());
            }
        }
        String kind = node.path("kind").asText("");
        if (KINDS.contains(kind)) result.put("kind", kind);
        String comparator = node.path("comparator").asText("");
        var threshold = node.path("threshold");
        if (COMPARATORS.contains(comparator) && threshold.isNumber() && Double.isFinite(threshold.doubleValue())) {
            result.put("comparator", comparator);
            result.put("threshold", threshold.doubleValue());
        }
        return result;
    }

    private String observedAt(JsonNode node) {
        try {
            if (node.isArray()) return StorageTime.iso(json.treeToValue(node, LocalDateTime.class));
            if (!node.isTextual()) return null;
            try {
                return OffsetDateTime.parse(node.textValue()).toInstant().toString();
            } catch (DateTimeException local) {
                return StorageTime.iso(LocalDateTime.parse(node.textValue()));
            }
        } catch (DateTimeException | JsonProcessingException malformed) {
            return null;
        }
    }

    /** Test the newest completion first. An older success must never mask a newer failed probe. */
    Map<String, Object> current(long id, Map<String, Object> trigger, Instant now) {
        if (trigger == null) return Map.of("status", "NOT_RECORDED");
        var rows = jdbc.query("""
                SELECT p.interval_seconds,r.id,r.status,r.trusted,r.finished_at,m.value_double,m.unit
                  FROM ai_ops_incident i
                  JOIN monitor_probe p ON p.id=i.probe_id AND p.version=i.probe_version
                  JOIN monitor_probe_run r ON r.id=(
                      SELECT cr.id FROM monitor_probe_run cr
                       WHERE cr.probe_id=p.id AND cr.probe_version=p.version AND cr.finished_at IS NOT NULL
                       ORDER BY cr.id DESC LIMIT 1)
                  LEFT JOIN monitor_metric_point m ON m.probe_id=p.id AND m.run_id=r.id AND m.metric_key=?
                 WHERE i.id=? AND i.status<>'RETIRED' AND i.subscription_id IS NULL
                   AND p.enabled=TRUE AND p.retired_at IS NULL AND r.finished_at>=i.started_at
                   AND (i.agent_id IS NULL OR EXISTS (SELECT 1 FROM host_identity h WHERE h.agent_id=i.agent_id
                       AND h.generation=i.generation AND h.active=1))
                   AND (p.kind<>'SHELL' OR (p.managed=TRUE AND p.target_agent_id=i.agent_id
                       AND p.target_generation=i.generation))
                 LIMIT 2
                """, (rs, n) -> {
            var sample = new LinkedHashMap<String, Object>();
            Instant at = StorageTime.instant(rs.getObject("finished_at", LocalDateTime.class));
            Double value = rs.getObject("value_double", Double.class);
            if (!rs.getBoolean("trusted") || value == null || !Double.isFinite(value) || at.isAfter(now)
                    || !Set.of("HEALTHY", "UNHEALTHY").contains(rs.getString("status"))
                    || !Objects.equals(trigger.get("unit"), rs.getString("unit"))) {
                sample.put("status", "UNCONFIRMED");
                return sample;
            }
            int freshness = Math.min(900, Math.max(45, rs.getInt("interval_seconds") * 2));
            sample.put("status", at.isBefore(now.minusSeconds(freshness)) ? "STALE" : "FRESH");
            sample.put("runId", rs.getLong("id"));
            sample.put("observedAt", at.toString());
            sample.put("metric", trigger.get("metric"));
            sample.put("unit", trigger.get("unit"));
            sample.put("value", value);
            return sample;
        }, trigger.get("metric"), id);
        return rows.size() == 1 ? rows.get(0) : Map.of("status", "UNAVAILABLE");
    }
}
