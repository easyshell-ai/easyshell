package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

@Component
final class MonitorTriggerReader extends MonitorReader {
    static final String DOMAIN = "MONITOR_TRIGGER";
    static final String PREFIX = "monitor_trigger";
    private static final String STATUS = """
            CASE WHEN t.retired=TRUE THEN 'RETIRED' WHEN t.enabled=FALSE THEN 'DISABLED'
                 WHEN t.firing=TRUE THEN 'FIRING' ELSE 'ENABLED' END
            """;
    static final String SNAPSHOT = """
            t.id,t.probe_id,t.probe_version,t.owner_id,t.version,t.collection_revision,
            t.metric,t.unit,t.comparator,t.threshold,t.consecutive,t.recovery_threshold,t.recovery_consecutive,
            t.window_seconds,t.hit_count,t.clear_count,t.firing,t.episode,t.last_run_id,t.last_fired_at,
            t.last_recovered_at,
            """ + STATUS + " AS trigger_status";
    static final String SUBSCRIPTIONS = """
            SELECT s.id,s.plan_id,s.version,s.binding_revision,s.enabled,s.generation,s.after_run_id,
                   s.measure_after,t.id AS trigger_id,t.probe_id,t.version AS trigger_version,
                   CASE WHEN s.plan_id IS NOT NULL AND s.destination=CONCAT('PLAN:',s.plan_id) THEN 'OPS_PLAN'
                        WHEN s.plan_id IS NULL AND s.destination LIKE 'NOTIFY:%' THEN 'NOTIFICATION'
                        ELSE 'UNKNOWN' END AS destination_kind,
                   CASE WHEN s.enabled=FALSE THEN 'SUBSCRIPTION_DISABLED'
                        WHEN t.retired=TRUE OR t.enabled=FALSE THEN 'TRIGGER_DISABLED'
                        WHEN p.id IS NULL OR p.retired_at IS NOT NULL OR p.enabled=FALSE THEN 'PROBE_DISABLED'
                        WHEN p.trigger_mode<>'ACTIVE' THEN 'TRIGGER_NOT_ACTIVE'
                        WHEN t.collection_revision<>p.collection_revision THEN 'COLLECTION_CHANGED'
                        WHEN CAST(s.authorized_metric AS BINARY(256))<>CAST(t.metric AS BINARY(256)) THEN 'METRIC_CHANGED'
                        WHEN (s.agent_id IS NULL AND p.target_agent_id IS NOT NULL)
                            OR (s.agent_id IS NOT NULL AND (p.target_agent_id IS NULL OR s.generation IS NULL
                                OR p.target_generation IS NULL OR s.generation<>p.target_generation
                                OR CAST(s.agent_id AS BINARY(256))<>CAST(p.target_agent_id AS BINARY(256))))
                            THEN 'HOST_BINDING_CHANGED'
                        WHEN s.agent_id IS NOT NULL AND NOT EXISTS (
                            SELECT 1 FROM host_identity h WHERE h.agent_id=s.agent_id AND h.generation=s.generation
                                AND CAST(h.agent_id AS BINARY(256))=CAST(s.agent_id AS BINARY(256)) AND h.active=1)
                            THEN 'GENERATION_CHANGED'
                        WHEN s.plan_id IS NOT NULL AND (a.id IS NULL OR a.deleted=TRUE) THEN 'PLAN_UNAVAILABLE'
                        WHEN a.enabled=FALSE THEN 'PLAN_DISABLED'
                        WHEN a.wake_enabled=FALSE THEN 'WAKE_PAUSED'
                        WHEN t.last_run_id<=s.after_run_id THEN 'AWAITING_NEW_RUN'
                        ELSE 'NOT_CONFIRMED' END AS current_gate
            FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
            LEFT JOIN monitor_probe p ON p.id=t.probe_id AND p.created_by=t.owner_id
            LEFT JOIN ai_ops_plan a ON a.id=s.plan_id AND a.actor_id=t.owner_id
            WHERE s.retired=FALSE AND
            """;

    MonitorTriggerReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, """
                monitor_trigger t LEFT JOIN monitor_probe p ON p.id=t.probe_id AND p.created_by=t.owner_id
                    AND p.collection_revision=t.collection_revision
                """, "t.id", null, SNAPSHOT + ",t.created_at,t.updated_at,p.trigger_mode,p.target_generation");
    }

    @Override protected Map<String, String> filters() {
        return Map.of("probeId", "t.probe_id", "status", STATUS, "operatorId", "t.owner_id");
    }

    @Override protected Set<String> statuses() { return Set.of("ENABLED", "FIRING", "DISABLED", "RETIRED"); }

    @Override protected String hostCondition(boolean generation) {
        return host("p.target_agent_id", "p.target_generation", generation);
    }

    static Map<String, Object> snapshot(ResultSet row, int index) throws SQLException {
        var item = new LinkedHashMap<String, Object>();
        item.put("ref", "monitor_trigger:" + row.getLong("id"));
        item.put("status", row.getString("trigger_status"));
        item.put("version", row.getLong("version"));
        item.put("probeId", row.getLong("probe_id"));
        item.put("probeVersion", row.getLong("probe_version"));
        item.put("collectionRevision", row.getLong("collection_revision"));
        metric(item, row.getString("metric"), row.getString("unit"));
        item.put("comparator", code(row.getString("comparator"), COMPARATORS));
        item.put("threshold", finite(row.getObject("threshold", Double.class)));
        item.put("consecutive", row.getInt("consecutive"));
        item.put("hitCount", row.getInt("hit_count"));
        item.put("recoveryThreshold", finite(row.getObject("recovery_threshold", Double.class)));
        item.put("recoveryConsecutive", row.getInt("recovery_consecutive"));
        item.put("clearCount", row.getInt("clear_count"));
        item.put("windowSeconds", row.getObject("window_seconds", Integer.class));
        item.put("firing", row.getBoolean("firing"));
        item.put("episode", row.getLong("episode"));
        item.put("lastFiredAt", time(row, "last_fired_at"));
        item.put("lastRecoveredAt", time(row, "last_recovered_at"));
        if (row.getLong("last_run_id") > 0) item.put("lastRunRef", "monitor_run:" + row.getLong("last_run_id"));
        return item;
    }

    @Override protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        item.putAll(snapshot(row, 0));
        item.put("title", item.get("metric") + " · Trigger #" + id);
        operator(item, row.getLong("owner_id"), "TRIGGER_OWNER");
        item.put("triggerMode", code(row.getString("trigger_mode"), MODES));
        item.put("generation", row.getObject("target_generation", Long.class));
        if (!detail) return;

        item.put("createdAt", time(row, "created_at"));
        item.put("updatedAt", time(row, "updated_at"));
        var evidence = new Detail(item);
        if (row.getString("trigger_mode") == null) evidence.missing("triggerMode", "PROBE_REVISION_UNAVAILABLE");
        if ("UNKNOWN".equals(item.get("metric"))) evidence.missing("metric", "METRIC_NOT_SHARED");
        if (item.get("threshold") == null || "UNKNOWN".equals(item.get("comparator"))) {
            evidence.missing("condition", "TRIGGER_CONDITION_UNAVAILABLE");
        }
        evidence.related("subscriptions", sql.query(SUBSCRIPTIONS + " s.trigger_id=:id ORDER BY s.id" + PREVIEW_LIMIT,
                Map.of("id", id), MonitorTriggerReader::subscription));
        evidence.related("changes", sql.query("""
                SELECT version,action,actor_id,created_at AS changed_at FROM monitor_trigger_change
                WHERE trigger_id=:id ORDER BY version DESC,id DESC
                """ + PREVIEW_LIMIT, Map.of("id", id), MonitorReader::change));
    }

    // Flags describe today's gates, not the cause of a historical decision or a grant to dispatch.
    static Map<String, Object> subscription(ResultSet row, int index) throws SQLException {
        var item = new LinkedHashMap<String, Object>();
        item.put("subscriptionId", row.getLong("id"));
        item.put("version", row.getLong("version"));
        item.put("bindingRevision", row.getLong("binding_revision"));
        item.put("triggerRef", "monitor_trigger:" + row.getLong("trigger_id"));
        item.put("triggerVersion", row.getLong("trigger_version"));
        item.put("probeId", row.getLong("probe_id"));
        item.put("enabled", row.getBoolean("enabled"));
        item.put("destinationKind", row.getString("destination_kind"));
        item.put("planId", row.getObject("plan_id", Long.class));
        item.put("generation", row.getObject("generation", Long.class));
        item.put("currentGate", row.getString("current_gate"));
        item.put("afterRunId", row.getLong("after_run_id"));
        item.put("measureAfter", time(row, "measure_after"));
        return item;
    }
}
