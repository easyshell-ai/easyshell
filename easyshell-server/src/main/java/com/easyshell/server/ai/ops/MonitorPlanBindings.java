package com.easyshell.server.ai.ops;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.*;

import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.conflict;

/** The caller holds the plan row, so new subscribers cannot join while its sources are being fenced. */
record MonitorPlanBindings(AiOpsStore store, AiOpsTargets targets) {
    private record Probe(long id, long version, String kind, String target) {}

    List<Long> lockSources(long plan, Collection<Long> requested) {
        var ids = new TreeSet<>(requested);
        ids.addAll(store.jdbc.queryForList("""
                SELECT t.probe_id FROM monitor_subscription s JOIN monitor_trigger t ON s.trigger_id=t.id
                    WHERE s.plan_id=? AND s.retired=FALSE AND t.retired=FALSE
                UNION SELECT probe_id FROM ai_ops_signal_state WHERE plan_id=?
                UNION SELECT probe_id FROM ai_ops_network_probe WHERE plan_id=? AND linked=TRUE
                UNION SELECT probe_id FROM ai_ops_rule_instance WHERE plan_id=? AND status<>'RETIRED'
                UNION SELECT probe_id FROM ai_ops_native_monitor WHERE plan_id=? AND retired=FALSE
                """, Long.class, plan, plan, plan, plan, plan));
        if (ids.isEmpty()) return List.of();
        return new NamedParameterJdbcTemplate(store.jdbc).queryForList(
                "SELECT id FROM monitor_probe WHERE id IN (:ids) ORDER BY id FOR UPDATE", Map.of("ids", ids), Long.class);
    }

    void checkLegacySelection(PlanRow plan) {
        var ids = plan.definition().probeIds();
        if (ids.isEmpty()) return;
        int valid = new NamedParameterJdbcTemplate(store.jdbc).queryForObject("""
                SELECT COUNT(*) FROM monitor_probe p WHERE p.id IN (:ids) AND p.created_by=:owner AND p.managed=FALSE
                    AND p.retired_at IS NULL AND p.trigger_mode='LEGACY'
                    AND p.kind IN ('HTTP','TCP','PING','BANDWIDTH')
                    AND NOT EXISTS (SELECT 1 FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                        WHERE t.probe_id=p.id AND t.retired=FALSE AND s.retired=FALSE AND s.plan_id=:plan)
                """, Map.of("ids", ids, "owner", plan.actorId(), "plan", plan.id()), Integer.class);
        if (valid != ids.size()) throw AiOpsPlans.invalid("NETWORK_PROBE_NOT_FOUND");
    }

    void fence(PlanRow plan, boolean enabled, boolean includeExclusive) {
        var sources = lockSources(plan.id(), List.of());
        update(plan, enabled ? "WAKE_RESUME" : "WAKE_PAUSE", false, Set.of());
        new MonitorWakeLink(store, targets).apply(plan, enabled, includeExclusive);
        fenceLegacy(plan.id());
        if (!enabled) fenceStarts(plan.id(), sources);
    }

    void fenceStarts(long plan, List<Long> sources) {
        // A legacy signal may have a pending start without any monitor_subscription.
        for (long probe : sources) store.fenceMonitorStarts(probe, null, null, plan);
    }

    void changed(PlanRow plan) {
        update(plan, plan.enabled() ? "PLAN_CHANGED" : "PLAN_DISABLED", true, Set.of());
    }

    void deleted(PlanRow plan, Set<Long> retireRules) {
        update(plan, "PLAN_DELETED", true, retireRules);
    }

    void stopManaged(PlanRow plan, Set<Long> managed) {
        if (managed.isEmpty()) return;
        // Reconciliation normally retires these. An incomplete legacy instance must not keep scheduling either.
        new NamedParameterJdbcTemplate(store.jdbc).update("""
                UPDATE monitor_probe SET enabled=FALSE,next_run_at=NULL,version=version+1,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id IN (:ids) AND created_by=:actor AND managed=TRUE AND (enabled=TRUE OR next_run_at IS NOT NULL)
                """, Map.of("ids", managed, "actor", plan.actorId()));
    }

