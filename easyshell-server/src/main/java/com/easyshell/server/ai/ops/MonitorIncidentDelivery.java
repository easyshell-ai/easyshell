package com.easyshell.server.ai.ops;

import java.time.Duration;
import java.util.Objects;

import static com.easyshell.server.ai.ops.AiOpsModels.Evidence;
import static com.easyshell.server.ai.ops.AiOpsModels.Trend;
import static com.easyshell.server.ai.ops.AiOpsStore.IncidentRow;
import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.MonitorTriggerDelivery.Edge;

/** Called inside the delivery claim transaction, with the plan and probe locked in that order. */
record MonitorIncidentDelivery(AiOpsStore store, MonitorDeliveryScope scope, PlanRow plan) {
    boolean fire(Edge edge) {
        var previous = scope.incidentId() == null ? null : store.incident(scope.incidentId(), true).orElse(null);
        if (scope.lastEpisode() > edge.episode()) return false;
        boolean open = scope.firing() && scope.episode() == edge.episode();
        if (previous != null && "FIRING".equals(previous.status())) {
            if (scope.owns(previous, edge.episode())) {
                if (open) rearm(edge, previous);
                return true;
            }
            // Older consumers could skip a revoked recovery and leave its pointer open indefinitely.
            if (!skippedRecovery(previous, edge)) return false;
            retire(previous);
            previous = null;
        }
        if (scope.lastEpisode() == edge.episode()) return false;
        String recurrence = previousSession(previous, edge);
        String session = AiOpsStore.newSession(true);
        long incident = create(edge, session, recurrence);
        // A short episode can open and clear in the same evaluation batch. Keep both facts, never start it late.
        if (open) store.queue(plan.id(), plan.version(), plan.actorId(), incident, session);
        store.jdbc.update("""
                UPDATE monitor_subscription SET incident_id=?,last_episode=? WHERE id=? AND binding_revision=?
                """, incident, edge.episode(), scope.sub().id(), edge.binding());
        return true;
    }

    private boolean skippedRecovery(IncidentRow previous, Edge edge) {
        return scope.lastEpisode() < edge.episode() && scope.owns(previous, scope.lastEpisode())
                && store.optional("""
                    SELECT id FROM monitor_delivery WHERE subscription_id=? AND binding_revision=? AND episode=?
                        AND edge='RECOVERED' AND status='SKIPPED' AND id<? AND run_id>? AND run_id<?
                    """, (rs, n) -> rs.getLong(1), scope.sub().id(), edge.binding(), scope.lastEpisode(),
                edge.id(), previous.latest().runId(), edge.run()).isPresent();
    }

    private String previousSession(IncidentRow previous, Edge edge) {
        if (previous == null || !"RECOVERED".equals(previous.status()) || previous.triggerEpisode() == null
                || previous.triggerEpisode() >= edge.episode() || !scope.owns(previous, previous.triggerEpisode())
                || previous.recovery() == null || previous.recovery().runId() >= edge.run()) return null;
        return store.start(previous.sessionId())
                .filter(start -> start.runId() != null && Objects.equals(start.incidentId(), previous.id()) && start.planId() == plan.id()
                        && start.actorId() == plan.actorId())
                .map(AiOpsStore.StartRow::sessionId).orElse(null);
    }

    private long create(Edge edge, String session, String previous) {
        Evidence evidence = edge.payload().evidence();
        String frozen = store.json(evidence);
        var trend = new Trend(evidence.observedAt(), evidence.observedAt(), 1,
                evidence.value(), evidence.value(), evidence.value(), 0);
        var sub = scope.sub();
        // For subscriptions binding_revision pins the destination; binding_version pins the collection.
        // Neither depends on raw history retention, nor on the mutable attempt in monitor_delivery.
        return store.insert("""
                INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,agent_id,
                    generation,observation_agent_id,observation_generation,status,session_id,previous_session_id,
                    trigger_json,latest_json,trend_json,started_at,updated_at,subscription_id,subscription_version,
                    binding_revision,trigger_id,trigger_version,trigger_episode,wake_version)
                VALUES(?,?,?,?,?,?,?,?,?,?,'FIRING',?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, plan.id(), evidence.probeId(), evidence.probeVersion(), edge.payload().collectionRevision(),
                plan.actorId(), evidence.target(), sub.agent(), sub.generation(), evidence.observationAgentId(),
                evidence.observationGeneration(), session, previous, frozen, frozen, store.json(trend), evidence.observedAt(),
                evidence.observedAt(), sub.id(), edge.subscriptionVersion(), edge.binding(), sub.triggerId(),
                edge.triggerVersion(), edge.episode(), edge.payload().wakeVersion());
    }

    private void rearm(Edge edge, IncidentRow incident) {
        if (edge.run() <= incident.latest().runId() || !store.rearm(incident, plan)) return;
        Evidence evidence = edge.payload().evidence();
        store.jdbc.update("""
                UPDATE ai_ops_incident SET subscription_version=?,trigger_version=?,wake_version=?,
                    latest_json=?,trend_json=?,updated_at=? WHERE id=?
                """, edge.subscriptionVersion(), edge.triggerVersion(), plan.wakeVersion(), store.json(evidence),
                store.json(append(incident, evidence)), evidence.observedAt(), incident.id());
    }

    boolean recover(Edge edge, boolean authorized) {
        if (scope.incidentId() == null || scope.lastEpisode() != edge.episode() || plan.actorId() != scope.owner()) {
            return false;
        }
        var incident = store.incident(scope.incidentId(), true).orElse(null);
        if (incident == null || !scope.owns(incident, edge.episode()) || edge.run() <= incident.latest().runId()
                || !"FIRING".equals(incident.status())) return false;
        if (!authorized) {
            // Close only the prior episode. Do not disclose a reading collected after access was withdrawn.
            retire(incident);
            return false;
        }
        Evidence evidence = edge.payload().evidence();
        String frozen = store.json(evidence);
        store.jdbc.update("""
                UPDATE ai_ops_incident SET status='RECOVERED',latest_json=?,recovery_json=?,trend_json=?,
                    updated_at=?,recovered_at=? WHERE id=? AND status='FIRING'
                """, frozen, frozen, store.json(append(incident, evidence)), evidence.observedAt(),
                evidence.observedAt(), incident.id());
        cancelPending(incident);
        return true;
    }

    private void retire(IncidentRow incident) {
        store.jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND status='FIRING'
                """, incident.id());
        store.jdbc.update("""
                UPDATE monitor_subscription SET incident_id=NULL,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND binding_revision=? AND incident_id=?
                """, scope.sub().id(), scope.sub().binding(), incident.id());
        cancelPending(incident);
    }

    private void cancelPending(IncidentRow incident) {
        store.jdbc.update("""
                UPDATE ai_ops_start SET status='CANCELLED',error='AI_OPS_SCOPE_UNAVAILABLE'
                WHERE incident_id=? AND session_id=? AND status='PENDING' AND run_id IS NULL
                """, incident.id(), incident.sessionId());
    }

    private static Trend append(IncidentRow incident, Evidence evidence) {
        var prior = incident.trend();
        return new Trend(prior.from(), evidence.observedAt(), prior.samples() + 1,
                Math.min(prior.min(), evidence.value()), Math.max(prior.max(), evidence.value()), evidence.value(),
                Math.max(0, Duration.between(incident.startedAt(), evidence.observedAt()).toSeconds()));
    }
}
