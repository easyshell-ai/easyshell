package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** cluster_agent has no generation column. Only current, live members are resolved here. */
@Component
final class ClusterRecords extends InventoryRecords {
    static final String DOMAIN = "CLUSTER";
    static final String PREFIX = "cluster";
    static final Set<String> TRIGGERS = Set.of("PUBLISH", "SCHEDULE", "MANUAL", "RETRY");
    private static final Set<String> BATCHES = Set.of("QUEUED", "SYNCING", "APPLYING", "APPLIED",
            "FAILED", "SUPERSEDED", "CANCELLED");
    private static final String MEMBERS = """
            FROM cluster_agent m JOIN host_identity h ON h.agent_id=m.agent_id AND h.active=1 AND h.generation>0
                 JOIN agent a ON a.id=h.agent_id
            """;
    private static final String STATUS = "COALESCE(r.status,'MANUAL')";

    ClusterRecords(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, """
                cluster c LEFT JOIN cluster_rule_current r ON r.cluster_id=c.id
                LEFT JOIN cluster_rule_version v ON v.cluster_id=r.cluster_id AND v.rule_version=r.rule_version
                """, "c.id", null, """
                c.name,c.created_by,c.created_at,c.membership_revision,r.rule_version,r.executor_id,r.next_refresh_at,
                v.created_by AS rule_author,v.created_at AS published_at,
                """ + STATUS + " AS cluster_status,(SELECT COUNT(*) " + MEMBERS + " WHERE m.cluster_id=c.id) AS member_count");
    }

    @Override protected Set<String> statuses() { return Set.of("MANUAL", "ENABLED", "PAUSED", "NEEDS_ATTENTION"); }
    @Override protected Map<String, String> filters() { return Map.of("status", STATUS); }
    @Override protected String hostCondition(boolean generation) {
        return "EXISTS (SELECT 1 " + MEMBERS + " WHERE m.cluster_id=c.id AND "
                + target("m.agent_id", "h.generation", generation) + ")";
    }

    @Override
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return sql.queryForObject("""
                SELECT COUNT(*),COUNT(r.cluster_id),COUNT(CASE WHEN r.status='PAUSED' THEN 1 END),
                       COUNT(CASE WHEN r.status='NEEDS_ATTENTION' THEN 1 END)
                """ + scopedFrom, params, (rs, n) -> Map.of("total", rs.getLong(1), "ruleBased", rs.getLong(2),
                "manual", rs.getLong(1) - rs.getLong(2), "paused", rs.getLong(3), "needsAttention", rs.getLong(4)));
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long cluster = row.getLong("site_id");
        Long rule = row.getObject("rule_version", Long.class);
        item.put("title", name(row.getString("name"), "Cluster #" + cluster));
        item.put("status", code(row.getString("cluster_status"), statuses()));
        item.put("createdBy", row.getObject("created_by", Long.class));
        item.put("membershipRevision", row.getLong("membership_revision"));
        item.put("memberCount", row.getLong("member_count"));
        item.put("ruleVersion", rule);
        if (!detail) return;
        item.put("createdAt", time(row, "created_at"));
        var missing = new LinkedHashMap<String, String>();
        var params = Map.of("cluster", cluster, "size", DETAIL_LIMIT + 1);
        var members = sql.query("SELECT m.agent_id,h.generation,p.pinned_at,p.pinned_by " + MEMBERS + """
                LEFT JOIN cluster_rule_pin p ON p.cluster_id=m.cluster_id AND p.agent_id=m.agent_id
                 WHERE m.cluster_id=:cluster ORDER BY m.agent_id LIMIT :size
                """, params, (rs, n) -> {
            var member = new LinkedHashMap<String, Object>();
            member.put("hostId", identifier(rs.getString("agent_id")));
            member.put("generation", rs.getLong("generation"));
            member.put("pinned", rs.getObject("pinned_by") != null);
            if (rs.getObject("pinned_by") != null) {
                member.put("pinnedBy", rs.getLong("pinned_by"));
                member.put("pinnedAt", time(rs, "pinned_at"));
            }
            return member;
        });
        bounded(item, "currentMembers", members, missing);
        if (rule != null) {
            item.put("ruleCreatedBy", row.getLong("rule_author"));
            item.put("rulePublishedAt", time(row, "published_at"));
            item.put("executionPrincipal", row.getLong("executor_id"));
            item.put("nextRefreshAt", time(row, "next_refresh_at"));
            var batches = sql.query("""
                    SELECT id,rule_version,trigger_type,status,requested_by,executor_id,queued_at,finished_at,
                           membership_revision,count_add,count_remove,count_retain,count_unknown
                      FROM cluster_rule_batch WHERE cluster_id=:cluster ORDER BY id DESC LIMIT :size
                    """, params, (rs, n) -> batch(rs));
            bounded(item, "ruleBatches", batches, missing);
            if (batches.isEmpty()) missing.put("ruleBatches", "NOT_RECORDED");
        }
        missing.put("membershipHistory", "NO_COMPLETE_MEMBERSHIP_SNAPSHOTS");
        partial(item, missing);
    }

    private static Map<String, Object> batch(ResultSet row) throws SQLException {
        var batch = new LinkedHashMap<String, Object>();
        String status = code(row.getString("status"), BATCHES);
        batch.put("batchId", row.getLong("id"));
        batch.put("ruleVersion", row.getLong("rule_version"));
        batch.put("triggerKind", code(row.getString("trigger_type"), TRIGGERS));
        batch.put("requestedBy", row.getObject("requested_by", Long.class));
        batch.put("executionPrincipal", row.getLong("executor_id"));
        batch.put("status", status);
        batch.put("queuedAt", time(row, "queued_at"));
        batch.put("finishedAt", time(row, "finished_at"));
        if ("APPLIED".equals(status)) {
            batch.put("membershipRevision", row.getObject("membership_revision", Long.class));
            batch.put("added", row.getObject("count_add", Integer.class));
            batch.put("removed", row.getObject("count_remove", Integer.class));
            batch.put("retained", row.getObject("count_retain", Integer.class));
            batch.put("unknown", row.getObject("count_unknown", Integer.class));
        }
        return batch;
    }
}
