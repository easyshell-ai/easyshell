package com.easyshell.server.ai.ops;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.Objects;

/** AI network subscriptions are scoped to the approved endpoint, even across a plan pause. */
final class MonitorAiBinding {
    private MonitorAiBinding() {}

    static boolean allowed(AiOpsStore store, AiOpsStore.PlanRow plan, MonitorBindings.Subscription sub,
                           long probeId, long probeVersion) {
        if (!Objects.equals(sub.planId(), plan.id()) || sub.retired()) return false;
        // Only an explicit owner rebind replaces the original grant. A scope invalidation can
        // increment binding_revision too, so equality with the initial revision is insufficient.
        return store.optional("""
                SELECT c.action,c.actor_id,c.snapshot_json FROM monitor_trigger t
                JOIN monitor_probe p ON p.id=t.probe_id AND p.created_by=t.owner_id
                LEFT JOIN monitor_subscription_change c ON c.subscription_id=?
                    AND c.action IN ('AI_SUBSCRIBE','REACTIVATE','REBIND')
                    AND p.kind IN ('HTTP','TCP','PING','BANDWIDTH')
                WHERE t.id=? AND t.probe_id=? AND t.owner_id=? AND t.retired=FALSE
                ORDER BY c.id DESC LIMIT 1
                """, (rs, n) -> {
            if (rs.getString("action") == null) return true;
            if (rs.getLong("actor_id") != plan.actorId()) return false;
            if (!"AI_SUBSCRIBE".equals(rs.getString("action"))) return true;
            return new Grant(rs.getLong("actor_id"), rs.getString("snapshot_json")).allowed(store, plan.actorId(),
                    plan.id(), plan.networkTargets(), sub.binding(), sub.metric(), probeId, probeVersion);
        }, sub.id(), sub.triggerId(), probeId, plan.actorId()).orElse(false);
    }

    record Grant(long actor, String snapshot) {
        boolean allowed(AiOpsStore store, long owner, long plan, Collection<String> endpoints,
                        long binding, String metric, long probeId, long probeVersion) {
            if (owner != actor || endpoints.isEmpty()) return false;
            JsonNode grant;
            try {
                grant = store.read(snapshot, JsonNode.class);
            } catch (IllegalStateException invalid) {
                return false;
            }
            if (grant == null || !grant.path("endpoint").isTextual() || grant.path("sessionId").asText("").isBlank()) {
                return false;
            }
            long revision = grant.path("bindingRevision").asLong(0);
            return revision > 0 && revision <= binding
                    && grant.path("probeId").asLong(-1) == probeId
                    && grant.path("probeVersion").asLong(-1) == probeVersion
                    && grant.path("planId").asLong(-1) == plan
                    && metric.equals(grant.path("metric").textValue())
                    && endpoints.contains(grant.path("endpoint").textValue());
        }
    }
}
