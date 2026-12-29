package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static com.easyshell.server.ai.ops.AiOpsStore.*;

@Component
@RequiredArgsConstructor
class AiOpsRuleReconciler {
    private static final Logger log = LoggerFactory.getLogger(AiOpsRuleReconciler.class);
    private static final int BATCH = 16;
    private static final int REVIEW_SECONDS = 300;
    static final String METRIC = "value";
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final ObjectProvider<MonitorProbeService> monitors;
    private final TransactionTemplate transactions;
    private final AiOpsNativeMonitors nativeMonitors;
    private long retryCursor;

    private record Retirement(Instance instance, boolean outsidePlan) {}
    private record Due(long id, long version, LocalDateTime checked, boolean failed) {}
    private static final String UNCHANGED = """
            WHERE id=? AND version=? AND (reconciled_at=? OR (reconciled_at IS NULL AND ? IS NULL))
            """;

    @Scheduled(fixedDelayString = "${easyshell.ai.ops.reconcile-ms:5000}", initialDelay = 5000)
    public void sweep() {
        var plans = store.jdbc.query("""
                SELECT id,version,reconciled_at,reconciliation_error FROM ai_ops_plan
                WHERE reconciled_at IS NULL OR (enabled=TRUE AND deleted=FALSE AND
                    (reconciled_at<=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6))
                     OR reconciliation_error='AI_OPS_RECONCILIATION_FAILED'))
                ORDER BY CASE WHEN reconciliation_error='AI_OPS_RECONCILIATION_FAILED' THEN 2
                              WHEN reconciled_at IS NULL THEN 0 ELSE 1 END,
                    CASE WHEN reconciliation_error='AI_OPS_RECONCILIATION_FAILED' AND id<=? THEN 1 ELSE 0 END,
                    CASE WHEN reconciliation_error='AI_OPS_RECONCILIATION_FAILED' THEN NULL ELSE reconciled_at END,
                    id LIMIT ?
                """, (rs, n) -> new Due(rs.getLong(1), rs.getLong(2), time(rs, "reconciled_at"),
                "AI_OPS_RECONCILIATION_FAILED".equals(rs.getString(4))), -REVIEW_SECONDS, retryCursor, BATCH);
        for (var due : plans) {
            if (due.failed()) retryCursor = due.id();
            try {
                transactions.executeWithoutResult(status -> {
                    // Consume the mark under the plan lock, before reading any dependencies.
                    var plan = store.lockPlanForSend(due.id());
                    if (plan.isEmpty()) return;
                    if (store.jdbc.update("UPDATE ai_ops_plan SET reconciled_at=CURRENT_TIMESTAMP(6) " + UNCHANGED,
                            due.id(), due.version(), due.checked(), due.checked()) == 1) {
                        apply(plan.get());
                    }
                });
            } catch (RuntimeException error) {
                // Rollback restored the old mark. Never acknowledge it or overwrite a newer success.
                try {
                    store.jdbc.update("UPDATE ai_ops_plan SET reconciliation_error='AI_OPS_RECONCILIATION_FAILED' "
                            + UNCHANGED, due.id(), due.version(), due.checked(), due.checked());
                } catch (RuntimeException reporting) {
                    error.addSuppressed(reporting);
                }
                log.warn("AI ops reconciliation failed plan={}", due.id(), error);
            }
        }
    }

    void reconcile(long planId) {
        transactions.executeWithoutResult(status -> reconcile(store.plan(planId, true)));
    }

    void reconcile(PlanRow plan) {
        if (store.jdbc.update("""
                UPDATE ai_ops_plan SET reconciled_at=CURRENT_TIMESTAMP(6) WHERE id=? AND version=?
                """, plan.id(), plan.version()) != 1) throw new BusinessException(409, "AI_OPS_PLAN_CHANGED");
        apply(plan);
    }

