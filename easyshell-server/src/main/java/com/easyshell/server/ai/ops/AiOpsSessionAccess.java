package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorObservation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.easyshell.server.ai.ops.AiOpsStore.*;

@Component
@RequiredArgsConstructor
@Transactional(isolation = Isolation.READ_COMMITTED)
class AiOpsSessionAccess {
    private static final Set<String> ADMITTED = Set.of("RUNNING", "WAITING", "COMPLETED");
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final AiOpsIncidentContext contexts;

    record Scope(PlanRow plan, IncidentRow incident, Map<String, Long> hosts, boolean mayWrite, boolean bounded,
                 List<String> networkTargets, boolean mayWriteNetwork, Long draftProbeId) {
        String pinnedHost() { return incident == null || incident.subscriptionId() != null ? null : incident.agentId(); }
        boolean configuration() { return incident == null; }
    }

    Scope check(AiToolContext context, boolean lock) {
        StartRow start = store.start(context.sessionId()).orElse(null);
        if (start == null || start.runId() == null || !Long.valueOf(start.actorId()).equals(context.userId()) || !ADMITTED.contains(start.status())
                || !targets.actorActive(start.actorId())) return null;
        // Even a retained read or trial callback must observe the current wake version under the plan lock.
        PlanRow plan = store.plan(start.planId(), lock || start.incidentId() == null);
        boolean build = context.executionMode() == ChatExecutionMode.BUILD;
        boolean bounded = ResourceScopes.isBound(context.scope());
        if (start.incidentId() != null) {
            IncidentRow incident = store.incident(start.incidentId())
                    .filter(row -> row.sessionId().equals(context.sessionId()) && row.actorId() == start.actorId()
                            && row.planId() == plan.id() && plan.actorId() == row.actorId())
                    .orElse(null);
            if (incident == null) return null;
            if (incident.subscriptionId() != null) {
                // These sessions can read their own frozen metric, never a probe's full output or host tools.
                return new Scope(plan, incident, Map.of(), false, bounded, List.of(), false, null);
            }
            var hosts = contexts.current(plan, incident, true) && incident.agentId() != null
                    ? Map.of(incident.agentId(), incident.generation()) : Map.<String, Long>of();
            var allowed = restrict(context, hosts);
            boolean networkIncident = !bounded && plan.enabled() && plan.wakeEnabled() && incident.agentId() == null
                    && MonitorObservation.NETWORK_KINDS.contains(incident.trigger().kind())
                    && plan.networkTargets().contains(incident.target());
            boolean currentNetwork = networkIncident && contexts.current(plan, incident, true);
            Long draft = networkIncident ? draftProbe(start, plan, incident) : null;
            return new Scope(plan, incident, allowed, build && !allowed.isEmpty(), bounded,
                    currentNetwork || draft != null ? List.of(incident.target()) : List.of(),
                    build && (draft != null || currentNetwork && "FIRING".equals(incident.status())), draft);
        }
        if (!plan.enabled() || plan.actorId() != start.actorId() || plan.version() != start.planVersion()
                || !start.configurationAllowed(plan)
                || store.latestConfiguration(plan.id()).filter(s -> s.sessionId().equals(context.sessionId())).isEmpty()) {
            return null;
        }
        var hosts = targets.generations(plan.definition(), plan.actorId());
        var allowed = restrict(context, hosts);
        var endpoints = bounded ? List.<String>of() : plan.networkTargets();
        return new Scope(plan, null, allowed, build && !bounded && !allowed.isEmpty(), bounded,
                endpoints, build && !endpoints.isEmpty(), null);
    }

    private Long draftProbe(StartRow start, PlanRow plan, IncidentRow incident) {
        if (!"RETIRED".equals(incident.status())) return null;
        // Editing or pausing the trigger retires the incident. Its session may finish
        // trialing that exact draft, but may no longer create or mutate other probes.
        return store.optional("""
                SELECT m.probe_id FROM ai_ops_native_monitor m
                JOIN ai_ops_native_monitor_change c ON c.probe_id=m.probe_id AND c.version=m.version
                JOIN monitor_probe p ON p.id=m.probe_id AND p.version=m.probe_version
                WHERE m.plan_id=? AND m.probe_id=? AND m.endpoint=? AND m.retired=FALSE
                    AND p.managed=TRUE AND p.enabled=FALSE AND p.retired_at IS NULL
                    AND c.plan_version=? AND c.source_session_id=? AND c.actor_id=? AND c.action IN ('UPDATE','PAUSE')
                    AND m.probe_version>?
                """, (rs, n) -> rs.getLong(1), plan.id(), incident.probeId(), incident.target(),
                plan.version(), start.sessionId(), start.actorId(), incident.trigger().probeVersion()).orElse(null);
    }

    private Map<String, Long> restrict(AiToolContext context, Map<String, Long> hosts) {
        if (!ResourceScopes.isBound(context.scope())) return hosts;
        var allowed = new java.util.TreeMap<String, Long>();
        ResourceScopes.selectedHosts(context.scope()).forEach(host -> {
            if (java.util.Objects.equals(hosts.get(host.hostId()), host.generation())) {
                allowed.put(host.hostId(), host.generation());
            }
        });
        return allowed;
    }

    Scope require(AiToolContext context, boolean write) {
        Scope scope = check(context, write);
        if (scope == null || write && !scope.mayWrite()) {
            throw new BusinessException(403, "AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        }
        return scope;
    }

    Scope requireNetwork(AiToolContext context, boolean write) {
        Scope scope = check(context, write);
        if (scope == null || scope.networkTargets().isEmpty() || write && !scope.mayWriteNetwork()) {
            throw new BusinessException(403, "AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        }
        return scope;
    }
}
