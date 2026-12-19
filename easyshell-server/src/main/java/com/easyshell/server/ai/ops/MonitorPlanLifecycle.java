package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.List;
import java.util.Set;

import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.conflict;
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.invalid;

@Service
@RequiredArgsConstructor
@Transactional(isolation = Isolation.READ_COMMITTED)
class MonitorPlanLifecycle {
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final AiOpsPlans plans;
    private final MonitorProbeAccess access;

    record BatchImpact(String token, int subscriptions, long sharedProbes) {}
    private record Selected(AiOpsStore.PlanRow plan, MonitorPlanImpact.Snapshot snapshot) {}

    private List<Selected> selection(long actor, List<AiOpsModels.PlanRevision> revisions) {
        var impact = new MonitorPlanImpact(store, targets);
        return plans.lockSelection(actor, revisions).stream().map(plan -> new Selected(plan, impact.lock(plan))).toList();
    }

    private BatchImpact summarize(List<Selected> selected) {
        var tokens = selected.stream().map(row -> row.snapshot().impact().token()).toList();
        return new BatchImpact(MonitorTriggerPolicy.digest(store.json(tokens)),
                selected.stream().mapToInt(row -> row.snapshot().impact().subscriptions()).sum(),
                selected.stream().flatMap(row -> row.snapshot().shared().stream()).distinct().count());
    }

    public BatchImpact preview(long actor, List<AiOpsModels.PlanRevision> revisions) {
        return summarize(selection(actor, revisions));
    }

    public void retireBatch(long actor, List<AiOpsModels.PlanRevision> revisions, String token) {
        if (token == null || token.isBlank()) throw invalid("IMPACT_TOKEN");
        // Validate all edges before detaching the first plan: two selected plans may share a source.
        var selected = selection(actor, revisions);
        if (!summarize(selected).token().equals(token)) throw conflict("IMPACT_CHANGED");
        for (var row : selected) plans.deleteLocked(row.plan(), row.snapshot(), false, false);
    }

    public MonitorPlanImpact.Impact impact(long actor, long id) {
        var plan = lock(actor, id);
        if (plan.deleted()) throw notFound();
        return new MonitorPlanImpact(store, targets).lock(plan).impact();
    }

    public void retire(long actor, long id, String token, boolean retireRules, boolean retireProbes) {
        if (token == null || token.isBlank()) throw invalid("IMPACT_TOKEN");
        var plan = lock(actor, id);
        if (plan.deleted()) {
            if (replay(actor, id, token, retireRules, retireProbes)) return;
            throw conflict("IMPACT_CHANGED");
        }
        var snapshot = new MonitorPlanImpact(store, targets).lock(plan);
        if (!snapshot.impact().token().equals(token)) throw conflict("IMPACT_CHANGED");
        if (retireProbes && !retireRules && snapshot.impact().exclusiveRules() > 0) throw invalid("RETIRE_SCOPE");
        if (retireProbes) requireSettled(snapshot.managed());
        plans.deleteLocked(plan, snapshot, retireRules, retireProbes);
        if (retireProbes) {
            // Reuse the final source guard after unlinking: an unknown dispatch or hidden incident rolls back the plan too.
            for (long probe : snapshot.probes()) access.delete(actor, probe);
        }
    }

    private AiOpsStore.PlanRow lock(long actor, long id) {
        new MonitorTriggerPolicy(store, targets).active(actor);
        return store.findPlan(id, true).filter(plan -> plan.actorId() == actor).orElseThrow(MonitorPlanLifecycle::notFound);
    }

    private boolean replay(long actor, long id, String token, boolean rules, boolean probes) {
        return store.optional("""
                SELECT detail FROM audit_log WHERE user_id=? AND resource_type='AI_OPS_PLAN' AND resource_id=?
                    AND action='MONITOR_PLAN_RETIRE' ORDER BY id DESC LIMIT 1
                """, (rs, n) -> {
            var detail = store.read(rs.getString(1), JsonNode.class);
            return token.equals(detail.path("token").textValue()) && detail.path("retireRules").asBoolean() == rules
                    && detail.path("retireProbes").asBoolean() == probes;
        }, actor, Long.toString(id)).orElse(false);
    }

    private void requireSettled(Set<Long> probes) {
        if (probes.isEmpty()) return;
        if (!new NamedParameterJdbcTemplate(store.jdbc).queryForList("""
                SELECT id FROM monitor_probe_run WHERE probe_id IN (:ids) AND
                    (status='RUNNING' OR evaluation_state IN ('PENDING','FAILED')
                        OR dispatch_state IN ('LEGACY','UNBOUND','BOUND','UNKNOWN')) LIMIT 1
                """, Map.of("ids", probes), Long.class).isEmpty()) throw conflict("DISPATCH_PENDING");
    }

    private static BusinessException notFound() {
        return new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND");
    }
}
