package com.easyshell.server.monitor.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** One consistent read of membership, authenticated identities and their latest committed percentages. */
public final class MonitorPassiveScope {
    public static final int MAX_MEMBERS = 50;
    private static final String HOST_COLUMNS = """
            h.agent_id AS identity_id,h.generation,h.active,a.id AS host_id,a.lifecycle_state,a.status,
            a.metric_generation,a.metric_sample_id,a.metric_sampled_at,a.metric_received_at,a.cpu_usage,a.mem_usage
            """;

    private MonitorPassiveScope() {}

    /** Recheck the frozen run scope before delivery. Offline members remain in the denominator. */
    public static String current(JdbcTemplate jdbc, long clusterId) {
        return cluster(jdbc, clusterId).scope();
    }

    record Host(String agentId, long generation, LocalDateTime joinedAt, String sampleId,
                LocalDateTime sampledAt, LocalDateTime receivedAt, Double cpu, Double memory) {}
    record Cluster(String scope, int expected, List<Host> hosts) {}
    private record Row(long revision, Host host) {}

    static Map<String, Host> hosts(NamedParameterJdbcTemplate jdbc, Collection<String> ids) {
        var result = new HashMap<String, Host>();
        if (!ids.isEmpty()) {
            jdbc.query("""
                    SELECT %s FROM host_identity h JOIN agent a ON a.id=h.agent_id WHERE h.agent_id IN (:ids)
                    """.formatted(HOST_COLUMNS), Map.of("ids", ids), rs -> {
                String id = rs.getString("identity_id");
                result.put(id, host(rs, id, null));
            });
        }
        return result;
    }

    static Cluster cluster(JdbcTemplate jdbc, long clusterId) {
        var members = jdbc.query("""
                SELECT c.membership_revision,m.agent_id,m.created_at,%s
                FROM cluster c JOIN cluster_agent m ON m.cluster_id=c.id
                LEFT JOIN host_identity h ON h.agent_id=m.agent_id LEFT JOIN agent a ON a.id=h.agent_id
                WHERE c.id=? ORDER BY m.agent_id LIMIT ?
                """.formatted(HOST_COLUMNS), (rs, n) -> new Row(rs.getLong("membership_revision"),
                host(rs, rs.getString("agent_id"), rs.getObject("created_at", LocalDateTime.class))),
                clusterId, MAX_MEMBERS + 1);
        if (members.isEmpty()) return new Cluster(null, 0, List.of());
        if (members.size() > MAX_MEMBERS) {
            // Never compute a partial result from a truncated cluster.
            int count = jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent WHERE cluster_id=?",
                    Integer.class, clusterId);
            return new Cluster(null, count, List.of());
        }
        var hosts = members.stream().map(Row::host).toList();
        // The parent revision changes even if the exact same generation leaves and rejoins between ticks.
        var key = new StringBuilder().append(clusterId).append(':').append(members.get(0).revision());
        for (var host : hosts) {
            key.append('|').append(host.agentId().length()).append(':').append(host.agentId())
                    .append(':').append(host.generation()).append(':').append(host.joinedAt());
        }
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(key.toString().getBytes(StandardCharsets.UTF_8));
            return new Cluster(HexFormat.of().formatHex(bytes), hosts.size(), hosts);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static Host host(ResultSet rs, String id, LocalDateTime joinedAt) throws SQLException {
        boolean active = id.equals(rs.getString("identity_id")) && id.equals(rs.getString("host_id"))
                && rs.getBoolean("active") && !"DELETING".equals(rs.getString("lifecycle_state"));
        long generation = active ? rs.getLong("generation") : 0;
        if (generation <= 0 || generation != rs.getLong("metric_generation") || rs.getInt("status") != 1) {
            return new Host(id, generation, joinedAt, null, null, null, null, null);
        }
        return new Host(id, generation, joinedAt, rs.getString("metric_sample_id"),
                rs.getObject("metric_sampled_at", LocalDateTime.class),
                rs.getObject("metric_received_at", LocalDateTime.class),
                rs.getObject("cpu_usage", Double.class), rs.getObject("mem_usage", Double.class));
    }
}
