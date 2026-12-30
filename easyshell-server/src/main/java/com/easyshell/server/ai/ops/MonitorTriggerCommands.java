package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.MonitorBindings.Subscription;
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.*;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
class MonitorTriggerCommands {
    record Input(String requestKey, @JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) long probeVersion,
                 Long version, String name, String metric, String comparator,
                 @JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) double threshold,
                 int consecutive, Double recoveryThreshold, int recoveryConsecutive,
                 @JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) boolean enabled,
                 List<Long> planIds, List<String> notifyChannels, Boolean allowShell, Integer windowSeconds) {
        Input(String requestKey, long probeVersion, Long version, String name, String metric, String comparator,
              double threshold, int consecutive, Double recoveryThreshold, int recoveryConsecutive,
              boolean enabled, List<Long> planIds, List<String> notifyChannels, Boolean allowShell) {
            this(requestKey, probeVersion, version, name, metric, comparator, threshold, consecutive, recoveryThreshold,
                    recoveryConsecutive, enabled, planIds, notifyChannels, allowShell, null);
        }
    }

    private record Trigger(long id, long version, long revision, String metric, String unit, String comparator,
                           double threshold, int consecutive, Double recoveryThreshold, int recoveryConsecutive,
                           boolean enabled, boolean retired, Integer windowSeconds) {
        boolean changed(Source source, Input input, String nextUnit) {
            return revision != source.revision() || !metric.equals(input.metric()) || !Objects.equals(unit, nextUnit)
                    || !comparator.equals(input.comparator()) || threshold != input.threshold()
                    || consecutive != input.consecutive() || !Objects.equals(recoveryThreshold, input.recoveryThreshold())
                    || recoveryConsecutive != input.recoveryConsecutive() || !Objects.equals(windowSeconds, input.windowSeconds());
        }
    }

    private final AiOpsStore store;
    private final MonitorTriggerPolicy policy;
    private final MonitorBindings bindings;
    private final MonitorPlanBindings plans;

    MonitorTriggerCommands(AiOpsStore store, AiOpsTargets targets) {
        this.store = store;
        policy = new MonitorTriggerPolicy(store, targets);
        bindings = new MonitorBindings(store);
        plans = new MonitorPlanBindings(store, targets);
    }

    public long create(long actor, long probeId, Input input) {
        return save(actor, probeId, normalize(input, true), true);
    }

    public long update(long actor, long triggerId, Input input) {
        return save(actor, triggerId, normalize(input, false), false);
    }

    private long save(long actor, long id, Input input, boolean create) {
        policy.active(actor);
        long replay = claim(actor, input, List.of(create ? "CREATE" : "UPDATE", id, input));
        if (replay != 0) return replay;

        long probe = create ? id : probeOf(actor, id);
        var requested = new TreeSet<>(input.planIds());
        if (input.allowShell() != null) requested.addAll(consentPlans(actor, probe));
        var locked = lockPlans(actor, create ? null : id, requested);
        Source source = policy.lock(actor, probe);
        if (input.probeVersion() != source.version()) throw conflict("PROBE_CHANGED");
        validateWindow(input.windowSeconds(), source.interval());
        boolean consentChange = input.allowShell() != null && source.allowed() != input.allowShell();
        if (input.allowShell() != null && !source.shell()) throw invalid("SHELL_CONSENT");
        if (!source.allowed() && !Boolean.TRUE.equals(input.allowShell())) throw conflict("SHELL_NOT_AUTHORIZED");
        if (create && Boolean.FALSE.equals(input.allowShell())) throw invalid("SHELL_CONSENT");
        long boundary = bindings.boundary(probe);
        if (consentChange) consent(actor, source, input.allowShell(), boundary, locked);
        Trigger old = create ? null : lockTrigger(actor, source, id);
        if (old != null && (old.retired() || old.version() != input.version())) throw conflict("TRIGGER_CHANGED");
        var subscriptions = create ? List.<Subscription>of() : bindings.lock(id);
        bindings.requireVisible(subscriptions, locked);
        var destinations = new LinkedHashMap<String, Long>();
        input.planIds().forEach(plan -> destinations.put("PLAN:" + plan, plan));
        input.notifyChannels().forEach(key -> destinations.put("NOTIFY:" + key, null));
        policy.current(source);
        policy.distinctFromLegacy(source, destinations.keySet());
        String unit = policy.unit(source, input.metric());
        boolean changed = old != null && old.changed(source, input, unit);
        // Only a new or changed binding grants access. A temporarily unavailable sibling stays untouched.
        var retained = new HashSet<Long>();
        if (old != null && !changed) {
            for (var sub : subscriptions) {
                if (!sub.matches(source, input.metric())) continue;
                if (input.enabled() && !old.enabled() && sub.enabled() && destinations.containsKey(sub.destination())) {
                    validateActivation(source, old, sub, locked.get(sub.planId()));
                }
                retained.add(sub.planId());
            }
        }
        for (long plan : input.planIds()) {
            if (!retained.contains(plan)) policy.inScope(source, locked.get(plan));
        }
        boolean toggled = old != null && old.enabled() != input.enabled();
        // Consent changes have already fenced the old grant; never evaluate under a replacement grant.
        if (changed || toggled && consentChange) bindings.drained(probe);
        else if (toggled) bindings.drainBeforeToggle(probe);

        long trigger;
        if (create) {
            trigger = insert(actor, source, input, unit, boundary);
        } else {
            trigger = id;
            edit(source, old, input, unit, boundary, changed);
        }
        bindings.replace(actor, source, trigger, subscriptions, destinations, input.metric(), changed, boundary);
        bindings.triggerChange(actor, trigger, create ? "CREATE" : changed ? "REPLACE_CONDITION" : "UPDATE");
        return complete(actor, input, trigger);
    }

    private long insert(long actor, Source source, Input input, String unit, long boundary) {
        return store.insert("""
                INSERT INTO monitor_trigger(probe_id,probe_version,collection_revision,owner_id,name,metric,unit,
                    comparator,threshold,consecutive,recovery_threshold,recovery_consecutive,enabled,after_run_id,
                    window_seconds,measure_after)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6))
                """, source.id(), source.version(), source.revision(), actor, input.name(), input.metric(), unit,
                input.comparator(), input.threshold(), input.consecutive(), input.recoveryThreshold(),
                input.recoveryConsecutive(), input.enabled(), boundary, input.windowSeconds());
    }

    /** Reserve the key before locking any business row. A concurrent retry waits for the committed result. */
    private long claim(long actor, Input input, List<?> request) {
        String fingerprint = digest(store.json(request));
        store.jdbc.update("""
                INSERT INTO monitor_trigger_request(actor_id,request_key,fingerprint,trigger_id) VALUES(?,?,?,0)
                ON DUPLICATE KEY UPDATE trigger_id=trigger_id
                """, actor, input.requestKey(), fingerprint);
        return store.jdbc.queryForObject("""
                SELECT fingerprint,trigger_id FROM monitor_trigger_request WHERE actor_id=? AND request_key=? FOR UPDATE
                """, (rs, n) -> {
            if (!fingerprint.equals(rs.getString(1))) throw conflict("REQUEST_KEY_CONFLICT");
            return rs.getLong(2);
        }, actor, input.requestKey());
    }

    private long complete(long actor, Input input, long trigger) {
        store.jdbc.update("UPDATE monitor_trigger_request SET trigger_id=? WHERE actor_id=? AND request_key=?",
                trigger, actor, input.requestKey());
        return trigger;
    }

    private void edit(Source source, Trigger old, Input input, String unit, long boundary, boolean changed) {
        // The edit version protects the whole form. Only a semantic change supersedes the open episode.
        boolean fence = changed || old.enabled() != input.enabled();
        if (old.enabled() && !input.enabled()) store.fenceMonitorStarts(source.id(), old.id(), null, null);
        store.jdbc.update("""
                UPDATE monitor_trigger SET version=version+1,probe_version=?,collection_revision=?,name=?,metric=?,unit=?,
                    comparator=?,threshold=?,consecutive=?,recovery_threshold=?,recovery_consecutive=?,enabled=?,window_seconds=?,
                    window_state_json=CASE WHEN ? THEN NULL ELSE window_state_json END,
                    window_run_id=CASE WHEN ? THEN NULL ELSE window_run_id END,
                    after_run_id=CASE WHEN ? THEN GREATEST(after_run_id,?) ELSE after_run_id END,
                    measure_after=CASE WHEN ? THEN CURRENT_TIMESTAMP(6) ELSE measure_after END,
                    hit_count=CASE WHEN ? THEN 0 ELSE hit_count END,clear_count=CASE WHEN ? THEN 0 ELSE clear_count END,
                    member_state_json=CASE WHEN ? THEN NULL ELSE member_state_json END,
                    firing=CASE WHEN ? THEN FALSE ELSE firing END,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, source.version(), source.revision(), input.name(), input.metric(), unit, input.comparator(),
                input.threshold(), input.consecutive(), input.recoveryThreshold(), input.recoveryConsecutive(),
                input.enabled(), input.windowSeconds(), fence, fence, fence, boundary, fence, fence, fence, changed, changed, old.id());
    }

    public void enabled(long actor, long triggerId, long version, boolean enabled) {
        policy.active(actor);
        long probe = probeOf(actor, triggerId);
        var locked = lockPlans(actor, triggerId, List.of());
        var source = policy.lock(actor, probe);
        var trigger = lockTrigger(actor, source, triggerId);
        if (trigger.retired() || trigger.version() != version) throw conflict("TRIGGER_CHANGED");
        var subscriptions = bindings.lock(triggerId);
        bindings.requireVisible(subscriptions, locked);
        if (enabled) {
            validateActivation(source, trigger);
            var destinations = new HashSet<String>();
            for (var sub : subscriptions) {
                if (sub.retired() || !sub.enabled()) continue;
                validateActivation(source, trigger, sub, locked.get(sub.planId()));
                destinations.add(sub.destination());
            }
            policy.distinctFromLegacy(source, destinations);
        }
        if (trigger.enabled() == enabled) {
            if (!enabled) MonitorWakeLink.keepDisabled(store, actor, triggerId, version);
            return;
        }
        bindings.drainBeforeToggle(probe);
        if (!enabled) store.fenceMonitorStarts(probe, triggerId, null, null);
        bindings.switchRule(triggerId, enabled, bindings.boundary(probe));
        bindings.triggerChange(actor, triggerId, enabled ? "ENABLE" : "DISABLE");
    }

    private record Scoped(PlanRow plan, Source source, Trigger trigger, Subscription sub, boolean shared) {}

    private Scoped scoped(long actor, long subscriptionId, long version, boolean detach) {
        var ref = store.optional("SELECT * FROM monitor_subscription WHERE id=? AND plan_id IS NOT NULL",
                MonitorBindings::subscription, subscriptionId).orElseThrow(MonitorTriggerCommands::notFound);
        PlanRow plan = lockPlan(actor, ref.planId());
        Source source = policy.lock(actor, probeOf(actor, ref.triggerId()));
        Trigger trigger = lockTrigger(actor, source, ref.triggerId());
        var all = bindings.lock(trigger.id());
        var sub = all.stream().filter(s -> s.id() == subscriptionId && s.supported()
                        && Objects.equals(s.planId(), plan.id())).findFirst()
                .orElseThrow(() -> conflict("SUBSCRIPTION_CHANGED"));
        boolean replay = detach && sub.retired() && sub.version() == version + 1;
        if (!replay && (trigger.retired() || sub.retired() || sub.version() != version)) {
            throw conflict("SUBSCRIPTION_CHANGED");
        }
        return new Scoped(plan, source, trigger, sub, all.stream().anyMatch(s -> !s.retired() && s.id() != sub.id()));
    }

    public void detach(long actor, long subscriptionId, long version) {
        policy.active(actor);
        var scope = scoped(actor, subscriptionId, version, true);
        if (scope.sub().retired()) return;
        if (!scope.shared() && !scope.plan().wakeEnabled()) {
            new MonitorWakeLink(store, policy.targets()).unlink(scope.plan(), scope.trigger().id());
        }
        bindings.detachPlan(actor, scope.source().id(), scope.sub(), "DETACH", false);
    }

    public long condition(long actor, long subscriptionId, long version, Input condition) {
        policy.active(actor);
        Input input = normalize(condition, false);
        if (input.allowShell() != null || !input.notifyChannels().isEmpty() || input.planIds().size() != 1) {
            throw invalid("DESTINATIONS");
        }
        long replay = claim(actor, input, List.of("CONDITION", subscriptionId, version, input));
        if (replay != 0) return replay;
        var scope = scoped(actor, subscriptionId, version, false);
        var source = scope.source();
        var trigger = scope.trigger();
        var sub = scope.sub();
        if (!input.planIds().equals(List.of(sub.planId()))) throw invalid("DESTINATIONS");
        if (input.probeVersion() != source.version()) throw conflict("PROBE_CHANGED");
        validateWindow(input.windowSeconds(), source.interval());
        if (input.version() != trigger.version()) throw conflict("TRIGGER_CHANGED");
        validateActivation(source, trigger);
        validateActivation(source, trigger, sub, scope.plan());
        policy.distinctFromLegacy(source, Set.of(sub.destination()));
        String unit = policy.unit(source, input.metric());
        long boundary = bindings.boundary(source.id());
        if (scope.shared()) {
            // Keep the former binding and its delivery history on the original rule.
            bindings.detachPlan(actor, source.id(), sub, "COPY_OUT", false);
            long copy = insert(actor, source, input, unit, boundary);
            bindings.attach(actor, source, copy, sub.destination(), sub.planId(), input.metric(), sub.enabled(), boundary);
            bindings.triggerChange(actor, copy, "COPY_CONDITION",
                    Map.of("from_trigger_id", trigger.id(), "from_subscription_id", sub.id(), "plan_id", sub.planId()));
            return complete(actor, input, copy);
        }
        boolean changed = trigger.changed(source, input, unit);
        if (changed) {
            bindings.drained(source.id());
            bindings.drained(sub);
            store.fenceMonitorStarts(source.id(), trigger.id(), sub.id(), sub.planId());
        } else if (trigger.enabled() != input.enabled()) {
            bindings.drainBeforeToggle(source.id());
        }
        edit(source, trigger, input, unit, boundary, changed);
        bindings.replace(actor, source, trigger.id(), List.of(sub), Map.of(sub.destination(), sub.planId()),
                input.metric(), changed, boundary);
        bindings.triggerChange(actor, trigger.id(), changed ? "REPLACE_CONDITION" : "UPDATE",
                Map.of("subscription_id", sub.id(), "plan_id", sub.planId()));
        return complete(actor, input, trigger.id());
    }

    public void subscriptionEnabled(long actor, long subscriptionId, long version, boolean enabled) {
        policy.active(actor);
        var ref = store.optional("SELECT * FROM monitor_subscription WHERE id=? AND retired=FALSE",
                MonitorBindings::subscription, subscriptionId).orElseThrow(MonitorTriggerCommands::notFound);
        long probe = probeOf(actor, ref.triggerId());
        PlanRow plan = ref.planId() == null ? null : lockPlan(actor, ref.planId());
        var source = policy.lock(actor, probe);
        var trigger = lockTrigger(actor, source, ref.triggerId());
        var sub = store.optional("SELECT * FROM monitor_subscription WHERE id=? FOR UPDATE",
                MonitorBindings::subscription, subscriptionId).orElseThrow(MonitorTriggerCommands::notFound);
        if (trigger.retired() || sub.retired() || !sub.supported() || sub.triggerId() != trigger.id()
                || !Objects.equals(sub.planId(), ref.planId()) || version != sub.version()) {
            throw conflict("SUBSCRIPTION_CHANGED");
        }
        if (enabled) {
            validateActivation(source, trigger);
            validateActivation(source, trigger, sub, plan);
            policy.distinctFromLegacy(source, Set.of(sub.destination()));
        }
        if (sub.enabled() == enabled) return;
        if (!enabled) store.fenceMonitorStarts(probe, trigger.id(), sub.id(), sub.planId());
        store.jdbc.update("""
                UPDATE monitor_subscription SET version=version+1,enabled=?,after_run_id=GREATEST(after_run_id,?),
                    measure_after=CURRENT_TIMESTAMP(6),updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, enabled, bindings.boundary(probe), sub.id());
        bindings.subscriptionChange(actor, sub.id(), enabled ? "ENABLE" : "DISABLE");
    }

    private void validateActivation(Source source, Trigger trigger) {
        policy.current(source);
        if (!source.allowed()) throw conflict("SHELL_NOT_AUTHORIZED");
        if (source.revision() != trigger.revision()
                || !Objects.equals(policy.unit(source, trigger.metric()), trigger.unit())) throw conflict("PROBE_CHANGED");
    }

    private void validateActivation(Source source, Trigger trigger, Subscription sub, PlanRow plan) {
        if (!sub.matches(source, trigger.metric())) throw conflict("SUBSCRIPTION_CHANGED");
        if (plan == null) return;
        policy.inScope(source, plan);
        if (sub.agent() == null && !MonitorAiBinding.allowed(store, plan, sub, source.id(), source.version())) {
            throw conflict("TARGET_OUT_OF_SCOPE");
        }
    }

    public void delete(long actor, long triggerId, long version) {
        policy.active(actor);
        long probe = probeOf(actor, triggerId);
        var locked = lockPlans(actor, triggerId, List.of());
        var source = policy.lock(actor, probe);
        var trigger = lockTrigger(actor, source, triggerId);
        if (trigger.retired() && trigger.version() == version + 1) return;
        if (trigger.retired() || trigger.version() != version) throw conflict("TRIGGER_CHANGED");
        var subscriptions = bindings.lock(triggerId);
        bindings.requireVisible(subscriptions, locked);
        bindings.drained(probe);
        for (var sub : subscriptions) if (!sub.retired()) bindings.drained(sub);
        for (var sub : subscriptions) if (!sub.retired()) bindings.detach(actor, sub, "DELETE_RULE");
        store.jdbc.update("""
                UPDATE monitor_trigger SET retired=TRUE,enabled=FALSE,version=version+1,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=?
                """, triggerId);
        bindings.triggerChange(actor, triggerId, "DELETE");
    }

    public void wake(long actor, long planId, long version, boolean enabled) {
        wake(actor, planId, version, enabled, false);
    }

    public void wake(long actor, long planId, long version, boolean enabled, boolean includeExclusive) {
        policy.active(actor);
        PlanRow plan = lockPlan(actor, planId);
        if (plan.wakeVersion() != version) throw conflict("WAKE_CHANGED");
        if (plan.wakeEnabled() == enabled) return;
        store.jdbc.update("""
                UPDATE ai_ops_plan SET wake_enabled=?,wake_version=wake_version+1,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=?
                """, enabled, planId);
        plans.fence(plan, enabled, includeExclusive);
        store.configurationChanged(planId);
    }

    public void withdrawShell(long actor, long probeId, long probeVersion) {
        policy.active(actor);
        var locked = lockPlans(actor, null, consentPlans(actor, probeId));
        Source source = policy.lock(actor, probeId);
        if (!source.shell() || source.version() != probeVersion) throw conflict("PROBE_CHANGED");
        if (source.allowed()) consent(actor, source, false, bindings.boundary(probeId), locked);
    }

    private List<Long> consentPlans(long actor, long probe) {
        return store.jdbc.queryForList("""
                SELECT DISTINCT s.plan_id FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                JOIN ai_ops_plan a ON a.id=s.plan_id AND a.actor_id=t.owner_id AND a.deleted=FALSE
                WHERE t.probe_id=? AND t.owner_id=? AND t.retired=FALSE AND s.retired=FALSE
                """, Long.class, probe, actor);
    }

    private void consent(long actor, Source source, boolean allow, long boundary, Map<Long, PlanRow> locked) {
        if (!locked.keySet().containsAll(consentPlans(actor, source.id()))) throw conflict("REFERENCES_CHANGED");
        store.jdbc.update("""
                UPDATE monitor_probe SET consume_shell_version=?,version=version+?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, allow ? source.revision() : null, allow ? 0 : 1, source.id());
        // Neither in-flight results nor partial streaks may cross an authorization gap.
        var affected = store.jdbc.queryForList("""
                SELECT id FROM monitor_trigger WHERE probe_id=? AND retired=FALSE AND collection_revision=? AND owner_id=?
                ORDER BY id FOR UPDATE
                """, Long.class, source.id(), source.revision(), actor);
        for (long id : affected) {
            store.jdbc.update("""
                    UPDATE monitor_trigger SET hit_count=0,clear_count=0,member_state_json=NULL,
                        window_state_json=NULL,window_run_id=NULL,firing=FALSE,
                        after_run_id=GREATEST(after_run_id,?),
                        updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                    """, boundary, id);
            var subscriptions = bindings.lock(id);
            if (allow) {
                bindings.requireVisible(subscriptions, locked);
                for (var sub : subscriptions) {
                    if (!sub.retired() && sub.planId() != null) policy.inScope(source, locked.get(sub.planId()));
                }
            } else {
                // Cancel while the incident and its original binding revision are still current.
                store.fenceMonitorStarts(source.id(), id, null, null);
                for (var sub : subscriptions) {
                    if (!sub.retired() && (sub.planId() == null || locked.containsKey(sub.planId()))) {
                        bindings.invalidate(actor, sub, boundary, "SHELL_REVOKED");
                    }
                }
            }
            bindings.triggerChange(actor, id, allow ? "SHELL_GRANTED" : "SHELL_REVOKED");
        }
    }

    private long probeOf(long actor, long id) {
        return store.optional("SELECT probe_id FROM monitor_trigger WHERE id=? AND owner_id=?",
                (rs, n) -> rs.getLong(1), id, actor).orElseThrow(MonitorTriggerCommands::notFound);
    }

    private Trigger lockTrigger(long actor, Source source, long id) {
        return store.optional("""
                SELECT * FROM monitor_trigger WHERE id=? AND probe_id=? AND owner_id=? FOR UPDATE
                """, (rs, n) -> new Trigger(id, rs.getLong("version"), rs.getLong("collection_revision"),
                rs.getString("metric"), rs.getString("unit"), rs.getString("comparator"), rs.getDouble("threshold"),
                rs.getInt("consecutive"), rs.getObject("recovery_threshold", Double.class),
                rs.getInt("recovery_consecutive"), rs.getBoolean("enabled"), rs.getBoolean("retired"),
                rs.getObject("window_seconds", Integer.class)),
                id, source.id(), actor).orElseThrow(MonitorTriggerCommands::notFound);
    }

    private Map<Long, PlanRow> lockPlans(long actor, Long trigger, Collection<Long> requested) {
        var ids = new TreeSet<>(requested);
        if (trigger != null) ids.addAll(store.jdbc.queryForList("""
                SELECT plan_id FROM monitor_subscription WHERE trigger_id=? AND retired=FALSE AND plan_id IS NOT NULL
                """, Long.class, trigger));
        var locked = new HashMap<Long, PlanRow>();
        for (long id : ids) locked.put(id, lockPlan(actor, id));
        return locked;
    }

    private PlanRow lockPlan(long actor, long id) {
        return store.findPlan(id, true).filter(plan -> !plan.deleted() && plan.actorId() == actor)
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND"));
    }

    private static BusinessException notFound() {
        return new BusinessException(404, "MONITOR_TRIGGER_NOT_FOUND");
    }
}
