package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

@Component
final class MonitorRunReader extends MonitorReader.Retained {
    static final String DOMAIN = "MONITOR_RUN";
    static final String PREFIX = "monitor_run";
    static final String VERSIONED_SOURCE = """
             LEFT JOIN monitor_probe p ON p.id=r.probe_id AND p.version=r.probe_version
                AND p.collection_revision=r.collection_revision
            """;
    static final Set<String> STATES = Set.of("RUNNING", "HEALTHY", "UNHEALTHY", "FAILED", "UNKNOWN");
    private static final Set<String> INTENTS = Set.of("SCHEDULED", "MANUAL", "TRIAL", "RETEST", "SKIPPED", "PASSIVE", "UPGRADE");
    private static final Set<String> EVALUATION = Set.of("PENDING", "DONE", "FAILED");
    private static final Set<String> DISPATCH = Set.of("UNBOUND", "BOUND", "UNKNOWN", "SETTLED", "LEGACY");
    private static final Set<String> ERRORS = Set.of("MISSED_SLOTS", "RUN_LEASE_EXPIRED", "PROBE_CHANGED",
            "PASSIVE_OWNER_INACTIVE", "PASSIVE_MISSING", "PASSIVE_TARGET_LIMIT", "PASSIVE_INSUFFICIENT_COVERAGE",
            "INVALID_TARGET", "INVALID_URL", "PROTECTED_ADDRESS", "DNS_BUSY", "EXECUTION_FAILED", "TIMEOUT",
            "PLAN_SCOPE_CHANGED", "TARGET_GENERATION_CHANGED", "JOB_TARGET_CHANGED", "LEGACY_RESULT_UNATTRIBUTED",
            "LEGACY_SEND_UNKNOWN", "INVALID_METRICS");

    MonitorRunReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "monitor_probe_run r" + VERSIONED_SOURCE, "r.id", "r.started_at", """
                p.kind,r.probe_id,r.probe_version,r.collection_revision,r.run_intent,r.status,r.scheduled_for,r.finished_at,
                r.duration_ms,r.trusted,r.reading_valid,r.error_code,r.evaluation_state,r.evaluation_attempts,
                r.dispatch_state,r.dispatch_actor_id,r.dispatch_generation
                """);
    }

    @Override protected Map<String, String> filters() {
        return Map.of("probeId", "r.probe_id", "status", "r.status", "operatorId", "r.dispatch_actor_id");
    }

    @Override protected Set<String> statuses() { return STATES; }

    @Override protected String hostCondition(boolean generation) {
        return host("r.dispatch_agent_id", "r.dispatch_generation", generation);
    }

    @Override protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        long probe = row.getLong("probe_id");
        item.put("title", "Probe #" + probe + " · Run #" + id);
        item.put("status", code(row.getString("status"), STATES));
        item.put("probeId", probe);
        item.put("probeRef", "monitor_probe:" + probe);
        item.put("probeVersion", row.getObject("probe_version", Long.class));
        item.put("sourceKind", code(row.getString("kind"), KINDS));
        item.put("collectionRevision", row.getLong("collection_revision"));
        item.put("intent", code(row.getString("run_intent"), INTENTS));
        item.put("finishedAt", time(row, "finished_at"));
        item.put("trusted", row.getBoolean("trusted"));
        item.put("readingValid", row.getBoolean("reading_valid"));
        item.put("evaluationStatus", code(row.getString("evaluation_state"), EVALUATION));
        item.put("generation", row.getObject("dispatch_generation", Long.class));
        operator(item, row.getObject("dispatch_actor_id", Long.class), "DISPATCH_ACTOR");
        if (row.getString("error_code") != null) item.put("reason", code(row.getString("error_code"), ERRORS));
        if (!detail) return;

        item.put("scheduledFor", time(row, "scheduled_for"));
        item.put("durationMs", row.getObject("duration_ms", Long.class));
        item.put("evaluationAttempts", row.getInt("evaluation_attempts"));
        if (row.getString("dispatch_state") != null) item.put("dispatchStatus", code(row.getString("dispatch_state"), DISPATCH));
        var evidence = new Detail(item);
        if (row.getString("kind") == null) evidence.missing("sourceKind", "PROBE_REVISION_UNAVAILABLE");
        if (item.get("probeVersion") == null) evidence.missing("probeVersion", "RUN_VERSION_NOT_RECORDED");
        if (row.getString("evaluation_state") == null) evidence.missing("evaluationStatus", "EVALUATION_NOT_RECORDED");
        var args = Map.of("run", id, "probe", probe);
        var metrics = sql.query("SELECT m.id," + MonitorMetricReader.POINT + """
                 FROM monitor_metric_point m WHERE m.run_id=:run AND m.probe_id=:probe ORDER BY m.id
                """ + PREVIEW_LIMIT, args, (rs, n) -> MonitorMetricReader.point(rs, rs.getLong("id")));
        evidence.related("metrics", metrics);
        if (metrics.isEmpty() && row.getBoolean("reading_valid")) evidence.missing("metrics", "POINTS_NOT_RETAINED");
        if (metrics.stream().anyMatch(m -> m.get("value") == null)) evidence.missing("metrics", "NUMERIC_METRIC_UNAVAILABLE");
        evidence.related("deliveries", sql.query("""
                SELECT d.id,d.edge,d.status,d.episode,d.created_at,d.subscription_id,d.binding_revision,d.attempts,
                       t.id AS trigger_id
                FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                JOIN monitor_delivery d ON d.subscription_id=s.id
                WHERE t.probe_id=:probe AND d.run_id=:run ORDER BY d.id DESC
                """ + PREVIEW_LIMIT, args, MonitorDeliveryReader::edge));
    }
}
