package com.easyshell.server.ai.ops;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/** Current plan admission for a managed collector, checked independently from script and dispatch evidence. */
@Component
@RequiredArgsConstructor
public class AiOpsManagedProbeAccess {
    private final AiOpsStore store;
    private final AiOpsTargets targets;

    public boolean permits(long probeId, long probeVersion, long actorId, String agentId, long generation) {
        return permits(probeId, probeVersion, actorId, agentId, generation, false);
    }

    public boolean permitsAtSend(long probeId, long probeVersion, long actorId, String agentId, long generation) {
        return permits(probeId, probeVersion, actorId, agentId, generation, true);
    }

    private boolean permits(long probeId, long probeVersion, long actorId, String agentId, long generation, boolean sending) {
        record Grant(long planId, String agent, String target, LocalDateTime createdAt) {}
        var grant = store.optional("""
                SELECT i.plan_id,i.agent_id,p.target_agent_id,p.created_at
                FROM ai_ops_rule_instance i JOIN ai_ops_rule r ON r.id=i.rule_id JOIN monitor_probe p ON p.id=i.probe_id
                WHERE i.probe_id=? AND p.version=? AND p.created_by=? AND i.agent_id=? AND i.generation=?
                    AND r.plan_id=i.plan_id AND r.deleted=FALSE AND i.status IN ('ACTIVE','PAUSED')
                    AND r.probe_revision=i.rule_version AND p.target_generation=i.generation
                    AND p.kind='SHELL' AND p.managed=TRUE AND p.retired_at IS NULL
                """, (rs, n) -> new Grant(rs.getLong(1), rs.getString(2), rs.getString(3), AiOpsStore.time(rs, "created_at")),
                probeId, probeVersion, actorId, agentId, generation).orElse(null);
        if (grant == null || agentId == null || !agentId.equals(grant.agent()) || !agentId.equals(grant.target())) return false;
        var plan = (sending ? store.lockCollectorPlan(grant.planId()) : store.findPlan(grant.planId(), false)).orElse(null);
        if (plan == null || !plan.enabled() || plan.actorId() != actorId
                || !targets.current(plan.definition(), actorId, agentId, generation)) return false;
        return sending ? targets.lockSendTarget(plan.definition(), actorId, agentId, grant.createdAt())
                : new AiOpsMembership(store.jdbc, plan.definition()).covers(agentId, grant.createdAt());
    }
}
