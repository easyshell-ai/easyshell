package com.easyshell.server.ai.activity;

import com.easyshell.server.common.time.StorageTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Persisted fleet status, independent of the freshness of any individual sample. */
@Component
final class HostRecords extends InventoryRecords {
    static final String DOMAIN = "HOST";
    static final String PREFIX = "host";
    private static final String STATUS = """
            CASE a.status WHEN 0 THEN 'OFFLINE' WHEN 1 THEN 'ONLINE' WHEN 2 THEN 'UNSTABLE' ELSE 'UNKNOWN' END
            """;
    private final HostFactsProjection facts;

    HostRecords(JdbcTemplate jdbc, HostFactsProjection facts) {
        super(jdbc, DOMAIN, PREFIX, """
                agent a JOIN host_identity h ON h.agent_id=a.id AND h.active=1 AND h.generation>0
                LEFT JOIN resource_ai_agent r ON r.resource_type='HOST' AND r.resource_id=h.agent_id
                     AND r.resource_generation=h.generation
                """, digest(jdbc, "CONCAT(h.generation,'/',h.agent_id)"), null, STATUS + """
                 AS host_status,h.agent_id,h.generation,a.registered_at,a.registered_epoch_ms,
                a.last_heartbeat,a.last_heartbeat_epoch_ms,a.cpu_cores,a.mem_total,a.lifecycle_state,
                r.id AS ai_id,r.archived,r.created_at AS ai_created,
                a.metric_generation,a.metric_sampled_at,a.metric_received_at,
                CASE WHEN CHAR_LENGTH(TRIM(a.metric_sample_id))>0 THEN 1 ELSE 0 END AS has_sample,
                a.cpu_usage,a.mem_usage,a.disk_usage,CAST(:asOf AS DATETIME(6)) AS read_at
                """);
        this.facts = facts;
    }

    @Override protected boolean textualId() { return true; }
    @Override protected Set<String> statuses() { return Set.of("ONLINE", "OFFLINE", "UNSTABLE", "UNKNOWN"); }
    @Override protected Map<String, String> filters() { return Map.of("status", STATUS); }
    @Override protected String hostCondition(boolean generation) {
        return target("h.agent_id", "h.generation", generation);
    }