    private void apply(PlanRow plan) {
        Map<String, Long> hosts = Map.of();
        String error = null;
        boolean paused = !plan.enabled() && !plan.deleted();
        boolean active = plan.enabled() && targets.actorActive(plan.actorId());
        if (plan.enabled() && !active) {
            error = "AI_OPS_ACTOR_INACTIVE";
        } else if (active || paused) {
            try {
                hosts = targets.generations(plan.definition(), plan.actorId());
            } catch (BusinessException limit) {
                if (!"AI_OPS_TARGET_LIMIT".equals(limit.getErrorCode())) throw limit;
                error = limit.getErrorCode();
            }
        }
        var membership = new AiOpsMembership(store.jdbc, plan.definition()).membershipSince(hosts.keySet());
        if (plan.enabled() && !"AI_OPS_TARGET_LIMIT".equals(error)) {
            new AiOpsHostBindings(store).reconcile(plan, hosts, membership);
        }
        var retirements = new ArrayList<Retirement>();
        var rules = store.rules(plan.id(), true);
        if (!rules.isEmpty()) {
            var instances = store.reconciliationInstances(plan.id(), hosts.keySet());
            var replaced = replacedMembers(plan.id(), membership);
            var trials = active ? validTrials(rules, instances) : Set.<Long>of();
            for (RuleRow rule : rules) {
                reconcileRule(plan, rule, hosts, instances.getOrDefault(rule.id(), Map.of()), retirements, replaced, trials);
            }
        }
        nativeMonitors.reconcile(plan);
        reconcileNetwork(plan, active, hosts, membership);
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
        if (!Objects.equals(error, plan.reconciliationError())) {
            store.jdbc.update("""
                    UPDATE ai_ops_plan SET reconciliation_error=? WHERE id=? AND version=? AND reconciled_at IS NOT NULL
                    """, error, plan.id(), plan.version());
        }
    }

    private Set<Long> replacedMembers(long plan, Map<String, LocalDateTime> membership) {
        if (membership.isEmpty()) return Set.of();
        var replaced = new HashSet<Long>();
        store.jdbc.query("""
                SELECT i.agent_id,i.probe_id,p.created_at FROM ai_ops_rule_instance i
                JOIN monitor_probe p ON p.id=i.probe_id WHERE i.plan_id=? AND i.status<>'RETIRED'
                """, rs -> {
            var joined = membership.get(rs.getString(1));
            if (joined != null && joined.isAfter(time(rs, "created_at"))) replaced.add(rs.getLong(2));
        }, plan);
        return replaced;
    }

    private Set<Long> validTrials(List<RuleRow> rules, Map<Long, Map<String, Instance>> instances) {
        var paused = new HashMap<Long, RuleInput>();
        for (var rule : rules) {
            if (!rule.enabled() || !AiOpsCollectors.custom(rule.definition())) continue;
            for (var instance : instances.getOrDefault(rule.id(), Map.of()).values()) {
                if ("PAUSED".equals(instance.status())) paused.put(instance.probeId(), rule.definition());
            }
        }
        if (paused.isEmpty()) return Set.of();
        var valid = new HashSet<Long>();
        new NamedParameterJdbcTemplate(store.jdbc).query("""
                SELECT p.id,r.status,r.result_json FROM monitor_probe p JOIN monitor_probe_run r ON r.id=(
                    SELECT MAX(sample.id) FROM monitor_probe_run sample
                    WHERE sample.probe_id=p.id AND sample.probe_version=p.version)
                WHERE p.id IN (:probes) AND p.managed=TRUE AND p.retired_at IS NULL AND p.enabled=FALSE
                """, Map.of("probes", paused.keySet()), rs -> {
            long probe = rs.getLong(1);
            if ("HEALTHY".equals(rs.getString(2)) && AiOpsCollectors.validReading(paused.get(probe),
                    store.read(rs.getString(3), JsonNode.class))) valid.add(probe);
        });
        return valid;
    }

