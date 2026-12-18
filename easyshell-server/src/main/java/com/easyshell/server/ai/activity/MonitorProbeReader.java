package com.easyshell.server.ai.activity;

import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
final class MonitorProbeReader extends MonitorReader {
    static final String DOMAIN = "MONITOR_PROBE";
    static final String PREFIX = "monitor_probe";
    private static final String STATUS = """
            CASE WHEN p.retired_at IS NOT NULL THEN 'RETIRED' WHEN p.enabled=TRUE THEN 'ENABLED' ELSE 'DISABLED' END
            """;
    private static final Set<String> LAST_STATES = Set.of("HEALTHY", "UNHEALTHY", "FAILED", "UNKNOWN", "STALE", "RUNNING");
    private final ObjectMapper json;

    MonitorProbeReader(JdbcTemplate jdbc, ObjectMapper json) {
        super(jdbc, DOMAIN, PREFIX, """
                monitor_probe p LEFT JOIN monitor_probe_observation o ON o.probe_id=p.id AND o.probe_version=p.version
                """, "p.id", null, """
                p.kind,p.version,p.created_by,p.collection_revision,p.trigger_mode,p.managed,p.interval_seconds,
                p.created_at,p.updated_at,p.retired_at,p.target_generation,p.last_status,p.last_run_at,
                p.retention_enabled,p.retention_days,p.coverage_count,p.coverage_expected,p.coverage_revision,
                p.sample_at,p.sample_revision,p.sample_trusted,o.observed_at,o.run_id,:asOf AS read_at,p.alert_state,
                CASE WHEN p.trigger_mode<>'ACTIVE' AND NULLIF(TRIM(p.alert_json),'') IS NOT NULL
                     THEN TRUE ELSE FALSE END AS legacy_condition,
                CASE WHEN (p.target_agent_id IS NULL AND p.kind NOT IN ('SHELL','HEARTBEAT')) OR EXISTS (
                    SELECT 1 FROM host_identity h WHERE h.agent_id=p.target_agent_id AND h.active=1
                    AND CAST(h.agent_id AS BINARY(256))=CAST(p.target_agent_id AS BINARY(256))
                    AND h.generation=p.target_generation) THEN TRUE ELSE FALSE END AS current_generation,
                """ + STATUS + " AS probe_status");
        this.json = json;
    }

    @Override protected Map<String, String> filters() {
        return Map.of("probeId", "p.id", "operatorId", "p.created_by", "status", STATUS);
    }

    @Override protected Set<String> statuses() { return Set.of("ENABLED", "DISABLED", "RETIRED"); }

    @Override protected String hostCondition(boolean generation) {
        return host("p.target_agent_id", "p.target_generation", generation);
    }

    @Override protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        long version = row.getLong("version");
        long revision = row.getLong("collection_revision");
        String kind = code(row.getString("kind"), KINDS);
        item.put("title", kind + " · Probe #" + id);
        item.put("probeId", id);
        item.put("status", row.getString("probe_status"));
        item.put("kind", kind);
        item.put("version", version);
        item.put("generation", row.getObject("target_generation", Long.class));
        item.put("collectionRevision", revision);
        item.put("managed", row.getBoolean("managed"));
        item.put("triggerMode", code(row.getString("trigger_mode"), MODES));
        if (row.getBoolean("legacy_condition")) {
            item.put("legacyAlertState", code(row.getString("alert_state"), Set.of("FIRING", "RESOLVED")));
        }
        item.put("intervalSeconds", row.getInt("interval_seconds"));
        item.put("lastRunAt", time(row, "last_run_at"));
        item.put("lastStatus", code(row.getString("last_status"), LAST_STATES));
        operator(item, row.getLong("created_by"), "PROBE_CREATOR");
        String freshness = sample(row, item, revision);
        item.put("sampleStatus", freshness);
        if (!detail) return;

