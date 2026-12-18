package com.easyshell.server.ai.ops;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.AiOpsStore.time;
import static com.easyshell.server.ai.ops.MonitorBindings.Subscription;

/** The plan is locked. Scope changes fence just the affected subscriptions, including silent ones. */
record AiOpsHostBindings(AiOpsStore store) {
    private record Change(Subscription sub, long probe, boolean pendingStart, String action) {}
    private record Condition(long boundary, boolean shared, boolean needsIsolation) {}

    // Switches, plan edits and unrelated audit entries do not grant a new membership epoch.
    static final String BINDING_CHANGE = """
            LEFT JOIN monitor_subscription_change c ON c.id=(
                SELECT h.id FROM monitor_subscription_change h WHERE h.subscription_id=s.id
                    AND h.action IN ('CREATE','REBIND','REACTIVATE','OUT_OF_SCOPE','SCOPE_RETURNED')
                ORDER BY h.version DESC,h.id DESC LIMIT 1)
            """;

    void reconcile(PlanRow plan, Map<String, Long> hosts, Map<String, LocalDateTime> membership) {
        var changes = new LinkedHashMap<Long, Change>();
        store.jdbc.query("""
                SELECT s.*,t.probe_id,c.action,COALESCE(c.created_at,s.created_at) AS bound_at,
                    a.incident_id AS pending_start
                FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                JOIN monitor_probe p ON p.id=t.probe_id AND p.created_by=t.owner_id
                LEFT JOIN ai_ops_start a ON a.incident_id=s.incident_id AND a.status='PENDING' AND a.run_id IS NULL
                """ + BINDING_CHANGE + """
                WHERE s.plan_id=? AND s.retired=FALSE AND s.agent_id IS NOT NULL AND t.owner_id=? AND t.retired=FALSE
                ORDER BY t.probe_id,t.id,s.id
                """, rs -> {
            var sub = MonitorBindings.subscription(rs, 0);
            if (!sub.supported()) return;
            boolean present = sub.generation() != null && Objects.equals(hosts.get(sub.agent()), sub.generation());
            boolean absent = "OUT_OF_SCOPE".equals(rs.getString("action"));
            var joined = membership.get(sub.agent());
            // A remove and an add may have committed between sweeps, with the same host generation.
            boolean rejoined = joined != null && joined.isAfter(time(rs, "bound_at"));
            if (present ? absent || rejoined : !absent) {
                changes.put(sub.id(), new Change(sub, rs.getLong("probe_id"), rs.getObject("pending_start") != null,
                        present ? "SCOPE_RETURNED" : "OUT_OF_SCOPE"));
            }
        }, plan.id(), plan.actorId());
        if (changes.isEmpty()) return;

        var jdbc = new NamedParameterJdbcTemplate(store.jdbc);
        var probes = changes.values().stream().map(Change::probe).distinct().toList();
        var locked = jdbc.queryForList("""
                SELECT id FROM monitor_probe WHERE created_by=:owner AND id IN (:ids) ORDER BY id FOR UPDATE
                """, Map.of("owner", plan.actorId(), "ids", probes), Long.class);
        if (!locked.equals(probes)) throw new IllegalStateException("Host binding sources changed");

        var conditions = new LinkedHashMap<Long, Condition>();
        jdbc.query("""
                SELECT t.id,t.consecutive,t.hit_count,t.firing,p.kind,t.window_seconds,
                    GREATEST(t.last_run_id,t.after_run_id) AS cursor_id,
                    s.id AS sub_id,s.version AS sub_version,s.binding_revision,
                    EXISTS (SELECT 1 FROM monitor_subscription other WHERE other.trigger_id=t.id
                        AND other.retired=FALSE AND other.id<>s.id) AS shared_condition,
                    GREATEST(t.after_run_id,t.last_run_id,
                        COALESCE((SELECT MAX(r.id) FROM monitor_probe_run r WHERE r.probe_id=t.probe_id),0),
                        COALESCE((SELECT MAX(t2.last_run_id) FROM monitor_trigger t2
                            WHERE t2.probe_id=t.probe_id AND t2.retired=FALSE),0)) AS boundary
                FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                JOIN monitor_probe p ON p.id=t.probe_id
                WHERE s.id IN (:ids) AND s.plan_id=:plan AND t.owner_id=:owner AND t.retired=FALSE AND s.retired=FALSE
                ORDER BY t.id,s.id FOR UPDATE
                """, Map.of("ids", changes.keySet(), "plan", plan.id(), "owner", plan.actorId()), rs -> {
            var original = changes.get(rs.getLong("sub_id")).sub();
            if (original.triggerId() != rs.getLong("id") || original.version() != rs.getLong("sub_version")
                    || original.binding() != rs.getLong("binding_revision")) {
                throw new IllegalStateException("Host binding changed");
            }
            long boundary = rs.getLong("boundary");
            // A heartbeat received during absence may not have a run ID yet.
            // A window can already hold a qualifying reading before its first hit is counted.
            boolean streak = rs.getObject("window_seconds") != null
                    || "HEARTBEAT".equals(rs.getString("kind")) || rs.getBoolean("firing")
                    || rs.getInt("hit_count") > 0 || boundary > rs.getLong("cursor_id");
            conditions.put(rs.getLong("id"), new Condition(boundary, rs.getBoolean("shared_condition"),
                    rs.getInt("consecutive") > 1 && streak));
        });
        var reset = new ArrayList<Object[]>();
        var invalidate = new ArrayList<Object[]>();
        var stale = new ArrayList<Object[]>();
        for (var change : changes.values()) {
            var sub = change.sub();
            var condition = conditions.get(sub.triggerId());
            if (condition == null) throw new IllegalStateException("Host binding changed");
            if (change.pendingStart()) store.fenceMonitorStarts(change.probe(), sub.triggerId(), sub.id(), plan.id());
            stale.add(new Object[]{sub.id(), sub.binding()});
            long trigger = sub.triggerId();
            if (!condition.shared()) {
                reset.add(new Object[]{condition.boundary(), trigger});
            } else if (condition.needsIsolation()) {
                trigger = isolate(plan.actorId(), trigger, condition.boundary());
            }
            invalidate.add(new Object[]{trigger, condition.boundary(), sub.id(), sub.binding()});
        }
        if (!reset.isEmpty()) {
            store.jdbc.batchUpdate("""
                    UPDATE monitor_trigger SET hit_count=0,clear_count=0,firing=FALSE,window_state_json=NULL,window_run_id=NULL,
                        after_run_id=GREATEST(after_run_id,?),measure_after=CURRENT_TIMESTAMP(6),
                        updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                    """, reset);
        }
        store.jdbc.batchUpdate("""
                UPDATE monitor_delivery SET status='SKIPPED',error='AI_OPS_SCOPE_UNAVAILABLE'
                WHERE subscription_id=? AND binding_revision=? AND edge='FIRING' AND status='PENDING'
                """, stale);
        jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=:plan AND actor_id=:actor AND subscription_id IN (:ids) AND status='FIRING'
                    AND EXISTS (SELECT 1 FROM monitor_subscription s WHERE s.id=ai_ops_incident.subscription_id
                        AND s.trigger_id=ai_ops_incident.trigger_id AND s.binding_revision=ai_ops_incident.binding_revision)
                """, Map.of("plan", plan.id(), "actor", plan.actorId(), "ids", changes.keySet()));
        store.jdbc.batchUpdate("""
                UPDATE monitor_subscription SET trigger_id=?,version=version+1,binding_revision=binding_revision+1,
                    after_run_id=GREATEST(after_run_id,?),measure_after=CURRENT_TIMESTAMP(6),
                    incident_id=NULL,last_episode=0,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND binding_revision=?
                """, invalidate);
        audit(jdbc, plan.actorId(), changes);
    }

    // A shared condition owns one streak. Split only when reusing that streak would admit a returning
    // subscriber early. Keep the source, subscription identity and all unaffected episodes intact.
    private long isolate(long actor, long original, long boundary) {
        long trigger = store.insert("""
                INSERT INTO monitor_trigger(probe_id,probe_version,collection_revision,owner_id,name,metric,unit,
                    comparator,threshold,consecutive,recovery_threshold,recovery_consecutive,enabled,after_run_id,
                    measure_after,member_state_json,window_seconds)
                SELECT probe_id,probe_version,collection_revision,owner_id,name,metric,unit,
                    comparator,threshold,consecutive,recovery_threshold,recovery_consecutive,enabled,?,
                    CURRENT_TIMESTAMP(6),member_state_json,window_seconds
                FROM monitor_trigger WHERE id=? AND owner_id=? AND retired=FALSE
                """, boundary, original, actor);
        store.jdbc.update("UPDATE monitor_trigger SET version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?", original);
        var bindings = new MonitorBindings(store);
        bindings.triggerChange(actor, original, "SCOPE_SPLIT");
        bindings.triggerChange(actor, trigger, "SCOPE_SPLIT");
        return trigger;
    }

    private void audit(NamedParameterJdbcTemplate jdbc, long actor, Map<Long, Change> changes) {
        List<Object[]> audit = new ArrayList<>();
        for (var row : jdbc.queryForList("""
                SELECT id,trigger_id,version,destination,scope_key,authorized_metric,binding_revision,plan_id,agent_id,
                    generation,enabled,retired,after_run_id FROM monitor_subscription WHERE id IN (:ids)
                """, Map.of("ids", changes.keySet()))) {
            long id = ((Number) row.remove("id")).longValue();
            var snapshot = new LinkedHashMap<String, Object>();
            row.forEach((key, value) -> snapshot.put(key.toLowerCase(Locale.ROOT), value));
            audit.add(new Object[]{id, snapshot.get("version"), actor, changes.get(id).action(), store.json(snapshot)});
        }
        store.jdbc.batchUpdate("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json)
                VALUES(?,?,?,?,?)
                """, audit);
    }
}
