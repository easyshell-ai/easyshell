package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.HostPermissionQueryVO;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostPermissionQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.easyshell.server.ai.ops.AiOpsModels.PlanInput;

@Component
@RequiredArgsConstructor
class AiOpsTargets {
    static final int MAX_HOSTS = 50;
    private final ClusterAgentRepository memberships;
    private final HostAclService acl;
    private final HostPermissionQueryService permissions;
    private final UserRepository users;
    private final JdbcTemplate jdbc;

    boolean actorActive(long actorId) {
        return users.findById(actorId).filter(u -> Integer.valueOf(1).equals(u.getStatus())).isPresent();
    }

    Map<String, Long> generations(PlanInput plan, long actorId) {
        if (plan.targetType() == null || !actorActive(actorId)) return Map.of();
        boolean explicit = "agent".equals(plan.targetType());
        var requested = explicit ? Set.copyOf(plan.targetIds()) : Set.<String>of();
        List<HostPermissionQueryVO> candidates = switch (plan.targetType()) {
            case "agent" -> permissions.query(actorId, plan.targetIds());
            case "cluster" -> permissions.queryClusters(actorId,
                    plan.targetIds().stream().map(Long::valueOf).toList(), MAX_HOSTS + 1);
            default -> List.of();
        };
        var targets = new TreeMap<String, Long>();
        for (var host : candidates) {
            // A case-insensitive database match must not add an unrequested host.
            if (explicit && !requested.contains(host.agentId())) continue;
            if (host.execute()) targets.put(host.agentId(), host.generation());
        }
        if (targets.size() > MAX_HOSTS) throw new BusinessException(409, "AI_OPS_TARGET_LIMIT");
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
