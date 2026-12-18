package com.easyshell.server.ai.activity;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** An outbox row is one subscription/binding/episode/edge, even after a retry or a rearm. */
@Component
final class MonitorDeliveryReader extends MonitorReader {
    static final String DOMAIN = "MONITOR_DELIVERY";
    static final String PREFIX = "monitor_delivery";
    private static final Set<String> STATES = Set.of("PENDING", "SENDING", "SENT", "DONE", "UNKNOWN", "SKIPPED");
    private static final Set<String> EDGES = Set.of("FIRING", "RECOVERED");
    private static final Set<String> REASONS = Set.of("SEND_INTERRUPTED", "SCOPE_CHANGED", "EPISODE_CHANGED",
            "INVALID_CHANNEL", "ACK_UNKNOWN", "DELIVERY_DEFERRED", "UNKNOWN", "PARTIAL", "CHANNEL_UNKNOWN",
            "CHANNEL_NOT_RUNNING", "NO_TARGETS", "INVALID_TARGET", "NOT_CONFIGURED", "INVALID_MESSAGE",
            "AUTH_UNAVAILABLE", "PUSH_FAILED");
    private static final Set<String> STARTS = Set.copyOf(OpsHistoryQuery.INVESTIGATIONS);
    private static final String SOURCE = """
            monitor_delivery d
            LEFT JOIN monitor_subscription s ON s.id=d.subscription_id
            LEFT JOIN monitor_trigger t ON t.id=s.trigger_id
            LEFT JOIN monitor_probe_run r ON r.id=d.run_id AND (t.id IS NULL OR r.probe_id=t.probe_id)
            LEFT JOIN ai_ops_incident i ON i.subscription_id=d.subscription_id AND i.binding_revision=d.binding_revision
                AND i.trigger_episode=d.episode AND i.trigger_id=t.id AND i.plan_id=s.plan_id
                AND i.probe_id=t.probe_id AND i.actor_id=t.owner_id
            LEFT JOIN ai_ops_start a ON a.incident_id=i.id AND a.plan_id=i.plan_id
                AND a.actor_id=i.actor_id AND a.session_id=i.session_id
            """;
    private static final String PROBE = "COALESCE(t.probe_id,r.probe_id)";
    private static final String HOST = """
            CASE WHEN i.observation_agent_id IS NOT NULL THEN i.observation_agent_id
                 WHEN s.binding_revision=d.binding_revision THEN s.agent_id ELSE r.dispatch_agent_id END
            """;
    private static final String GENERATION = """
            CASE WHEN i.observation_agent_id IS NOT NULL THEN i.observation_generation
                 WHEN s.binding_revision=d.binding_revision THEN s.generation ELSE r.dispatch_generation END
            """;
    private final ObjectMapper json;

    MonitorDeliveryReader(JdbcTemplate jdbc, ObjectMapper json) {
        super(jdbc, DOMAIN, PREFIX, SOURCE, "d.id", "d.created_at", """
                d.id,d.subscription_id,d.subscription_version,d.trigger_version,d.binding_revision,d.episode,
                d.run_id,d.edge,d.status,d.error,d.attempts,d.created_at,s.plan_id,t.id AS trigger_id,
                CASE WHEN s.plan_id IS NOT NULL AND s.destination=CONCAT('PLAN:',s.plan_id) THEN 'OPS_PLAN'
                     WHEN s.plan_id IS NULL AND s.destination LIKE 'NOTIFY:%' THEN 'NOTIFICATION'
                     ELSE 'UNKNOWN' END AS destination_kind,
                i.id AS incident_id,i.status AS incident_status,a.status AS investigation_status,
                r.id AS retained_run,
                """ + PROBE + " AS probe_id," + GENERATION + " AS host_generation");
        this.json = json;
    }

    @Override protected Map<String, String> filters() {
        return Map.of("status", "d.status", "probeId", PROBE, "planId", "s.plan_id");
    }

    @Override protected String hostCondition(boolean generation) { return host(HOST, GENERATION, generation); }
    @Override protected Set<String> statuses() { return STATES; }

