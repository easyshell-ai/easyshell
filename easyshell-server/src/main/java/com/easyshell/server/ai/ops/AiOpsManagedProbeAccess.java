package com.easyshell.server.ai.ops;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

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
        return store.optional("""
                SELECT i.plan_id
                FROM ai_ops_rule_instance i JOIN ai_ops_rule r ON r.id=i.rule_id JOIN monitor_probe p ON p.id=i.probe_id
                WHERE i.probe_id=? AND p.version=? AND p.created_by=? AND i.agent_id=? AND i.generation=?
                    AND r.deleted=FALSE AND i.status IN ('ACTIVE','PAUSED') AND r.probe_revision=i.rule_version
                    AND p.managed=TRUE AND p.retired_at IS NULL
                """, (rs, n) -> rs.getLong(1), probeId, probeVersion, actorId, agentId, generation)
                .flatMap(planId -> sending ? store.lockPlanForSend(planId)
                        : java.util.Optional.of(store.plan(planId, false)))
                .filter(plan -> plan.enabled() && plan.actorId() == actorId
                        && targets.current(plan.definition(), actorId, agentId, generation)
                        && (!sending || targets.lockSendTarget(plan.definition(), actorId, agentId))).isPresent();
    }
}
