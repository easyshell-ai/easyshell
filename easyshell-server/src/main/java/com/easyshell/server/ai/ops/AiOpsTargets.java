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

import java.time.LocalDateTime;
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
        if (targets.size() > MAX_HOSTS) throw BusinessException.coded(409, "AI_OPS_TARGET_LIMIT");
        return targets;
    }

    boolean current(PlanInput plan, long actorId, String agentId, Long generation) {
        return agentId != null && generation != null && contains(plan, agentId)
                && acl.isActiveGeneration(actorId, agentId, generation);
    }

    record LinkedHost(long generation, LocalDateTime memberSince) {}

    /** Read projection for linked probes, even if the cluster has outgrown the reconciliation limit. */
    Map<String, LinkedHost> linkedHosts(AiOpsStore.PlanRow plan, List<String> hosts) {
        var definition = plan.definition();
        var joined = new AiOpsMembership(jdbc, definition).membershipSince(hosts);
        var members = "agent".equals(definition.targetType()) ? Set.copyOf(definition.targetIds()) : joined.keySet();
        var selected = hosts.stream().filter(host -> !host.isBlank() && members.contains(host))
                .collect(java.util.stream.Collectors.toSet());
        if (selected.isEmpty()) return Map.of();
        var linked = new TreeMap<String, LinkedHost>();
        for (var host : permissions.query(plan.actorId(), List.copyOf(selected))) {
            if (host.execute() && selected.contains(host.agentId())) {
                linked.put(host.agentId(), new LinkedHost(host.generation(), joined.get(host.agentId())));
            }
        }
        return linked;
    }

    /** The send claim already fences the host identity; never acquire a cluster parent lock here. */
    boolean lockSendTarget(PlanInput plan, long actorId, String agentId) {
        return lockSendTarget(plan, actorId, agentId, LocalDateTime.MAX);
    }

    boolean lockSendTarget(PlanInput plan, long actorId, String agentId, LocalDateTime boundAt) {
        return OpsAdmissionBusy.nowait(() -> !jdbc.queryForList(
                "SELECT id FROM sys_user WHERE id=? AND status=1 FOR UPDATE NOWAIT", Long.class, actorId).isEmpty()
                && new AiOpsMembership(jdbc, plan).lockForSend(agentId, boundAt));
    }

    private boolean contains(PlanInput plan, String agentId) {
        if ("agent".equals(plan.targetType())) return plan.targetIds().contains(agentId);
        return !currentClusters(plan, agentId).isEmpty();
    }

    Set<Long> currentClusters(PlanInput plan, String agentId) {
        if (!"cluster".equals(plan.targetType())) return Set.of();
        return memberships.findByAgentId(agentId).stream().filter(m -> agentId.equals(m.getAgentId())).map(m -> m.getClusterId())
                .filter(id -> plan.targetIds().contains(String.valueOf(id)))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
}
