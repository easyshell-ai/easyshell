package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable, bounded, cluster-wide budgets; unavailable storage never allows bootstrap. */
@Service
public class AgentIdentityRateLimit {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    public AgentIdentityRateLimit(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public void acquire(String agentId, String peer) {
        Boolean allowed = transaction.execute(status -> {
            // Always lock global first, then peer, then identity: no attacker-controlled lock order.
            boolean global = take(0, 600);
            boolean remote = take(1 + Math.floorMod(java.util.Objects.hashCode(peer), 64), 60);
            boolean agent = take(65 + Math.floorMod(java.util.Objects.hashCode(agentId), 64), 30);
            return global && remote && agent;
        });
        if (!Boolean.TRUE.equals(allowed)) throw new BusinessException(429, "Agent identity request limit exceeded");
    }
    private boolean take(int id, int limit) {
        jdbc.update("INSERT INTO agent_identity_rate_limit (bucket_id, window_start, attempts) VALUES (?, CURRENT_TIMESTAMP(6), 0) "
                + "ON DUPLICATE KEY UPDATE bucket_id = bucket_id", id);
        var row = jdbc.queryForObject("SELECT TIMESTAMPDIFF(SECOND, window_start, CURRENT_TIMESTAMP(6)), attempts "
                        + "FROM agent_identity_rate_limit WHERE bucket_id = ? FOR UPDATE",
                (rs, n) -> new Window(rs.getLong(1), rs.getInt(2)), id);
        boolean reset = row.ageSeconds() >= 60;
        int attempts = reset ? 0 : row.attempts();
        jdbc.update("UPDATE agent_identity_rate_limit SET window_start = CASE WHEN ? THEN CURRENT_TIMESTAMP(6) ELSE window_start END, "
                        + "attempts = ? WHERE bucket_id = ?", reset, Math.min(attempts + 1, limit + 1), id);
        return attempts < limit;
    }
    private record Window(long ageSeconds, int attempts) { }
}
