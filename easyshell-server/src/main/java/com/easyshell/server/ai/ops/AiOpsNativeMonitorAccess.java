package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;

import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;

/** Admission and completion fence for plan-owned native probes. Legacy manual probes have no owner fence. */
@Component
@RequiredArgsConstructor
public class AiOpsNativeMonitorAccess {
    private final AiOpsStore store;

    private record ProbeScope(String kind, String target, String config, boolean managed, Long actorId,
                              Long planId, Long ownedVersion, String endpoint, boolean retired, boolean linked) {}

    public boolean permits(long probeId, long probeVersion) {
        return permits(probeId, probeVersion, null);
    }

    boolean permitsForPlan(PlanRow plan, long probeId, long probeVersion) {
        return permits(probeId, probeVersion, plan);
    }

    private boolean permits(long probeId, long probeVersion, PlanRow projectedPlan) {
        var probe = store.optional("""
                SELECT p.kind,p.target,p.config_json,p.managed,p.created_by,m.plan_id,m.probe_version,m.endpoint,m.retired,
                    COALESCE(n.linked,FALSE) AS linked
                FROM monitor_probe p LEFT JOIN ai_ops_native_monitor m ON m.probe_id=p.id
                LEFT JOIN ai_ops_network_probe n ON n.probe_id=p.id AND n.plan_id=m.plan_id
                    AND n.agent_id IS NULL AND n.generation IS NULL
                WHERE p.id=? AND p.version=? AND p.retired_at IS NULL
                    AND p.target_agent_id IS NULL AND p.target_generation IS NULL
                """, (rs, n) -> new ProbeScope(rs.getString("kind"), rs.getString("target"),
                rs.getString("config_json"), rs.getBoolean("managed"), rs.getObject("created_by", Long.class),
                rs.getObject("plan_id", Long.class), rs.getObject("probe_version", Long.class),
                rs.getString("endpoint"), rs.getBoolean("retired"), rs.getBoolean("linked")), probeId, probeVersion)
                .orElse(null);
        if (probe == null || !MonitorObservation.NETWORK_KINDS.contains(probe.kind())) return false;
        if (!probe.managed()) return probe.planId() == null;
        if (probe.planId() == null || probe.retired() || !probe.linked()
                || !Objects.equals(probe.ownedVersion(), probeVersion)) return false;
        // Monitor already holds the probe row inside admission/completion. Do not wait behind
        // a plan mutation that is itself waiting to change this probe.
        boolean writeTransaction = TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly();
        var plan = projectedPlan != null ? projectedPlan
                : (writeTransaction ? store.lockPlanForSend(probe.planId()) : store.findPlan(probe.planId(), false)).orElse(null);
        if (plan == null || plan.id() != probe.planId() || !plan.enabled() || !Objects.equals(probe.actorId(), plan.actorId())) {
            return false;
        }
        if (store.optional("SELECT id FROM sys_user WHERE id=? AND status=1",
                (rs, n) -> rs.getLong(1), plan.actorId()).isEmpty()) return false;
        return matchesEndpoint(plan, probe.endpoint(), probe.kind(), probe.target(), probe.config());
    }

    boolean matchesEndpoint(PlanRow plan, String selection, String kind, String target, String configJson) {
        if (!plan.networkTargets().contains(selection)) return false;
        try {
            var endpoint = AiOpsNetworkEndpoint.parse(selection);
            if (!endpoint.supports(kind) || !endpoint.target().equals(target)) return false;
            JsonNode config = store.read(configJson, JsonNode.class);
            if (config != null && !config.isObject()) return false;
            return endpoint.port() == null ? config == null || config.isEmpty()
                    : config != null && config.size() == 1 && config.path("port").isIntegralNumber()
                    && config.path("port").canConvertToInt() && config.path("port").intValue() == endpoint.port();
        } catch (BusinessException | IllegalStateException invalid) {
            return false;
        }
    }
}
