package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorProbeService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.Objects;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static com.easyshell.server.ai.ops.AiOpsStore.*;

@Component
@RequiredArgsConstructor
class AiOpsRuleReconciler {
    private static final Logger log = LoggerFactory.getLogger(AiOpsRuleReconciler.class);
    static final String METRIC = "value";
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final ObjectProvider<MonitorProbeService> monitors;
    private final TransactionTemplate transactions;
    private final AiOpsNativeMonitors nativeMonitors;

    private record Retirement(Instance instance, boolean outsidePlan) {}

    @Scheduled(fixedDelayString = "${easyshell.ai.ops.reconcile-ms:5000}", initialDelay = 5000)
    public void sweep() {
        var plans = store.jdbc.queryForList("""
                SELECT id FROM ai_ops_plan
                WHERE enabled=TRUE OR reconciled_at IS NULL
                ORDER BY CASE WHEN reconciled_at IS NULL THEN 0 ELSE 1 END,reconciled_at,id LIMIT 16
                """, Long.class);
        for (long id : plans) {
            LocalDateTime started = LocalDateTime.now();
            try {
                reconcile(id);
            } catch (RuntimeException error) {
                store.jdbc.update("""
                        UPDATE ai_ops_plan SET reconciliation_error='AI_OPS_RECONCILIATION_FAILED',
                            reconciled_at=CURRENT_TIMESTAMP(6)
                        WHERE id=? AND (reconciled_at IS NULL OR reconciled_at<=?)
                        """, id, started);
                log.warn("AI ops reconciliation failed plan={}", id, error);
            }
        }
    }

    void reconcile(long planId) {
        transactions.executeWithoutResult(status -> reconcile(store.plan(planId, true)));
    }

