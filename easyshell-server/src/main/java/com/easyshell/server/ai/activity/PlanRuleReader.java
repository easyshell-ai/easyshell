package com.easyshell.server.ai.activity;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

@Component
final class PlanRuleReader extends MonitorReader {
    static final String DOMAIN = "OPS_RULE";
    static final String PREFIX = "ops_rule";
    private static final String STATUS = """
            CASE WHEN r.deleted=TRUE THEN 'DELETED' WHEN r.enabled=TRUE THEN 'ENABLED' ELSE 'DISABLED' END
            """;
    static final String SNAPSHOT = "r.id,r.plan_id,r.version,r.probe_revision,r.related_rule_id,r.locked,"
            + STATUS + " AS rule_status";
    static final Set<String> INSTANCES = Set.of("ACTIVE", "PAUSED", "RETIRED");
    private static final Set<String> COLLECTORS = Set.of("DISK_ROOT_PERCENT", "INODE_ROOT_PERCENT", "MEMORY_USED_PERCENT",
            "DOCKER_DATA_PERCENT", "DOCKER_BUILD_CACHE_RECLAIMABLE_GIB", "LOAD_AVERAGE_1M", "SWAP_USED_PERCENT",
            "DISK_ROOT_AVAILABLE_GIB", "CUSTOM_SHELL");
    private final ObjectMapper json;

    PlanRuleReader(JdbcTemplate jdbc, ObjectMapper json) {
        super(jdbc, DOMAIN, PREFIX, """
                ai_ops_rule r LEFT JOIN ai_ops_rule_change c ON c.rule_id=r.id AND c.version=r.version
                """, "r.id", null, SNAPSHOT + ",c.actor_id,c.changed_at,c.action");
        this.json = json;
    }

    @Override protected Map<String, String> filters() {
        return Map.of("planId", "r.plan_id", "operatorId", "c.actor_id", "status", STATUS);
    }

    @Override protected Set<String> statuses() { return Set.of("ENABLED", "DISABLED", "DELETED"); }

    @Override protected String hostCondition(boolean generation) {
        return """
                r.deleted=FALSE AND EXISTS (SELECT 1 FROM ai_ops_rule_instance b
                    WHERE b.rule_id=r.id AND b.plan_id=r.plan_id AND b.status<>'RETIRED' AND
                """ + host("b.agent_id", "b.generation", generation) + ")";
    }

    static Map<String, Object> snapshot(ResultSet row, int index) throws SQLException {
        var item = new LinkedHashMap<String, Object>();
        item.put("ref", "ops_rule:" + row.getLong("id"));
        item.put("planId", row.getLong("plan_id"));
        item.put("version", row.getLong("version"));
        item.put("probeRevision", row.getLong("probe_revision"));
        item.put("status", row.getString("rule_status"));
        item.put("locked", row.getBoolean("locked"));
        if (row.getObject("related_rule_id") != null) item.put("relatedRuleRef", "ops_rule:" + row.getLong("related_rule_id"));
        return item;
    }

    @Override protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        item.putAll(snapshot(row, 0));
        item.put("title", "Plan #" + row.getLong("plan_id") + " · Rule #" + id);
        operator(item, row.getObject("actor_id", Long.class), "RULE_VERSION_AUTHOR");
        item.put("changedAt", time(row, "changed_at"));
        item.put("action", code(row.getString("action"), CHANGES));
        if (!detail) return;
        var evidence = new Detail(item);
        if (item.get("changedAt") == null) evidence.missing("changedAt", "VERSION_CHANGE_NOT_RECORDED");
        var args = Map.of("id", id, "plan", row.getLong("plan_id"));
        evidence.related("instances", sql.query("""
                SELECT probe_id,generation,rule_version,status FROM ai_ops_rule_instance
                WHERE rule_id=:id AND plan_id=:plan ORDER BY probe_id DESC
                """ + PREVIEW_LIMIT, args, (rs, n) -> Map.of("probeRef", "monitor_probe:" + rs.getLong("probe_id"),
                "generation", rs.getLong("generation"), "ruleVersion", rs.getLong("rule_version"),
                "status", code(rs.getString("status"), INSTANCES))));
        evidence.related("changes", sql.query("""
                SELECT version,action,actor_id,changed_at FROM ai_ops_rule_change
                WHERE rule_id=:id ORDER BY version DESC
                """ + PREVIEW_LIMIT, args, MonitorReader::change));
        // A rule stores its threshold only inside the definition. No script, reason or custom unit is projected.
        var definition = parse(json, sql.queryForObject("""
                SELECT CASE WHEN CHAR_LENGTH(definition_json)<=65536 THEN definition_json END
                FROM ai_ops_rule WHERE id=:id AND plan_id=:plan
                """, args, String.class));
        var collector = code(definition.path("collector").textValue(), COLLECTORS);
        var comparator = code(definition.path("comparator").textValue(), COMPARATORS);
        var threshold = number(definition.path("threshold"));
        if ("UNKNOWN".equals(collector) || "UNKNOWN".equals(comparator) || threshold == null) {
            evidence.missing("condition", "RULE_CONDITION_UNAVAILABLE");
        } else {
            item.put("condition", Map.of("collector", collector, "comparator", comparator, "threshold", threshold));
        }
    }
}
