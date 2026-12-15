package com.easyshell.server.ai.ops;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.LocalDateTime;
import java.util.*;

import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.MonitorSourceDecisions.Input;
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.*;

/** The plan and probe are locked before looking for an equivalent condition or adding a destination. */
record MonitorSourceSubscriptions(AiOpsStore store, MonitorTriggerCommands commands, MonitorTriggerPolicy policy) {
    record Binding(long trigger, long subscription, long revision, boolean existing, String reason) {}
    record Condition(long trigger, String unit, boolean enabled, MonitorBindings.Subscription sub, LocalDateTime boundAt) {}

    Binding attach(PlanRow plan, Source source, Input input, String session, boolean apply, List<Condition> hints) {
        long actor = plan.actorId();
        String key = "PLAN:" + plan.id();
        if (!source.allowed()) throw conflict("SHELL_NOT_AUTHORIZED");
        policy.current(source);
        String unit = policy.unit(source, input.metric());
        if (input.unit() != null && !input.unit().equals(unit)) throw conflict("PROBE_CHANGED");
        var matches = hints.stream().filter(c -> unit.equals(c.unit())).toList();
        var match = matches.stream().filter(c -> c.sub() != null && !c.sub().retired()).findFirst().orElse(null);
        if (match == null) policy.inScope(source, plan);
        else policy.inScope(source, plan, match.boundAt());
        policy.distinctFromLegacy(source, Set.of(key));
        if (match != null) {
            var sub = match.sub();
            if (!sub.supported() || !sub.matches(source, input.metric()) || !key.equals(sub.destination())
                    || !MonitorAiBinding.allowed(store, plan, sub, source.id(), source.version())) {
                throw conflict("SUBSCRIPTION_CHANGED");
            }
            // A repeat must not override a user's pause or convert a manual grant to an AI grant.
            String reason = !match.enabled() ? "TRIGGER_DISABLED" : !sub.enabled() ? "SUBSCRIPTION_DISABLED" : null;
            return new Binding(sub.triggerId(), sub.id(), sub.binding(), true, reason);
        }
        if (!apply) return null;

        // Only share an active condition. Never thaw a disabled/retired binding or change sibling settings.
        var shared = matches.stream().filter(c -> c.sub() == null && c.enabled() && input.enabled())
                .findFirst().orElse(null);
        long trigger;
        if (shared == null) {
            trigger = commands.create(actor, source.id(), input.condition(plan.id(), source.version(),
                    "source-create:" + UUID.randomUUID()));
        } else {
            trigger = shared.trigger();
            var bindings = new MonitorBindings(store);
            bindings.attach(actor, source, trigger, key, plan.id(), input.metric(), true, bindings.boundary(source.id()));
            // Invalidate a stale full-form edit without changing the existing episode or any sibling binding.
            store.jdbc.update("""
                    UPDATE monitor_trigger SET version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                    """, trigger);
            bindings.triggerChange(actor, trigger, "ADD_SUBSCRIPTION");
        }
        var sub = store.optional("""
                SELECT * FROM monitor_subscription WHERE trigger_id=? AND plan_id=? AND retired=FALSE
                """, MonitorBindings::subscription, trigger, plan.id()).orElseThrow(() -> conflict("SUBSCRIPTION_CHANGED"));
        if (session != null) {
            @JsonInclude(JsonInclude.Include.ALWAYS)
            record Grant(String sessionId, long probeId, long probeVersion, long planId, String metric,
                         long bindingRevision, String endpoint) {}
            String endpoint = input.network() ? input.targetId() : null;
            store.jdbc.update("""
                    INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json)
                    VALUES(?,?,?,'AI_SUBSCRIBE',?)
                    """, sub.id(), sub.version(), actor, store.json(new Grant(session, source.id(), source.version(),
                    plan.id(), input.metric(), sub.binding(), endpoint)));
        }
        return new Binding(trigger, sub.id(), sub.binding(), false, null);
    }

    /** Read candidates once under the ordered probe locks. Each attach still validates live authority. */
    Map<Long, List<Condition>> conditions(PlanRow plan, Map<Long, Source> locked, Input in) {
        if (locked.isEmpty()) return Map.of();
        var result = new HashMap<Long, List<Condition>>();
        new NamedParameterJdbcTemplate(store.jdbc).query("""
                SELECT s.*,t.id AS condition_id,t.probe_id,t.collection_revision,t.metric,t.unit,t.comparator,
                       t.threshold,t.recovery_threshold,t.window_seconds,t.enabled AS condition_enabled,
                       CASE WHEN c.action='OUT_OF_SCOPE' THEN NULL ELSE COALESCE(c.created_at,s.created_at) END AS bound_at
                FROM monitor_trigger t LEFT JOIN monitor_subscription s ON s.trigger_id=t.id AND s.plan_id=:plan
                """ + AiOpsHostBindings.BINDING_CHANGE + """
                WHERE t.probe_id IN (:ids) AND t.owner_id=:owner AND t.retired=FALSE
                    AND t.metric=:metric AND t.comparator=:comparator AND t.consecutive=:hits
                    AND t.recovery_consecutive=:clears
                ORDER BY t.probe_id,t.id,s.id
                """, Map.of("plan", plan.id(), "ids", locked.keySet(), "owner", plan.actorId(),
                "metric", in.metric(), "comparator", in.comparator(), "hits", in.consecutive(),
                "clears", in.recoveryConsecutive()), rs -> {
            long id = rs.getLong("probe_id");
            // SQL collations can be case-insensitive. Compare exact fields against this probe's revision.
            if (locked.get(id).revision() != rs.getLong("collection_revision") || !in.metric().equals(rs.getString("metric"))
                    || !in.comparator().equals(rs.getString("comparator")) || in.threshold() != rs.getDouble("threshold")
                    || !Objects.equals(in.recoveryThreshold(), rs.getObject("recovery_threshold", Double.class))
                    || !Objects.equals(in.windowSeconds(), rs.getObject("window_seconds", Integer.class))) return;
            result.computeIfAbsent(id, ignored -> new ArrayList<>()).add(new Condition(rs.getLong("condition_id"),
                    rs.getString("unit"), rs.getBoolean("condition_enabled"),
                    rs.getObject("id") == null ? null : MonitorBindings.subscription(rs, 0), AiOpsStore.time(rs, "bound_at")));
        });
        return result;
    }
}
