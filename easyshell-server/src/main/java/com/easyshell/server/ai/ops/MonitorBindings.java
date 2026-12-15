package com.easyshell.server.ai.ops;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.*;

/** Mutations below run after the plan and source locks. A binding outlives its on/off switch. */
record MonitorBindings(AiOpsStore store) {
    record Subscription(long id, long triggerId, long version, long binding, String destination, String scope,
                        Long planId, String metric, String agent, Long generation, boolean enabled, boolean retired) {
        boolean supported() {
            return "SOURCE".equals(scope) && (planId == null
                    ? validNotification(destination) : destination.equals("PLAN:" + planId));
        }

        boolean matches(Source source, String field) {
            return !retired && metric.equals(field) && Objects.equals(agent, source.agent())
                    && Objects.equals(generation, source.generation());
        }
    }

    static Subscription subscription(ResultSet rs, int n) throws SQLException {
        return new Subscription(rs.getLong("id"), rs.getLong("trigger_id"), rs.getLong("version"),
                rs.getLong("binding_revision"), rs.getString("destination"), rs.getString("scope_key"),
                rs.getObject("plan_id", Long.class), rs.getString("authorized_metric"), rs.getString("agent_id"),
                rs.getObject("generation", Long.class), rs.getBoolean("enabled"), rs.getBoolean("retired"));
    }

    long boundary(long probe) {
        // A completed run may be trimmed even while its immutable delivery is still queued.
        return store.jdbc.queryForObject("""
                SELECT GREATEST(
                    COALESCE((SELECT MAX(id) FROM monitor_probe_run WHERE probe_id=?),0),
                    COALESCE((SELECT MAX(last_run_id) FROM monitor_trigger WHERE probe_id=? AND retired=FALSE),0))
                """, Long.class, probe, probe);
    }

    void drained(long probe) {
        if (!store.jdbc.queryForList("""
                SELECT id FROM monitor_probe_run WHERE probe_id=? AND evaluation_state IN ('PENDING','FAILED') LIMIT 1
                """, Long.class, probe).isEmpty()) throw conflict("EVALUATION_PENDING");
    }

    void drained(Subscription sub) {
        if (!store.jdbc.queryForList("""
                SELECT id FROM monitor_delivery WHERE subscription_id=?
                    AND status IN ('PENDING','FAILED','SENDING','UNKNOWN') LIMIT 1
                """, Long.class, sub.id()).isEmpty()) throw conflict("DELIVERY_PENDING");
    }

    void drainBeforeToggle(long probe) {
        // Never move a trigger boundary past an unevaluated prefix or a deferred head.
        MonitorTriggerBatch.evaluateLocked(store, probe);
        drained(probe);
    }

    void switchRule(long trigger, boolean enabled, long boundary) {
        // The fence resets member streaks on the next read. Keep the population and sample
        // identities needed to authenticate an existing episode or an undelivered recovery.
        store.jdbc.update("""
                UPDATE monitor_trigger SET enabled=?,version=version+1,after_run_id=GREATEST(after_run_id,?),
                    measure_after=CURRENT_TIMESTAMP(6),window_state_json=NULL,window_run_id=NULL,
                    hit_count=0,clear_count=0,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, enabled, boundary, trigger);
    }

    List<Subscription> lock(long trigger) {
        return store.jdbc.query("SELECT * FROM monitor_subscription WHERE trigger_id=? ORDER BY id FOR UPDATE",
                MonitorBindings::subscription, trigger);
    }

    void requireVisible(List<Subscription> subscriptions, Map<Long, AiOpsStore.PlanRow> plans) {
        for (var sub : subscriptions) {
            if (sub.retired()) continue;
            if (!sub.supported() || sub.planId() != null && !plans.containsKey(sub.planId())) {
                throw conflict("REFERENCES_CHANGED");
            }
        }
    }

    void replace(long actor, Source source, long trigger, List<Subscription> subscriptions, Map<String, Long> desired,
                 String metric, boolean changed, long boundary) {
        var additions = new LinkedHashMap<>(desired);
        boolean checked = changed;
        for (var sub : subscriptions) {
            if (!"SOURCE".equals(sub.scope())) continue;
            if (!additions.containsKey(sub.destination())) {
                if (!sub.retired()) {
                    if (!checked) drained(source.id());
                    checked = true;
                    drained(sub);
                    detach(actor, sub, "REMOVE");
                }
                continue;
            }
            Long plan = additions.remove(sub.destination());
            if (!Objects.equals(plan, sub.planId())) throw conflict("REFERENCES_CHANGED");
            if (!changed && sub.matches(source, metric)) continue;
            if (!checked && !sub.retired()) {
                drained(source.id());
                checked = true;
            }
            drained(sub);
            rebind(actor, sub, source, metric, boundary);
        }
        additions.forEach((key, plan) -> attach(actor, source, trigger, key, plan, metric, true, boundary));
    }

    void attach(long actor, Source source, long trigger, String destination, Long plan, String metric,
                boolean enabled, long boundary) {
        long id = store.insert("""
                INSERT INTO monitor_subscription(trigger_id,destination,plan_id,authorized_metric,agent_id,generation,
                    enabled,after_run_id,measure_after) VALUES(?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP(6))
                """, trigger, destination, plan, metric, source.agent(), source.generation(), enabled, boundary);
        subscriptionChange(actor, id, "CREATE");
    }

    private void rebind(long actor, Subscription sub, Source source, String metric, long boundary) {
        retireIncident(sub);
        store.jdbc.update("""
                UPDATE monitor_subscription SET version=version+1,binding_revision=binding_revision+1,
                    authorized_metric=?,agent_id=?,generation=?,enabled=?,retired=FALSE,
                    after_run_id=GREATEST(after_run_id,?),measure_after=CURRENT_TIMESTAMP(6),
                    incident_id=NULL,last_episode=0,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=?
                """, metric, source.agent(), source.generation(), sub.retired() || sub.enabled(), boundary, sub.id());
        subscriptionChange(actor, sub.id(), sub.retired() ? "REACTIVATE" : "REBIND");
    }

    void detach(long actor, Subscription sub, String action) {
        retireIncident(sub);
        store.jdbc.update("""
                UPDATE monitor_subscription SET retired=TRUE,enabled=FALSE,version=version+1,
                    incident_id=NULL,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, sub.id());
        subscriptionChange(actor, sub.id(), action);
    }

