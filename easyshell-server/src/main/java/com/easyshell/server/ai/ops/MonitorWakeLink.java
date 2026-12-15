package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.MonitorBindings.Subscription;

/** Only the exact pause that wrote the current trigger version can be undone by a plan resume. */
record MonitorWakeLink(AiOpsStore store, AiOpsTargets targets) {
    private static final String PAUSE = "WAKE_SUPPRESS";

    private record Rule(long probe, long revision, String metric, String unit, Subscription sub, String pause) {}

    void unlink(PlanRow plan, Long onlyTrigger) {
        // A retained condition must not be left suppressed by a plan which can no longer restore it.
        var bindings = new MonitorBindings(store);
        for (var rule : candidates(plan, true)) {
            long trigger = rule.sub().triggerId();
            if (onlyTrigger != null && onlyTrigger != trigger) continue;
            if (!matches(plan, rule) || unavailable(plan, rule) != null) continue;
            bindings.drained(rule.probe());
            bindings.switchRule(trigger, true, bindings.boundary(rule.probe()));
            bindings.triggerChange(plan.actorId(), trigger, "WAKE_UNLINK",
                    Map.of("plan_id", plan.id(), "wake_version", plan.wakeVersion()));
        }
    }

    void apply(PlanRow plan, boolean enabled, boolean includeExclusive) {
        var changed = new ArrayList<Long>();
        var skipped = new LinkedHashMap<Long, String>();
        var bindings = new MonitorBindings(store);
        var boundaries = new HashMap<Long, Long>();
        if (enabled || includeExclusive) {
            for (Rule rule : candidates(plan, enabled)) {
                var sub = rule.sub();
                if (enabled) {
                    if (!matches(plan, rule)) continue;
                    String reason = unavailable(plan, rule);
                    if (reason != null) {
                        skipped.put(sub.triggerId(), reason);
                        continue;
                    }
                }
                long boundary = boundaries.computeIfAbsent(rule.probe(), probe -> {
                    bindings.drainBeforeToggle(probe);
                    return bindings.boundary(probe);
                });
                bindings.switchRule(sub.triggerId(), enabled, boundary);
                bindings.triggerChange(plan.actorId(), sub.triggerId(), enabled ? "WAKE_RESTORE" : PAUSE,
                        Map.of("plan_id", plan.id(), "wake_version", plan.wakeVersion() + 1,
                                "subscription_id", sub.id(), "binding_revision", sub.binding()));
                changed.add(sub.triggerId());
            }
        }
        MonitorPlanBindings.audit(store, plan, enabled ? "MONITOR_WAKE_RESUME" : "MONITOR_WAKE_PAUSE",
                Map.of("wakeVersion", plan.wakeVersion() + 1, "includeExclusive", includeExclusive,
                        "changed", changed, "skipped", skipped));
    }

    // The plan, sources, triggers and plan subscriptions have already been locked in that order.
    private List<Rule> candidates(PlanRow plan, boolean resume) {
        return store.jdbc.query("""
                SELECT s.*,t.probe_id,t.collection_revision,t.metric,t.unit,c.snapshot_json
                FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                LEFT JOIN monitor_trigger_change c ON c.trigger_id=t.id AND c.version=t.version
                    AND c.id=(SELECT MAX(h.id) FROM monitor_trigger_change h
                              WHERE h.trigger_id=t.id AND h.version=t.version)
                WHERE s.plan_id=? AND s.retired=FALSE AND t.owner_id=? AND t.retired=FALSE AND t.enabled=?
                    AND (?=FALSE OR (c.actor_id=t.owner_id AND c.action=?))
                    AND NOT EXISTS (SELECT 1 FROM monitor_subscription other
                                    WHERE other.trigger_id=t.id AND other.retired=FALSE AND other.id<>s.id)
                ORDER BY t.id
                """, (rs, n) -> new Rule(rs.getLong("probe_id"), rs.getLong("collection_revision"),
                rs.getString("metric"), rs.getString("unit"), MonitorBindings.subscription(rs, n),
                rs.getString("snapshot_json")), plan.id(), plan.actorId(), !resume, resume, PAUSE);
    }

    private boolean matches(PlanRow plan, Rule rule) {
        var pause = store.read(rule.pause(), JsonNode.class);
        return pause.path("plan_id").asLong() == plan.id() && pause.path("wake_version").asLong() == plan.wakeVersion()
                && pause.path("subscription_id").asLong() == rule.sub().id()
                && pause.path("binding_revision").asLong() == rule.sub().binding();
    }

    private String unavailable(PlanRow plan, Rule rule) {
        var policy = new MonitorTriggerPolicy(store, targets);
        try {
            var source = policy.lock(plan.actorId(), rule.probe());
            if (!source.allowed()) return "SHELL_NOT_AUTHORIZED";
            policy.current(source);
            policy.inScope(source, plan);
            if (source.revision() != rule.revision() || !rule.sub().matches(source, rule.metric())
                    || !Objects.equals(policy.unit(source, rule.metric()), rule.unit())
                    || !MonitorAiBinding.allowed(store, plan, rule.sub(), source.id(), source.version())) {
                return "BINDING_CHANGED";
            }
            policy.distinctFromLegacy(source, Set.of(rule.sub().destination()));
            return null;
        } catch (BusinessException revoked) {
            if (!Set.of(400, 403, 404, 409).contains(revoked.getCode())) throw revoked;
            return revoked.getMessage();
        }
    }

    static void keepDisabled(AiOpsStore store, long actor, long trigger, long version) {
        // An explicit "off" while suppressed is a new manual decision, even though the bit is already false.
        if (!store.optional("""
                SELECT action FROM monitor_trigger_change WHERE trigger_id=? AND version=? ORDER BY id DESC LIMIT 1
                """, (rs, n) -> PAUSE.equals(rs.getString(1)), trigger, version).orElse(false)) return;
        store.jdbc.update("UPDATE monitor_trigger SET version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?", trigger);
        new MonitorBindings(store).triggerChange(actor, trigger, "DISABLE");
    }
}
