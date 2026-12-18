package com.easyshell.server.ai.ops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.easyshell.server.ai.ops.AiOpsModels.PlanInput;
import static com.easyshell.server.ai.ops.AiOpsStore.time;

/** Membership continuity supplements, never replaces, the current account and exact generation checks. */
record AiOpsMembership(JdbcTemplate jdbc, PlanInput plan) {
    Map<String, LocalDateTime> membershipSince(Collection<String> agents) {
        return membershipSince(agents, "");
    }

    // Pin the surviving membership itself on admission, not a cluster parent or a plan-wide revision.
    // A locking read also sees a removal committed after the caller's first repeatable read.
    Map<String, LocalDateTime> authoritySince(Collection<String> agents) {
        return membershipSince(agents, TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ? "" : " FOR UPDATE");
    }

    boolean covers(String agent, LocalDateTime boundAt) {
        if (!"cluster".equals(plan.targetType())) return true;
        return agent != null && boundAt != null && !authoritySince(List.of(agent))
                .getOrDefault(agent, LocalDateTime.MAX).isAfter(boundAt);
    }

    boolean lockForSend(String agent, LocalDateTime boundAt) {
        if ("agent".equals(plan.targetType())) return plan.targetIds().contains(agent);
        var joined = membershipSince(List.of(agent), " FOR UPDATE SKIP LOCKED").get(agent);
        return joined != null && !joined.isAfter(boundAt);
    }

    private Map<String, LocalDateTime> membershipSince(Collection<String> agents, String lock) {
        if (agents.isEmpty() || !"cluster".equals(plan.targetType()) || plan.targetIds().isEmpty()) return Map.of();
        var membership = new HashMap<String, LocalDateTime>();
        var clusters = plan.targetIds().stream().map(Long::valueOf).toList();
        new NamedParameterJdbcTemplate(jdbc).query("""
                SELECT agent_id,created_at FROM cluster_agent
                WHERE cluster_id IN (:clusters) AND agent_id IN (:hosts) ORDER BY cluster_id,agent_id
                """ + lock, Map.of("clusters", clusters, "hosts", agents), rs -> {
            // Keep exact Java keys even on a case-insensitive collation. An undated legacy row
            // predates timestamped membership writes; removing it also removes that coverage.
            var joined = time(rs, "created_at");
            membership.merge(rs.getString("agent_id"), joined == null ? LocalDateTime.MIN : joined,
                    (a, b) -> a.isBefore(b) ? a : b);
        });
        return membership;
    }
}
