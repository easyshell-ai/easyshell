package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static com.easyshell.server.ai.ops.AiOpsModels.PlanInput;

@Component
@RequiredArgsConstructor
class AiOpsTargets {
    static final int MAX_HOSTS = 50;
    private final ClusterAgentRepository memberships;
    private final HostAclService acl;
    private final HostIdentityService identities;
    private final UserRepository users;
    private final JdbcTemplate jdbc;

    boolean actorActive(long actorId) {
        return users.findById(actorId).filter(u -> Integer.valueOf(1).equals(u.getStatus())).isPresent();
    }

    Map<String, Long> generations(PlanInput plan, long actorId) {
        if (!actorActive(actorId)) return Map.of();
        var candidates = new TreeSet<String>();
        if ("agent".equals(plan.targetType())) {
            candidates.addAll(plan.targetIds());
        } else if ("cluster".equals(plan.targetType())) {
            for (String id : plan.targetIds()) {
                memberships.findByClusterId(Long.valueOf(id)).forEach(m -> candidates.add(m.getAgentId()));
            }
        }
        var targets = new TreeMap<String, Long>();
        Set<String> accessible = acl.requireActiveAgentIds(actorId);
        candidates.retainAll(accessible);
        if (candidates.size() > MAX_HOSTS) throw new BusinessException(409, "AI_OPS_TARGET_LIMIT");
        candidates.forEach(id -> identities.activeGeneration(id).ifPresent(generation -> targets.put(id, generation)));
        return targets;
    }

    boolean current(PlanInput plan, long actorId, String agentId, Long generation) {
        return agentId != null && generation != null && contains(plan, agentId)
                && acl.isActiveGeneration(actorId, agentId, generation);
    }

    /** The send claim already fences the host identity; never acquire a cluster parent lock here. */
    boolean lockSendTarget(PlanInput plan, long actorId, String agentId) {
        if (jdbc.queryForList("SELECT id FROM sys_user WHERE id=? AND status=1 FOR UPDATE SKIP LOCKED",
                Long.class, actorId).isEmpty()) return false;
        if ("agent".equals(plan.targetType())) return plan.targetIds().contains(agentId);
        return plan.targetIds().stream().map(Long::valueOf).sorted().anyMatch(cluster ->
                !jdbc.queryForList("""
                        SELECT cluster_id FROM cluster_agent
                        WHERE cluster_id=? AND agent_id=? FOR UPDATE SKIP LOCKED
                        """, Long.class, cluster, agentId).isEmpty());
    }

    private boolean contains(PlanInput plan, String agentId) {
        if ("agent".equals(plan.targetType())) return plan.targetIds().contains(agentId);
        return !currentClusters(plan, agentId).isEmpty();
    }

    Set<Long> currentClusters(PlanInput plan, String agentId) {
        if (!"cluster".equals(plan.targetType())) return Set.of();
        return memberships.findByAgentId(agentId).stream().map(m -> m.getClusterId())
                .filter(id -> plan.targetIds().contains(String.valueOf(id)))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
}
