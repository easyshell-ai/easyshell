package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

@Component
final class PlanReader extends MonitorReader {
    static final String DOMAIN = "OPS_PLAN";
    static final String PREFIX = "ops_plan";
    private static final String STATUS = """
            CASE WHEN p.deleted=TRUE THEN 'DELETED' WHEN p.enabled=TRUE THEN 'ENABLED' ELSE 'DISABLED' END
            """;
    private static final Set<String> ERRORS = Set.of("AI_OPS_TARGET_LIMIT", "AI_OPS_ACTOR_INACTIVE",
            "AI_OPS_RECONCILIATION_FAILED");
    private static final Set<String> STARTS = Set.copyOf(OpsHistoryQuery.INVESTIGATIONS);

    PlanReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "ai_ops_plan p", "p.id", null, """
                p.actor_id,p.version,p.wake_version,p.wake_enabled,p.created_at,p.updated_at,
                p.reconciled_at,p.reconciliation_error,
                """ + STATUS + " AS plan_status");
    }

    @Override protected Map<String, String> filters() {
        return Map.of("planId", "p.id", "operatorId", "p.actor_id", "status", STATUS);
    }

    @Override protected Set<String> statuses() { return Set.of("ENABLED", "DISABLED", "DELETED"); }

    /** Match materialized bindings only. Never infer past membership from today's cluster or plan definition. */
    @Override protected String hostCondition(boolean generation) {
        return """
                p.deleted=FALSE AND (EXISTS (
                    SELECT 1 FROM ai_ops_rule_instance b JOIN ai_ops_rule r ON r.id=b.rule_id AND r.plan_id=b.plan_id
                    WHERE b.plan_id=p.id AND b.status<>'RETIRED' AND r.deleted=FALSE AND
                """ + host("b.agent_id", "b.generation", generation) + """
                ) OR EXISTS (
                    SELECT 1 FROM ai_ops_network_probe n WHERE n.plan_id=p.id AND n.linked=TRUE AND
                """ + host("n.agent_id", "n.generation", generation) + """
                ) OR EXISTS (
                    SELECT 1 FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                    WHERE s.plan_id=p.id AND s.retired=FALSE AND t.retired=FALSE AND t.owner_id=p.actor_id AND
                """ + host("s.agent_id", "s.generation", generation) + "))";
    }

    @Override protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        item.put("title", "Ops plan #" + id);
        item.put("planId", id);
        item.put("status", row.getString("plan_status"));
        item.put("version", row.getLong("version"));
        item.put("wakeVersion", row.getLong("wake_version"));
        item.put("wakeEnabled", row.getBoolean("wake_enabled"));
        operator(item, row.getLong("actor_id"), "PLAN_CREATOR");
        item.put("updatedAt", time(row, "updated_at"));
        item.put("reconciledAt", time(row, "reconciled_at"));
        if (row.getString("reconciliation_error") != null) {
            item.put("reconciliationReason", code(row.getString("reconciliation_error"), ERRORS));
        }
        if (!detail) return;

        item.put("createdAt", time(row, "created_at"));
        var evidence = new Detail(item);
        var args = Map.of("id", id);
        evidence.related("rules", sql.query("SELECT " + PlanRuleReader.SNAPSHOT + """
                 FROM ai_ops_rule r WHERE r.plan_id=:id AND r.deleted=FALSE ORDER BY r.id DESC
                """ + PREVIEW_LIMIT, args, PlanRuleReader::snapshot));
        evidence.related("networkProbes", sql.query("""
                SELECT n.probe_id,n.link_version,n.generation FROM ai_ops_network_probe n
                WHERE n.plan_id=:id AND n.linked=TRUE ORDER BY n.probe_id DESC
                """ + PREVIEW_LIMIT, args, (rs, index) -> {
            var link = new LinkedHashMap<String, Object>();
            link.put("probeRef", "monitor_probe:" + rs.getLong("probe_id"));
            link.put("linkVersion", rs.getLong("link_version"));
            link.put("generation", rs.getObject("generation", Long.class));
            return link;
        }));
        evidence.related("subscriptions", sql.query(MonitorTriggerReader.SUBSCRIPTIONS
                + " s.plan_id=:id ORDER BY s.id" + PREVIEW_LIMIT, args, MonitorTriggerReader::subscription));
        evidence.related("incidents", sql.query("""
                SELECT i.id,i.probe_id,i.status,i.started_at,i.recovered_at,s.status AS start_status,
                       s.plan_version AS investigation_version
                FROM ai_ops_incident i
                """ + OpsHistoryQuery.START + " WHERE i.plan_id=:id ORDER BY i.started_at DESC,i.id DESC"
                + PREVIEW_LIMIT, args, (rs, index) -> {
            var incident = new LinkedHashMap<String, Object>();
            incident.put("ref", "ops:" + rs.getLong("id"));
            incident.put("probeId", rs.getLong("probe_id"));
            incident.put("status", code(rs.getString("status"), OpsHistoryQuery.INCIDENTS));
            incident.put("startedAt", time(rs, "started_at"));
            incident.put("recoveredAt", time(rs, "recovered_at"));
            incident.put("investigationStatus", rs.getString("start_status") == null
                    ? "NOT_RECORDED" : code(rs.getString("start_status"), STARTS));
            incident.put("investigationPlanVersion", rs.getObject("investigation_version", Long.class));
            return incident;
        }));
    }
}
