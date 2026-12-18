package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.MonitorTriggerBatch.Signal;
import com.easyshell.server.ai.ops.MonitorTriggerEngine.Payload;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Writes edges inside the evaluation transaction. Only the delivery consumer advances last_episode. */
final class MonitorTriggerOutbox {
    private final AiOpsStore store;
    private final List<Object[]> inserts = new ArrayList<>();

    MonitorTriggerOutbox(AiOpsStore store) {
        this.store = store;
    }

    private record Destination(long id, long trigger, long version, long binding, long triggerVersion, long after,
                               LocalDateTime measureAfter, long planVersion, long wakeVersion, boolean enabled,
                               long episode, boolean admitted, String firingStatus) {}

    void write(NamedParameterJdbcTemplate queries, long owner, long revision, Map<Long, List<Signal>> signals) {
        // Commands take plan locks before the probe. Take a non-locking snapshot here; admission checks it again.
        var destinations = queries.query("""
                SELECT s.*,t.version AS trigger_version,t.episode,a.version AS plan_version,a.wake_version,
                    a.enabled AS plan_enabled,a.wake_enabled,f.status AS firing_status,i.id AS open_incident
                FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                LEFT JOIN ai_ops_plan a ON a.id=s.plan_id AND a.actor_id=:owner AND a.deleted=FALSE
                LEFT JOIN monitor_delivery f ON f.subscription_id=s.id AND f.binding_revision=s.binding_revision
                    AND f.episode=t.episode AND f.edge='FIRING'
                LEFT JOIN ai_ops_incident i ON i.id=s.incident_id AND i.subscription_id=s.id AND i.plan_id=s.plan_id
                    AND i.actor_id=:owner AND i.probe_id=t.probe_id AND i.trigger_id=t.id AND i.trigger_episode=t.episode
                    AND i.binding_revision=s.binding_revision AND i.status='FIRING'
                WHERE s.trigger_id IN (:triggers) AND s.retired=FALSE AND (s.plan_id IS NULL OR a.id IS NOT NULL)
                ORDER BY s.trigger_id,s.id
                """, Map.of("triggers", signals.keySet(), "owner", owner), (rs, n) -> {
            var sub = MonitorBindings.subscription(rs, n);
            var evidence = signals.get(sub.triggerId()).get(0).evidence();
            if (!sub.supported() || !evidence.metric().equals(sub.metric())
                    || !Objects.equals(evidence.observationAgentId(), sub.agent())
                    || !Objects.equals(evidence.observationGeneration(), sub.generation())) {
                return null;
            }
            boolean enabled = sub.enabled()
                    && (sub.planId() == null || rs.getBoolean("plan_enabled") && rs.getBoolean("wake_enabled"));
            long episode = rs.getLong("episode");
            boolean admitted = (episode > 0 && rs.getLong("last_episode") == episode) || rs.getObject("open_incident") != null;
            return new Destination(sub.id(), sub.triggerId(), sub.version(), sub.binding(),
                    rs.getLong("trigger_version"), rs.getLong("after_run_id"), AiOpsStore.time(rs, "measure_after"),
                    rs.getLong("plan_version"), rs.getLong("wake_version"), enabled, episode, admitted,
                    rs.getString("firing_status"));
        });
        for (var destination : destinations) {
            if (destination != null) enqueue(destination, revision, signals.get(destination.trigger()));
        }
        flush();
    }

    private void enqueue(Destination sub, long revision, List<Signal> signals) {
        long episode = sub.episode();
        boolean recorded = sub.admitted() || sub.firingStatus() != null;
        boolean skipped = "SKIPPED".equals(sub.firingStatus());
        for (Signal signal : signals) {
            if (signal.episode() != episode) {
                episode = signal.episode();
                recorded = false;
                skipped = false;
            }
            long run = signal.evidence().runId();
            if (signal.recovered()) {
                // A pending firing (even one buffered above in this transaction) also needs its closing edge.
                // A pause fence restricts starts, never recovery of an already recorded episode.
                if (!recorded) continue;
            } else if (!sub.enabled() || run <= sub.after() || recorded && !skipped) {
                continue;
            }
            var evidence = signal.recovered() ? signal.evidence()
                    : MonitorPassiveWindow.forDestination(signal.evidence(), signal.covered(), sub.measureAfter());
            if (evidence == null) continue;
            String payload = store.json(new Payload(evidence, sub.planVersion(), sub.wakeVersion(), revision));
            if (skipped && !signal.recovered()) {
                if (store.jdbc.update("""
                        UPDATE monitor_delivery SET subscription_version=?,trigger_version=?,run_id=?,payload_json=?,
                            status='PENDING',available_at=CURRENT_TIMESTAMP(6),attempts=0,error=NULL
                        WHERE subscription_id=? AND binding_revision=? AND episode=? AND edge='FIRING'
                            AND status='SKIPPED' AND run_id<?
                        """, sub.version(), sub.triggerVersion(), run, payload, sub.id(), sub.binding(), episode, run) == 0) {
                    continue;
                }
            } else {
                inserts.add(new Object[]{sub.id(), sub.version(), sub.binding(), sub.triggerVersion(), episode, run,
                        signal.recovered() ? "RECOVERED" : "FIRING", payload});
                if (inserts.size() == 128) flush();
            }
            recorded = true;
            skipped = false;
        }
    }

    private void flush() {
        if (inserts.isEmpty()) return;
        store.jdbc.batchUpdate("""
                INSERT INTO monitor_delivery(subscription_id,subscription_version,binding_revision,trigger_version,
                    episode,run_id,edge,payload_json,status) VALUES(?,?,?,?,?,?,?,?,'PENDING')
                """, inserts);
        inserts.clear();
    }
}