        item.put("createdAt", time(row, "created_at"));
        item.put("updatedAt", time(row, "updated_at"));
        item.put("retiredAt", time(row, "retired_at"));
        item.put("retentionEnabled", row.getBoolean("retention_enabled"));
        item.put("retentionDays", row.getInt("retention_days"));
        var evidence = new Detail(item);
        if (row.getBoolean("legacy_condition")) legacyCondition(id, item, evidence);
        if ("HEARTBEAT".equals(kind) || "CLUSTER".equals(kind)) {
            var expected = row.getObject("coverage_expected", Integer.class);
            var count = row.getObject("coverage_count", Integer.class);
            if (Long.valueOf(revision).equals(row.getObject("coverage_revision", Long.class))
                    && expected != null && count != null && count >= 0 && count <= expected
                    && (!"HEARTBEAT".equals(kind) || expected == 1)) {
                item.put("coverageExpected", expected);
                item.put("coverageCount", count);
            } else evidence.missing("coverageCount", "WINDOW_COVERAGE_NOT_RECORDED");
        }
        if ("FRESH".equals(freshness) && row.getObject("run_id") != null
                && time(row, "observed_at").equals(item.get("sampleAt"))) {
            long run = row.getLong("run_id");
            item.put("sampleRunRef", "monitor_run:" + run);
            var points = sql.query("SELECT m.id," + MonitorMetricReader.POINT + """
                     FROM monitor_metric_point m JOIN monitor_probe_run r ON r.id=m.run_id AND r.probe_id=m.probe_id
                    WHERE m.run_id=:run AND m.probe_id=:id AND r.probe_version=:version
                      AND r.collection_revision=:revision AND r.trusted=TRUE AND r.reading_valid=TRUE
                      AND r.status IN ('HEALTHY','UNHEALTHY') AND r.finished_at=:at AND m.recorded_at=:at
                    ORDER BY m.id
                    """ + PREVIEW_LIMIT, Map.of("run", run, "id", id, "version", version, "revision", revision,
                    "at", row.getObject("observed_at", LocalDateTime.class)),
                    (rs, n) -> MonitorMetricReader.point(rs, rs.getLong("id")));
            evidence.related("currentMetrics", points);
            if (points.isEmpty()) evidence.missing("currentMetrics", "POINTS_NOT_RETAINED");
            if (points.stream().anyMatch(m -> m.get("value") == null)) {
                evidence.missing("currentMetrics", "NUMERIC_METRIC_UNAVAILABLE");
            }
        } else {
            evidence.missing("currentMetrics", "FRESH".equals(freshness) ? "OBSERVATION_UNAVAILABLE" : freshness);
        }
        evidence.related("triggers", sql.query("SELECT " + MonitorTriggerReader.SNAPSHOT + """
                 FROM monitor_trigger t WHERE t.probe_id=:id AND t.retired=FALSE AND t.owner_id=:owner
                ORDER BY t.id DESC
                """ + PREVIEW_LIMIT, Map.of("id", id, "owner", row.getLong("created_by")), MonitorTriggerReader::snapshot));
        evidence.related("ruleInstances", sql.query("""
                SELECT rule_id,plan_id,rule_version,generation,status FROM ai_ops_rule_instance WHERE probe_id=:id
                """, Map.of("id", id), (rs, index) -> Map.of("ruleRef", "ops_rule:" + rs.getLong("rule_id"),
                "planId", rs.getLong("plan_id"), "ruleVersion", rs.getLong("rule_version"),
                "generation", rs.getLong("generation"), "status", code(rs.getString("status"), PlanRuleReader.INSTANCES))));
        evidence.related("trends", sql.query("""
                SELECT metric_key,unit,bucket_start,last_at,sample_count,min_value,max_value,mean_value,latest_value
                FROM monitor_probe_trend WHERE probe_id=:id AND probe_version=:version AND last_at<=:at
                ORDER BY bucket_start DESC,id DESC
                """ + PREVIEW_LIMIT, Map.of("id", id, "version", version, "at", row.getObject("read_at", LocalDateTime.class)),
                MonitorProbeReader::trend));
    }

    private void legacyCondition(long id, Map<String, Object> item, Detail evidence) {
        var alert = parse(json, sql.queryForObject("""
                SELECT CASE WHEN CHAR_LENGTH(alert_json)<=65536 THEN alert_json END
                FROM monitor_probe WHERE id=:id
                """, Map.of("id", id), String.class));
        var condition = new LinkedHashMap<String, Object>();
        metric(condition, alert.path("metric").textValue(), null);
        var threshold = number(alert.path("threshold"));
        var comparator = code(alert.path("comparator").asText("GT").toUpperCase(Locale.ROOT), COMPARATORS);
        if (threshold == null || "UNKNOWN".equals(condition.get("metric")) || "UNKNOWN".equals(comparator)
                || "NE".equals(comparator)) {
            evidence.missing("legacyCondition", "LEGACY_CONDITION_UNAVAILABLE");
        } else {
            condition.put("comparator", comparator);
            condition.put("threshold", threshold);
            item.put("legacyCondition", condition);
        }
        if (!"UNKNOWN".equals(item.get("legacyAlertState"))) {
            evidence.missing("legacyDelivery", "LEGACY_RECEIPT_NOT_RECORDED");
        }
    }

    /** A preceding success is historical after a newer failed attempt or a host replacement. */
    private static String sample(ResultSet row, Map<String, Object> item, long revision) throws SQLException {
        var at = Long.valueOf(revision).equals(row.getObject("sample_revision", Long.class))
                ? row.getObject("sample_at", LocalDateTime.class) : null;
        var observed = row.getObject("observed_at", LocalDateTime.class);
        boolean trusted = row.getBoolean("sample_trusted");
        if (observed != null && (at == null || observed.isAfter(at))) {
            at = observed;
            trusted = true;
        }
        if (at == null) return "NOT_RECORDED";
        item.put("sampleAt", StorageTime.iso(at));
        item.put("sampleTrusted", trusted);
        if (!"ENABLED".equals(item.get("status"))) return "PROBE_INACTIVE";
        if (!row.getBoolean("current_generation")) return "GENERATION_CHANGED";
        var now = row.getObject("read_at", LocalDateTime.class);
        if (!trusted || at.isAfter(now) || !at.equals(row.getObject("last_run_at", LocalDateTime.class))
                || !Set.of("HEALTHY", "UNHEALTHY").contains(item.get("lastStatus"))) return "UNCONFIRMED";
        int seconds = Math.min(900, Math.max(45, row.getInt("interval_seconds") * 2));
        return at.isBefore(now.minusSeconds(seconds)) ? "STALE" : "FRESH";
    }

    private static Map<String, Object> trend(ResultSet row, int index) throws SQLException {
        var item = new LinkedHashMap<String, Object>();
        metric(item, row.getString("metric_key"), row.getString("unit"));
        item.put("bucketStart", time(row, "bucket_start"));
        item.put("lastAt", time(row, "last_at"));
        item.put("sampleCount", row.getLong("sample_count"));
        if (!"UNKNOWN".equals(item.get("metric"))) {
            item.put("min", finite(row.getDouble("min_value")));
            item.put("max", finite(row.getDouble("max_value")));
            item.put("mean", finite(row.getDouble("mean_value")));
            item.put("latest", finite(row.getDouble("latest_value")));
        }
        return item;
    }
}