    private void reconcileRule(PlanRow plan, RuleRow rule, Map<String, Long> hosts, Map<String, Instance> existing,
                               List<Retirement> retirements, Set<Long> replaced, Set<Long> trials) {
        String pinnedHost = rule.definition().agentId();
        Map<String, Long> desired = rule.deleted() ? Map.of() : pinnedHost == null ? hosts
                : hosts.containsKey(pinnedHost) ? Map.of(pinnedHost, hosts.get(pinnedHost)) : Map.of();
        for (Instance instance : existing.values()) {
            if ("RETIRED".equals(instance.status())) continue;
            boolean departed = replaced.contains(instance.probeId())
                    || !Objects.equals(hosts.get(instance.agentId()), instance.generation());
            if (departed || !desired.containsKey(instance.agentId())) {
                retire(plan, rule.id(), instance);
                retirements.add(new Retirement(instance, departed));
            } else if (!plan.enabled() && "ACTIVE".equals(instance.status())) {
                // Preserve identity and the fact that this instance already passed its trial.
                // Stopping the probe advances its version, fencing outstanding samples.
                monitors.getObject().suspendManaged(instance.probeId());
                store.jdbc.update("""
                        UPDATE ai_ops_rule_instance SET status='SUSPENDED' WHERE rule_id=? AND agent_id=?
                        """, rule.id(), instance.agentId());
            }
        }
        if (!plan.enabled()) return;
        for (var target : desired.entrySet()) {
            Instance instance = existing.get(target.getKey());
            syncInstance(plan, rule, target.getKey(), target.getValue(), instance, retirements, replaced, trials);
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
                              List<Retirement> retirements, Set<Long> replaced, Set<Long> trials) {
        boolean create = old == null || "RETIRED".equals(old.status()) || old.generation() != generation
                || replaced.contains(old.probeId());
        boolean custom = AiOpsCollectors.custom(rule.definition());
        boolean enabled = rule.enabled() && (!custom || !create && ("ACTIVE".equals(old.status())
                || "SUSPENDED".equals(old.status()) && old.ruleVersion() == rule.probeRevision()
                || trials.contains(old.probeId())));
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

    private void reconcileNetwork(PlanRow plan, boolean active, Map<String, Long> hosts,
                                  Map<String, LocalDateTime> membership) {
        var links = store.legacyNetwork(plan.id()).stream().filter(NetworkRow::linked).toList();
        if (links.isEmpty()) return;
        var probes = links.stream().map(NetworkRow::probeId).sorted().toList();
        var allowed = links.stream().filter(link -> active && (link.agentId() == null
                || link.generation() != null && link.generation().equals(hosts.get(link.agentId()))))
                .map(NetworkRow::probeId).toList();
        var jdbc = new NamedParameterJdbcTemplate(store.jdbc);
        var params = Map.of("plan", plan.id(), "probes", probes, "allowed", allowed);
        // Take the same signal locks as observation before retiring any open incident.
        var initialized = new HashSet<>(jdbc.queryForList("""
                SELECT probe_id AS signal_probe_id FROM ai_ops_signal_state
                WHERE plan_id=:plan AND probe_id IN (:probes)
                ORDER BY probe_id FOR UPDATE
                """, params, Long.class));
        var missing = probes.stream().filter(probe -> !initialized.contains(probe))
                .map(probe -> new Object[]{plan.id(), plan.version(), probe}).toList();
        if (!missing.isEmpty()) {
            store.jdbc.batchUpdate("""
                    INSERT INTO ai_ops_signal_state(plan_id,plan_version,probe_id) VALUES(?,?,?)
                    ON DUPLICATE KEY UPDATE probe_id=probe_id
                    """, missing);
        }
        if (!membership.isEmpty() && !allowed.isEmpty()) {
            var stale = jdbc.query("""
                    SELECT id,agent_id,started_at FROM ai_ops_incident
                    WHERE plan_id=:plan AND probe_id IN (:allowed) AND subscription_id IS NULL
                        AND status='FIRING' AND agent_id IS NOT NULL ORDER BY id FOR UPDATE
                    """, params, (rs, n) -> {
                var joined = membership.get(rs.getString("agent_id"));
                return joined != null && joined.isAfter(time(rs, "started_at")) ? rs.getLong("id") : null;
            }).stream().filter(Objects::nonNull).toList();
            if (!stale.isEmpty()) {
                jdbc.update("""
                        UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                        WHERE id IN (:ids) AND status='FIRING'
                        """, Map.of("ids", stale));
            }
        }
        // Never erase the original generation or silently rebind an external probe.
        jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=:plan AND probe_id IN (:probes) AND subscription_id IS NULL AND status='FIRING'
                """ + (allowed.isEmpty() ? "" : """
                AND (probe_id NOT IN (:allowed) OR NOT EXISTS (
                    SELECT 1 FROM monitor_probe p WHERE p.id=ai_ops_incident.probe_id
                        AND p.version=ai_ops_incident.probe_version AND p.kind IN ('HTTP','TCP','PING','BANDWIDTH')
                        AND p.enabled=TRUE AND p.retired_at IS NULL AND p.trigger_mode<>'ACTIVE'))
                """), params);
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
