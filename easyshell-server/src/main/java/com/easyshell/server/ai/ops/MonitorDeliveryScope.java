package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;

import static com.easyshell.server.ai.ops.AiOpsModels.Evidence;
import static com.easyshell.server.ai.ops.AiOpsStore.IncidentRow;
import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.MonitorTriggerEngine.Payload;

/** Reconstructed from the live binding at delivery, admission and bind. No raw run is needed for proof. */
record MonitorDeliveryScope(MonitorBindings.Subscription sub, MonitorTriggerPolicy.Source source,
                            long owner, String target, String name, String metric, String unit,
                            String comparator, double threshold, Double recoveryThreshold,
                            long triggerVersion, boolean enabled, long afterRun, long lastRun,
                            boolean firing, long episode, long lastEpisode, Long incidentId, MonitorPassiveState members,
                            LocalDateTime boundAt) {

    static Optional<MonitorDeliveryScope> find(AiOpsStore store, long subscriptionId) {
        return find(store, subscriptionId, null);
    }

    // Only runs marked while enabled can reach the outbox. A stop may still leave an incident to close.
    static Optional<MonitorDeliveryScope> find(AiOpsStore store, long subscriptionId, Long recoveryEpisode) {
        return store.optional("""
                SELECT s.*,t.name,t.version AS trigger_version,t.metric,t.unit,t.comparator,t.threshold,
                       t.recovery_threshold,t.enabled AS trigger_enabled,t.after_run_id AS trigger_after,
                       t.last_run_id,t.firing,t.episode,p.id AS probe_id,p.created_by,p.version AS probe_version,
                       p.kind,p.target,p.target_agent_id,p.target_generation,p.collection_revision,
                       p.consume_shell_version,p.trigger_mode,p.result_contract_json,p.config_json,p.trigger_cutover_run_id,
                       p.alert_json,p.interval_seconds,p.script_content IS NULL AS script_free,t.member_state_json,
                       CASE WHEN c.action='OUT_OF_SCOPE' THEN NULL ELSE COALESCE(c.created_at,s.created_at) END AS bound_at
                FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                JOIN monitor_probe p ON p.id=t.probe_id AND p.created_by=t.owner_id
                    AND p.collection_revision=t.collection_revision
                """ + AiOpsHostBindings.BINDING_CHANGE + """
                WHERE s.id=? AND s.retired=FALSE AND t.retired=FALSE AND p.retired_at IS NULL
                  AND p.managed=FALSE AND p.trigger_mode<>'SHADOW'
                  AND (p.enabled=TRUE OR (s.plan_id IS NOT NULL AND s.incident_id IS NOT NULL AND s.last_episode=?))
                """, (rs, n) -> new MonitorDeliveryScope(MonitorBindings.subscription(rs, n),
                new MonitorTriggerPolicy.Source(rs.getLong("probe_id"), rs.getLong("probe_version"),
                        rs.getLong("collection_revision"), rs.getString("kind"), rs.getString("target_agent_id"),
                        rs.getObject("target_generation", Long.class), rs.getString("result_contract_json"),
                        null, rs.getString("trigger_mode"), rs.getObject("consume_shell_version", Long.class),
                        MonitorPassiveContract.read(store, rs), rs.getInt("interval_seconds")),
                rs.getLong("created_by"), observedTarget(store, rs.getString("kind"), rs.getString("target"),
                        rs.getString("config_json")), rs.getString("name"), rs.getString("metric"),
                rs.getString("unit"), rs.getString("comparator"), rs.getDouble("threshold"),
                rs.getObject("recovery_threshold", Double.class), rs.getLong("trigger_version"),
                rs.getBoolean("trigger_enabled"), Math.max(rs.getLong("trigger_cutover_run_id"),
                        Math.max(rs.getLong("trigger_after"), rs.getLong("after_run_id"))),
                rs.getLong("last_run_id"), rs.getBoolean("firing"), rs.getLong("episode"),
                rs.getLong("last_episode"), rs.getObject("incident_id", Long.class),
                store.read(rs.getString("member_state_json"), MonitorPassiveState.class),
                AiOpsStore.time(rs, "bound_at")), subscriptionId, recoveryEpisode);
    }

    private static String observedTarget(AiOpsStore store, String kind, String host, String config) {
        if (!"HTTP".equals(kind) && !"BANDWIDTH".equals(kind) && !"TCP".equals(kind)) return host;
        JsonNode fields = config == null || config.isBlank() ? MissingNode.getInstance() : store.read(config, JsonNode.class);
        if (!"TCP".equals(kind)) return fields.path("url").asText(host);
        return (host.contains(":") ? "[" + host + "]" : host) + ":" + fields.path("port").asInt();
    }

    boolean edge(Evidence evidence, boolean recovery) {
        if (!recovery) return AiOpsIncidents.breach(evidence);
        if (evidence.passive() != null && "ANY".equals(evidence.passive().aggregation())) {
            return evidence.passive().covered() == evidence.passive().expected()
                    && evidence.passive().members().size() == evidence.passive().expected()
                    && evidence.passive().members().stream().noneMatch(member ->
                    AiOpsIncidents.breach(comparator, member.value(), threshold)
                            || recoveryThreshold != null && AiOpsIncidents.breach(comparator, member.value(), recoveryThreshold));
        }
        return !AiOpsIncidents.breach(evidence) && (recoveryThreshold == null
                || !AiOpsIncidents.breach(comparator, evidence.value(), recoveryThreshold));
    }

    boolean authorized(AiOpsStore store, AiOpsTargets targets, PlanRow plan) {
        if (!sub.supported() || !source.allowed() || !sub.matches(source, metric)
                || !Double.isFinite(threshold) || recoveryThreshold != null && !Double.isFinite(recoveryThreshold)
                || !(AiOpsRules.COMPARATORS.contains(comparator) || "NE".equals(comparator))
                || !Objects.equals(sub.planId(), plan == null ? null : plan.id())
                || plan != null && (!plan.enabled() || plan.actorId() != owner)) return false;
        if (plan != null && MonitorObservation.NETWORK_KINDS.contains(source.kind())
                && !MonitorAiBinding.allowed(store, plan, sub, source.id(), source.version())) return false;
        var policy = new MonitorTriggerPolicy(store, targets);
        try {
            policy.active(owner);
            var live = policy.current(source);
            if (live != null && (members == null || !members.current(live))) return false;
            if (plan != null) policy.inScope(source, plan, boundAt);
            return policy.unit(source, metric).equals(Objects.toString(unit, ""));
        } catch (BusinessException revoked) {
            // An unavailable permission store is not evidence that a grant was revoked.
            if (revoked.getCode() != 400 && revoked.getCode() != 403 && revoked.getCode() != 409) throw revoked;
            return false;
        }
    }

    boolean matches(Evidence evidence, long collectionRevision) {
        return source.revision() == collectionRevision && evidence != null && evidence.observedAt() != null
                && evidence.probeId() == source.id() && evidence.runId() > 0 && evidence.runId() <= lastRun
                && source.kind().equals(evidence.kind()) && target.equals(evidence.target())
                && Objects.equals(source.agent(), evidence.observationAgentId())
                && Objects.equals(source.generation(), evidence.observationGeneration())
                && metric.equals(evidence.metric()) && Objects.toString(unit, "").equals(Objects.toString(evidence.unit(), ""))
                && comparator.equals(evidence.comparator()) && Double.isFinite(threshold)
                && threshold == evidence.threshold() && Double.isFinite(evidence.value())
                && (MonitorPassiveContract.passive(source.kind())
                    ? MonitorPassiveWindow.matches(source.passive(), members, evidence) : evidence.passive() == null);
    }

    boolean accepts(Payload payload, long subscriptionVersion, long conditionVersion, PlanRow plan) {
        // A name or sibling edit increments the trigger version without moving its effective boundary.
        return enabled && sub.enabled() && sub.version() == subscriptionVersion
                && conditionVersion > 0 && conditionVersion <= triggerVersion
                && payload.evidence().runId() > afterRun
                && (plan == null ? payload.planVersion() == 0 && payload.wakeVersion() == 0
                : plan.wakeEnabled() && plan.version() == payload.planVersion() && plan.wakeVersion() == payload.wakeVersion());
    }

    boolean owns(IncidentRow incident, long edgeEpisode) {
        return Objects.equals(incidentId, incident.id()) && Objects.equals(sub.planId(), incident.planId())
                && incident.actorId() == owner && incident.probeId() == source.id()
                && Objects.equals(incident.agentId(), sub.agent()) && Objects.equals(incident.generation(), sub.generation())
                && Objects.equals(incident.subscriptionId(), sub.id()) && Objects.equals(incident.bindingRevision(), sub.binding())
                && Objects.equals(incident.triggerId(), sub.triggerId()) && Objects.equals(incident.triggerEpisode(), edgeEpisode)
                && matches(incident.trigger(), incident.bindingVersion());
    }

    boolean current(AiOpsStore store, AiOpsTargets targets, PlanRow plan, IncidentRow incident) {
        if (!owns(incident, episode) || !firing || lastEpisode != episode || !authorized(store, targets, plan)
                || !Objects.equals(incident.wakeVersion(), plan.wakeVersion())) return false;
        return store.optional("""
                SELECT payload_json,run_id FROM monitor_delivery
                WHERE subscription_id=? AND binding_revision=? AND episode=? AND edge='FIRING' AND status='DONE'
                  AND subscription_version=? AND trigger_version=?
                """, (rs, n) -> {
            Payload payload = store.read(rs.getString(1), Payload.class);
            return payload != null && matches(payload.evidence(), payload.collectionRevision())
                    && edge(payload.evidence(), false) && payload.evidence().runId() == rs.getLong(2)
                    && payload.evidence().equals(incident.latest())
                    && accepts(payload, incident.subscriptionVersion(), incident.triggerVersion(), plan);
        }, sub.id(), sub.binding(), episode, incident.subscriptionVersion(), incident.triggerVersion()).orElse(false);
    }
}
