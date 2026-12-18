package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

/** One applied change per batch and target, dated at commit, never at preview or enqueue time. */
@Component
final class ClusterChangeRecords extends InventoryRecords {
    static final String DOMAIN = "CLUSTER_CHANGE";
    static final String PREFIX = "cluster_change";
    private static final Set<String> SOURCES = Set.of("OS_RELEASE", "DPKG", "SYSTEMD", "DOCKER", "TAG", "SHELL",
            "OS", "CAPACITY");
    private static final Set<String> REASONS = Set.of("DISTRIBUTION_UBUNTU", "DISTRIBUTION_OTHER",
            "MYSQL_SERVER_INSTALLED", "MYSQL_SERVER_NOT_INSTALLED", "MYSQL_SYSTEMD_RUNNING", "MYSQL_SYSTEMD_NOT_RUNNING",
            "MYSQL_DOCKER_RUNNING", "MYSQL_DOCKER_NOT_RUNNING", "TAG_PRESENT", "TAG_ABSENT", "CONDITION_MATCHED",
            "CONDITION_NOT_MATCHED", "SHELL_MATCH", "SHELL_MISS");

    ClusterChangeRecords(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, """
                cluster_rule_batch b JOIN cluster_rule_batch_target t ON t.batch_id=b.id
                """, digest(jdbc, "CONCAT(t.batch_id,'/',t.generation,'/',t.agent_id)"), "b.finished_at", """
                b.id AS batch_id,b.cluster_id,b.rule_version,b.membership_revision,b.trigger_type,
                b.queued_at,b.executor_id,b.requested_by,t.agent_id,t.generation,t.impact,t.decision,
                t.source,t.reason,t.observed_at,t.member_before,t.pinned
                """);
    }

    @Override protected boolean textualId() { return true; }
    @Override protected String condition() {
        return "b.status='APPLIED' AND b.finished_at IS NOT NULL AND b.finished_at<=:asOf AND t.impact IN ('ADD','REMOVE')";
    }
    @Override protected Set<String> statuses() { return Set.of("ADD", "REMOVE"); }
    @Override protected Map<String, String> filters() { return Map.of("status", "t.impact", "operatorId", "b.requested_by"); }
    @Override protected String hostCondition(boolean generation) {
        return target("t.agent_id", "t.generation", generation);
    }

    @Override
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return sql.queryForObject("""
                SELECT COUNT(*),COUNT(CASE WHEN t.impact='ADD' THEN 1 END),COUNT(CASE WHEN t.impact='REMOVE' THEN 1 END),
                       COUNT(DISTINCT b.id),COUNT(DISTINCT b.cluster_id)
                """ + scopedFrom, params, (rs, n) -> Map.of("total", rs.getLong(1), "added", rs.getLong(2),
                "removed", rs.getLong(3), "batches", rs.getLong(4), "clusters", rs.getLong(5)));
    }

    @Override
    protected Map<String, String> missing(SiteQuery query) {
        return Map.of("manualMembershipChanges", "NO_COMPLETE_MEMBERSHIP_SNAPSHOTS");
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("cluster_id");
        String impact = code(row.getString("impact"), statuses());
        String host = identifier(row.getString("agent_id"));
        item.put("title", "Cluster #" + id + " · " + impact + (host == null ? "" : " · " + host));
        item.put("status", impact);
        item.put("hostId", host);
        item.put("generation", row.getLong("generation"));
        item.put("clusterId", id);
        item.put("batchId", row.getLong("batch_id"));
        item.put("ruleVersion", row.getLong("rule_version"));
        item.put("membershipRevision", row.getObject("membership_revision", Long.class));
        item.put("triggerKind", code(row.getString("trigger_type"), ClusterRecords.TRIGGERS));
        item.put("operatedBy", row.getObject("requested_by", Long.class));
        item.put("executionPrincipal", row.getLong("executor_id"));
        item.put("appliedAt", item.get("startedAt"));
        if (!detail) return;
        item.put("queuedAt", time(row, "queued_at"));
        item.put("memberBefore", row.getBoolean("member_before"));
        item.put("pinned", row.getBoolean("pinned"));
        item.put("decision", code(row.getString("decision"), Set.of("MATCH", "MISS", "UNKNOWN")));
        item.put("source", code(row.getString("source"), SOURCES));
        item.put("reason", code(row.getString("reason"), REASONS));
        item.put("observedAt", time(row, "observed_at"));
        if ("UNKNOWN".equals(item.get("reason"))) partial(item, Map.of("reason", "UNAVAILABLE"));
    }
}