    @Override
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        var stale = ((LocalDateTime) params.getValue("asOf")).minusSeconds(90);
        params.addValue("stale", stale).addValue("staleEpoch", StorageTime.instant(stale).toEpochMilli());
        return sql.queryForObject("""
                SELECT COUNT(*),COUNT(CASE WHEN a.status=1 THEN 1 END),COUNT(CASE WHEN a.status=0 THEN 1 END),
                       COUNT(CASE WHEN a.status=2 THEN 1 END),COUNT(CASE WHEN a.status NOT IN (0,1,2) THEN 1 END),
                       COUNT(CASE WHEN a.last_heartbeat_epoch_ms IS NULL AND a.last_heartbeat IS NULL THEN 1 END),
                       COUNT(CASE WHEN r.archived=FALSE THEN 1 END),
                       COUNT(CASE WHEN a.last_heartbeat_epoch_ms<=:staleEpoch OR
                                  (a.last_heartbeat_epoch_ms IS NULL AND a.last_heartbeat<=:stale) THEN 1 END)
                """ + scopedFrom, params, (rs, n) -> Map.of("total", rs.getLong(1), "online", rs.getLong(2),
                "offline", rs.getLong(3), "unstable", rs.getLong(4), "unknown", rs.getLong(5),
                "missingHeartbeat", rs.getLong(6), "aiIdentities", rs.getLong(7), "staleHeartbeat", rs.getLong(8)));
    }

    @Override
    public Page search(SiteReadContext context, SiteQuery query, SiteQuery.Window window, Position after) {
        var page = super.search(context, query, window, after);
        var missing = new LinkedHashMap<String, String>();
        if (page.counts().get("missingHeartbeat") > 0) missing.put("lastHeartbeatAt", "NOT_RECORDED");
        if (page.counts().get("unknown") > 0) missing.put("status", "UNKNOWN_STATUS");
        return new Page(page.counts(), page.items(), page.next(), missing);
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String agent = row.getString("agent_id");
        String host = identifier(agent);
        long generation = row.getLong("generation");
        Instant now = instant(row, "read_at");
        Instant heartbeat = observed(row, "last_heartbeat_epoch_ms", "last_heartbeat");
        Instant registered = observed(row, "registered_epoch_ms", "registered_at");
        String aiId = row.getString("ai_id");
        item.put("title", host == null ? item.get("ref") : host + " · " + generation);
        item.put("hostId", host);
        item.put("generation", generation);
        item.put("status", code(row.getString("host_status"), statuses()));
        item.put("deleting", "DELETING".equals(row.getString("lifecycle_state")));
        item.put("lastHeartbeatAt", heartbeat == null ? null : heartbeat.toString());
        item.put("heartbeatState", heartbeat == null ? "NOT_RECORDED" : heartbeat.isAfter(now) ? "CLOCK_SKEW"
                : !heartbeat.isAfter(now.minusSeconds(90)) ? "STALE" : "RECENT");
        item.put("registeredAt", registered == null ? null : registered.toString());
        item.put("aiIdentity", aiId == null ? "NOT_RECORDED" : row.getBoolean("archived") ? "ARCHIVED" : "PRESENT");
        if (!detail) return;

        var missing = new LinkedHashMap<String, String>();
        if (host == null) missing.put("hostId", "REDACTED");
        if (heartbeat == null) missing.put("lastHeartbeatAt", "NOT_RECORDED");
        if (registered == null) missing.put("registeredAt", "NOT_RECORDED");
        if ("PRESENT".equals(item.get("aiIdentity"))) {
            item.put("aiAgentId", identifier(aiId));
            item.put("aiCreatedAt", time(row, "ai_created"));
        }
        if (row.getInt("cpu_cores") > 0) item.put("cpuCores", row.getInt("cpu_cores"));
        if (row.getLong("mem_total") > 0) item.put("memoryTotal", row.getLong("mem_total"));
        metrics(row, generation, now, item, missing);
        var params = Map.<String, Object>of("agent", agent, "generation", generation, "asOf", StorageTime.encode(now));
        installation(params, item, missing);
        facts.add(sql, params, now, item, missing);
        partial(item, missing);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        return StorageTime.instant(row.getObject(column, LocalDateTime.class));
    }

    private static Instant observed(ResultSet row, String epoch, String legacy) throws SQLException {
        Long millis = row.getObject(epoch, Long.class);
        return millis == null ? instant(row, legacy) : Instant.ofEpochMilli(millis);
    }

    private static void metrics(ResultSet row, long generation, Instant now, Map<String, Object> item,
                                Map<String, String> missing) throws SQLException {
        Instant sampled = instant(row, "metric_sampled_at");
        Instant received = instant(row, "metric_received_at");
        if (generation != row.getLong("metric_generation") || !row.getBoolean("has_sample")
                || sampled == null || received == null) {
            missing.put("metrics", "NO_GENERATION_SAMPLE");
            return;
        }
        item.put("sampledAt", sampled.toString());
        item.put("receivedAt", received.toString());
        if (received.isAfter(now) || sampled.isAfter(received.plusSeconds(5))) {
            missing.put("metrics", "CLOCK_SKEW");
            return;
        }
        if (!sampled.isAfter(now.minusSeconds(90)) || !received.isAfter(now.minusSeconds(90))) {
            missing.put("metrics", "STALE");
            return;
        }
        for (String metric : Set.of("cpu", "mem", "disk")) {
            Double value = row.getObject(metric + "_usage", Double.class);
            if (value != null && value >= 0 && value <= 100) item.put(metric + "Percent", value);
            else missing.put(metric + "Percent", "NOT_RECORDED");
        }
    }

    private void installation(Map<String, Object> params, Map<String, Object> item, Map<String, String> missing) {
        // A completed bootstrap and a verified managed deployment are separate operator roles.
        // Neither the current viewer nor a later credential editor is the owner of a host.
        var installs = sql.query("""
                SELECT s.initiated_by,s.completed_at FROM agent_bootstrap_session s
                 WHERE s.agent_id=:agent AND s.generation=:generation AND s.operation='INSTALL'
                   AND s.status='COMPLETED' AND s.completed_at<=:asOf LIMIT 2
                """, params, (rs, n) -> Map.of("initiatedBy", rs.getLong("initiated_by"),
                "completedAt", time(rs, "completed_at")));
        if (installs.size() == 1) item.put("bootstrap", installs.get(0));
        else missing.put("bootstrap", installs.isEmpty() ? "NOT_RECORDED" : "AMBIGUOUS");

        var verified = sql.query("""
                SELECT p.initiated_by,p.operation,m.registration_verified_at
                  FROM host_managed_install m JOIN host_provision_attempt p
                    ON p.id=m.attempt_id AND p.credential_id=m.credential_id AND p.target_revision=m.target_revision
                  LEFT JOIN agent_bootstrap_session s ON s.id=p.bootstrap_session_id
                 WHERE m.agent_id=:agent AND m.lifecycle='INSTALLED' AND m.registration_verified_at<=:asOf
                   AND p.operation IN ('INSTALL','TAKEOVER') AND p.status='INSTALLED_VERIFIED'
                   AND (p.bootstrap_session_id IS NULL OR s.agent_id=m.agent_id)
                   AND COALESCE(s.generation,1)=:generation LIMIT 2
                """, params, (rs, n) -> Map.of("initiatedBy", rs.getLong("initiated_by"),
                "operation", code(rs.getString("operation"), Set.of("INSTALL", "TAKEOVER")),
                "verifiedAt", time(rs, "registration_verified_at")));
        if (verified.size() == 1) item.put("managedInstall", verified.get(0));
        else if (!verified.isEmpty()) missing.put("managedInstall", "AMBIGUOUS");
    }
}