    void reconcile(PlanRow plan) {
        Map<String, Long> hosts = Map.of();
        String error = null;
        if (plan.enabled()) {
            if (!targets.actorActive(plan.actorId())) {
                error = "AI_OPS_ACTOR_INACTIVE";
            } else {
                try {
                    hosts = targets.generations(plan.definition(), plan.actorId());
                } catch (BusinessException limit) {
                    if (!"AI_OPS_TARGET_LIMIT".equals(limit.getMessage())) throw limit;
                    error = limit.getMessage();
                }
            }
        }
        var retirements = new ArrayList<Retirement>();
        var rules = store.rules(plan.id(), true);
        if (!rules.isEmpty()) {
            var instances = store.reconciliationInstances(plan.id(), hosts.keySet());
            for (RuleRow rule : rules) {
                reconcileRule(plan, rule, hosts, instances.getOrDefault(rule.id(), Map.of()), retirements);
            }
        }
        nativeMonitors.reconcile(plan);
        reconcileNetwork(plan);
        // Linked probes can share an incident. Finish taking probe locks before touching
        // incident rows; a completion never needs its sibling's monitor lock.
        for (Retirement retirement : retirements) {
            var instance = retirement.instance();
            if (retirement.outsidePlan()) {
                store.retireHost(plan.id(), instance.agentId(), instance.generation());
            } else {
                store.retireManaged(plan.id(), instance.probeId());
            }
        }
        store.jdbc.update("""
                UPDATE ai_ops_plan SET reconciliation_error=?,reconciled_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, error, plan.id());
    }

    private void reconcileRule(PlanRow plan, RuleRow rule, Map<String, Long> hosts, Map<String, Instance> existing,
                               List<Retirement> retirements) {
        String pinnedHost = rule.definition().agentId();
        Map<String, Long> desired = rule.deleted() ? Map.of() : pinnedHost == null ? hosts
                : hosts.containsKey(pinnedHost) ? Map.of(pinnedHost, hosts.get(pinnedHost)) : Map.of();
        for (Instance instance : existing.values()) {
            if (!Objects.equals(desired.get(instance.agentId()), instance.generation())) {
                if (!"RETIRED".equals(instance.status())) {
                    retire(plan, rule.id(), instance);
                    retirements.add(new Retirement(instance,
                            !Objects.equals(hosts.get(instance.agentId()), instance.generation())));
                }
            }
        }
        for (var target : desired.entrySet()) {
            Instance instance = existing.get(target.getKey());
            syncInstance(plan, rule, target.getKey(), target.getValue(), instance, retirements);
        }
    }

    private void retire(PlanRow plan, long ruleId, Instance instance) {
        monitors.getObject().retireManaged(instance.probeId());
        store.initializeSignal(plan.id(), plan.version(), instance.probeId());
        store.jdbc.update("""
                UPDATE ai_ops_rule_instance SET status='RETIRED' WHERE rule_id=? AND agent_id=?
                """, ruleId, instance.agentId());
    }

    private void syncInstance(PlanRow plan, RuleRow rule, String agent, long generation, Instance old,
                              List<Retirement> retirements) {
        boolean create = old == null || "RETIRED".equals(old.status()) || old.generation() != generation;
        boolean custom = AiOpsCollectors.custom(rule.definition());
        boolean enabled = rule.enabled() && (!custom || !create && ("ACTIVE".equals(old.status())
                || store.validCollectorTrial(old.probeId(), rule.definition())));
        String status = enabled ? "ACTIVE" : "PAUSED";
        if (!create && old.ruleVersion() == rule.probeRevision() && status.equals(old.status())) return;
        MonitorProbeService monitor = monitors.getObject();
        MonitorProbeService.ProbeInput input = probeInput(rule.definition(), agent, enabled);
        long probeId;
        if (create) {
            var probe = monitor.createManaged(plan.actorId(), input);
            requireGeneration(probe.getTargetGeneration(), generation);
            probeId = probe.getId();
        } else {
            probeId = old.probeId();
            var probe = monitor.updateManaged(probeId, input);
            requireGeneration(probe.getTargetGeneration(), generation);
        }
        store.initializeSignal(plan.id(), plan.version(), probeId);
        if (!create) retirements.add(new Retirement(old, false));
        if (old == null) {
            store.jdbc.update("""
                    INSERT INTO ai_ops_rule_instance(rule_id,plan_id,agent_id,generation,probe_id,rule_version,status)
                    VALUES(?,?,?,?,?,?,?)
                    """, rule.id(), plan.id(), agent, generation, probeId, rule.probeRevision(), status);
        } else {
            store.jdbc.update("""
                    UPDATE ai_ops_rule_instance SET generation=?,probe_id=?,rule_version=?,status=?
                    WHERE rule_id=? AND agent_id=?
                    """, generation, probeId, rule.probeRevision(), status, rule.id(), agent);
        }
    }

    private void reconcileNetwork(PlanRow plan) {
        for (NetworkRow link : store.legacyNetwork(plan.id()).stream()
                .sorted(java.util.Comparator.comparingLong(NetworkRow::probeId)).toList()) {
            if (!link.linked()) continue;
            store.initializeSignal(plan.id(), plan.version(), link.probeId());
            Long currentVersion = plan.enabled() ? store.optional("""
                    SELECT version FROM monitor_probe WHERE id=? AND kind IN ('HTTP','TCP','PING','BANDWIDTH') AND enabled=TRUE
                    """, (rs, n) -> rs.getLong(1), link.probeId()).orElse(null) : null;
            if (currentVersion == null || !targets.actorActive(plan.actorId())
                    || link.agentId() != null && !targets.current(plan.definition(), plan.actorId(),
                    link.agentId(), link.generation())) {
                // Do not erase the original generation or silently rebind an external probe.
                store.retire(plan.id(), link.probeId());
            } else {
                store.jdbc.update("""
                        UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                        WHERE plan_id=? AND probe_id=? AND probe_version<>? AND status='FIRING'
                        """, plan.id(), link.probeId(), currentVersion);
            }
        }
    }

    private MonitorProbeService.ProbeInput probeInput(RuleInput rule, String agent, boolean enabled) {
        String alert = store.json(Map.of("metric", METRIC, "comparator", rule.comparator(), "threshold", rule.threshold()));
        String unit = AiOpsCollectors.unit(rule);
        String result = store.json(Map.of("metrics", List.of(Map.of("key", METRIC, "unit", unit, "jsonPath", "$"))));
        return new MonitorProbeService.ProbeInput(rule.name(), "SHELL", enabled, agent, null,
                rule.intervalSeconds(), rule.timeoutSeconds(), agent, AiOpsCollectors.script(rule),
                result, alert);
    }

    private static void requireGeneration(Long actual, long expected) {
        if (!Objects.equals(actual, expected)) throw new BusinessException(409, "AI_OPS_HOST_GENERATION_CHANGED");
    }
}