    private void update(PlanRow plan, String action, boolean changeScope, Set<Long> retireRules) {
        var bindings = new MonitorBindings(store);
        var probes = new HashMap<Long, Probe>();
        store.jdbc.query("""
                SELECT t.id,t.probe_id,p.version,p.kind,p.target FROM monitor_trigger t
                JOIN monitor_probe p ON p.id=t.probe_id AND p.created_by=t.owner_id
                WHERE t.owner_id=? AND t.retired=FALSE AND EXISTS (
                    SELECT 1 FROM monitor_subscription s WHERE s.trigger_id=t.id AND s.plan_id=? AND s.retired=FALSE)
                ORDER BY t.id FOR UPDATE
                """, rs -> {
            probes.put(rs.getLong(1), new Probe(rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getString(5)));
        }, plan.actorId(), plan.id());
        var aiGrants = new HashSet<Long>();
        var subs = store.jdbc.query("""
                SELECT s.*, (? AND s.agent_id IS NULL AND EXISTS (
                    SELECT 1 FROM monitor_subscription_change c WHERE c.subscription_id=s.id AND c.action='AI_SUBSCRIBE'
                )) AS has_grant FROM monitor_subscription s
                WHERE s.plan_id=? AND s.retired=FALSE ORDER BY s.id FOR UPDATE
                """, (rs, n) -> {
            var sub = MonitorBindings.subscription(rs, n);
            if (rs.getBoolean("has_grant")) aiGrants.add(sub.id());
            return sub;
        }, changeScope && plan.enabled(), plan.id());
        var boundaries = new HashMap<Long, Long>();
        // Load scope once. An unavailable permissions store must roll back, not look like an empty fleet.
        Map<String, Long> scope = changeScope && plan.enabled() && subs.stream().anyMatch(s -> s.agent() != null)
                ? targets.generations(plan.definition(), plan.actorId()) : Map.of();
        for (var sub : subs) {
            Probe probe = probes.get(sub.triggerId());
            if (probe == null || !sub.supported()) throw conflict("REFERENCES_CHANGED");
            boolean removed = changeScope && plan.enabled() && outside(plan, sub, probe, scope, aiGrants);
            if (plan.deleted() || removed) {
                bindings.detachPlan(plan.actorId(), probe.id(), sub, removed ? "OUT_OF_SCOPE" : action,
                        retireRules.contains(sub.triggerId()));
                continue;
            }
            long boundary = boundaries.computeIfAbsent(probe.id(), bindings::boundary);
            if (changeScope && !plan.enabled()) {
                bindings.invalidate(plan.actorId(), sub, boundary, action);
            } else {
                // A heartbeat can already be in the Agent row without an allocated run. Fence this
                // plan's subscription only; another consumer may still need that same measurement.
                store.jdbc.update("""
                        UPDATE monitor_subscription SET after_run_id=GREATEST(after_run_id,?),
                            measure_after=CURRENT_TIMESTAMP(6),updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                        """, boundary, sub.id());
                bindings.subscriptionChange(plan.actorId(), sub.id(), action);
            }
        }
    }

    private boolean outside(PlanRow plan, MonitorBindings.Subscription sub, Probe probe,
                            Map<String, Long> scope, Set<Long> aiGrants) {
        if (sub.agent() != null) return sub.generation() == null || !sub.generation().equals(scope.get(sub.agent()));
        if ("CLUSTER".equals(probe.kind())) return !MonitorTriggerPolicy.includesCluster(plan.definition(), probe.target());
        // The indexed prefilter avoids a second authorization read for each manual destination.
        return aiGrants.contains(sub.id()) && !MonitorAiBinding.allowed(store, plan, sub, probe.id(), probe.version());
    }

    static void audit(AiOpsStore store, PlanRow plan, String action, Object detail) {
        store.jdbc.update("""
                INSERT INTO audit_log(user_id,action,resource_type,resource_id,detail,result,created_at)
                VALUES(?,?,'AI_OPS_PLAN',?,?,'SUCCESS',CURRENT_TIMESTAMP(6))
                """, plan.actorId(), action, Long.toString(plan.id()), store.json(detail));
    }

    // Call after syncNetwork so a newly linked source cannot wake a plan with an in-flight sample.
    void fenceLegacy(long planId) {
        store.jdbc.update("""
                UPDATE ai_ops_signal_state SET after_run_id=GREATEST(after_run_id,COALESCE(last_run_id,0),COALESCE((
                    SELECT MAX(r.id) FROM monitor_probe_run r WHERE r.probe_id=ai_ops_signal_state.probe_id),0))
                WHERE plan_id=?
                """, planId);
    }
}