    @Override protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return sql.queryForObject("""
                SELECT COUNT(*) AS total,COALESCE(SUM(d.attempts),0) AS attempts,
                       COUNT(CASE WHEN d.edge='FIRING' THEN 1 END) AS firings,
                       COUNT(CASE WHEN d.edge='RECOVERED' THEN 1 END) AS recoveries,
                       COUNT(DISTINCT CASE WHEN t.id IS NOT NULL THEN CONCAT(t.id,':',d.episode) END) AS episodes,
                       COUNT(CASE WHEN t.id IS NULL THEN 1 END) AS unlinked,
                       COUNT(DISTINCT i.id) AS incidents
                """ + scopedFrom, params, (rs, n) -> Map.of("total", rs.getLong("total"),
                "deliveryAttempts", rs.getLong("attempts"), "firingEdges", rs.getLong("firings"),
                "linkedTriggerEpisodes", rs.getLong("episodes"), "unlinkedEdges", rs.getLong("unlinked"),
                "recoveryEdges", rs.getLong("recoveries"), "linkedIncidents", rs.getLong("incidents")));
    }

    static Map<String, Object> edge(ResultSet row, int index) throws SQLException {
        var result = new LinkedHashMap<String, Object>();
        result.put("ref", "monitor_delivery:" + row.getLong("id"));
        result.put("status", code(row.getString("status"), STATES));
        result.put("edge", code(row.getString("edge"), EDGES));
        result.put("episode", row.getLong("episode"));
        result.put("subscriptionId", row.getLong("subscription_id"));
        result.put("bindingRevision", row.getLong("binding_revision"));
        result.put("attempts", row.getInt("attempts"));
        result.put("createdAt", time(row, "created_at"));
        var trigger = row.getObject("trigger_id", Long.class);
        if (trigger != null) result.put("triggerRef", "monitor_trigger:" + trigger);
        return result;
    }

    @Override protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        item.putAll(edge(row, 0));
        long id = row.getLong("site_id");
        String kind = row.getString("destination_kind");
        item.put("destinationKind", kind);
        item.put("title", kind + " · " + item.get("edge") + " #" + id);
        item.put("triggerVersion", row.getLong("trigger_version"));
        item.put("subscriptionVersion", row.getLong("subscription_version"));
        item.put("probeId", row.getObject("probe_id", Long.class));
        item.put("generation", row.getObject("host_generation", Long.class));
        item.put("runRef", "monitor_run:" + row.getLong("run_id"));
        if (row.getString("error") != null) item.put("reason", code(row.getString("error"), REASONS));
        if (row.getObject("plan_id") != null) item.put("planId", row.getLong("plan_id"));
        if (row.getObject("incident_id") != null) {
            item.put("incidentRef", "ops:" + row.getLong("incident_id"));
            item.put("incidentStatus", code(row.getString("incident_status"), OpsHistoryQuery.INCIDENTS));
            item.put("investigationStatus", row.getString("investigation_status") == null
                    ? "NOT_RECORDED" : code(row.getString("investigation_status"), STARTS));
        }
        if (!detail) return;
        var evidence = new Detail(item);
        if (row.getObject("retained_run") == null) evidence.missing("run", "RUN_NOT_RETAINED");
        if ("UNKNOWN".equals(kind)) evidence.missing("destinationKind", "SUBSCRIPTION_UNAVAILABLE");
        if ("SENT".equals(item.get("status"))) evidence.missing("sentAt", "DELIVERY_TIME_NOT_RECORDED");
        if ("OPS_PLAN".equals(kind) && "DONE".equals(item.get("status")) && !item.containsKey("incidentRef")) {
            evidence.missing("incidentRef", "INCIDENT_NOT_RECORDED");
        }
        // Read only the frozen edge condition. A later edit can change the trigger's threshold.
        var payload = sql.queryForObject("""
                SELECT CASE WHEN CHAR_LENGTH(payload_json)<=65536 THEN payload_json END
                FROM monitor_delivery WHERE id=:id
                """, Map.of("id", id), String.class);
        var frozen = parse(json, payload).path("evidence");
        var value = number(frozen.path("value"));
        var threshold = number(frozen.path("threshold"));
        if (!matches(frozen.path("probeId"), item.get("probeId")) || !matches(frozen.path("runId"), row.getLong("run_id"))
                || value == null || threshold == null) {
            evidence.missing("condition", "EDGE_EVIDENCE_UNAVAILABLE");
            return;
        }
        var condition = new LinkedHashMap<String, Object>();
        metric(condition, frozen.path("metric").textValue(), frozen.path("unit").textValue());
        String comparator = code(frozen.path("comparator").textValue(), COMPARATORS);
        if ("UNKNOWN".equals(condition.get("metric")) || "UNKNOWN".equals(comparator)) {
            evidence.missing("condition", "EDGE_CONDITION_UNAVAILABLE");
            return;
        }
        condition.put("comparator", comparator);
        condition.put("threshold", threshold);
        condition.put("value", value);
        item.put("condition", condition);
    }
}