    /** Removing one destination invalidates the parent editor, never another consumer's binding or episode. */
    void detachPlan(long actor, long probe, Subscription sub, String action, boolean retireRule) {
        drained(probe);
        drained(sub);
        store.fenceMonitorStarts(probe, sub.triggerId(), sub.id(), sub.planId());
        detach(actor, sub, action);
        store.jdbc.update("""
                UPDATE monitor_trigger SET version=version+1,retired=?,enabled=CASE WHEN ? THEN FALSE ELSE enabled END,
                    updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, retireRule, retireRule, sub.triggerId());
        triggerChange(actor, sub.triggerId(), action, Map.of("plan_id", sub.planId(), "subscription_id", sub.id()));
    }

    void invalidate(long actor, Subscription sub, long boundary, String action) {
        retireIncident(sub);
        store.jdbc.update("""
                UPDATE monitor_subscription SET version=version+1,binding_revision=binding_revision+1,
                    after_run_id=GREATEST(after_run_id,?),incident_id=NULL,last_episode=0,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=?
                """, boundary, sub.id());
        subscriptionChange(actor, sub.id(), action);
    }

    private void retireIncident(Subscription sub) {
        if (sub.planId() == null) return;
        store.jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=? AND subscription_id=? AND binding_revision=? AND trigger_id=? AND status='FIRING'
                """, sub.planId(), sub.id(), sub.binding(), sub.triggerId());
    }

    void triggerChange(long actor, long id, String action) {
        triggerChange(actor, id, action, Map.of());
    }

    void triggerChange(long actor, long id, String action, Map<String, Long> context) {
        var snapshot = snapshot("""
                SELECT t.probe_id,t.probe_version,t.collection_revision,t.owner_id,t.version,t.name,t.metric,t.unit,
                    t.comparator,t.threshold,t.consecutive,t.recovery_threshold,t.recovery_consecutive,t.window_seconds,
                    t.enabled,t.retired,t.after_run_id,p.consume_shell_version
                FROM monitor_trigger t JOIN monitor_probe p ON p.id=t.probe_id WHERE t.id=?
                """, id);
        snapshot.putAll(context);
        store.jdbc.update("""
                INSERT INTO monitor_trigger_change(trigger_id,version,actor_id,action,snapshot_json) VALUES(?,?,?,?,?)
                """, id, snapshot.get("version"), actor, action, store.json(snapshot));
    }

    void subscriptionChange(long actor, long id, String action) {
        var snapshot = snapshot("""
                SELECT trigger_id,version,destination,scope_key,authorized_metric,binding_revision,plan_id,agent_id,
                    generation,enabled,retired,after_run_id FROM monitor_subscription WHERE id=?
                """, id);
        store.jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json)
                VALUES(?,?,?,?,?)
                """, id, snapshot.get("version"), actor, action, store.json(snapshot));
    }

    private Map<String, Object> snapshot(String sql, long id) {
        Map<String, Object> result = new LinkedHashMap<>();
        store.jdbc.queryForMap(sql, id).forEach((key, value) -> result.put(key.toLowerCase(Locale.ROOT), value));
        return result;
    }
}
