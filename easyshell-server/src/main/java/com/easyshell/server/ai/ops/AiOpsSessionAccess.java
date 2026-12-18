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
import java.util.Objects;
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

    record Scope(PlanRow plan, IncidentRow incident, ChatExecutionMode mode, boolean bounded,
                 Map<String, Long> hosts, List<String> networkTargets, Long draftProbeId) {
        String pinnedHost() { return incident == null || incident.subscriptionId() != null ? null : incident.agentId(); }
        boolean configuration() { return incident == null; }
        boolean hostWriteEligible() { return !hosts.isEmpty() && (!configuration() || !bounded); }
        boolean networkWriteEligible() {
            return !networkTargets.isEmpty() && (configuration() || draftProbeId != null || "FIRING".equals(incident.status()));
        }
        boolean mayWrite() { return mode == ChatExecutionMode.BUILD && hostWriteEligible(); }
        boolean mayWriteNetwork() { return mode == ChatExecutionMode.BUILD && networkWriteEligible(); }
    }

    Scope check(AiToolContext context, boolean lock) {
        var expected = context.links().operations();
        if (expected == null || expected.actorId() != context.userId() || expected.firstRunId() == null
                || context.links().investigation() || context.links().reviewRef() != null) return null;
        // Read admission after any wait on the plan. A retained callback cannot adopt a replacement start.
        var plan = store.findPlan(expected.planId(), lock || context.links().configuration()).orElse(null);
        if (plan == null || plan.actorId() != expected.actorId()) return null;
        var start = store.admittedStart(context.sessionId(), expected.actorId(), false)
                .filter(row -> expected.equals(row.operations()) && ADMITTED.contains(row.status())).orElse(null);
        if (start == null || !targets.actorActive(start.actorId())) return null;
        boolean bounded = ResourceScopes.isBound(context.scope());
        if (start.incidentId() != null) {
            IncidentRow incident = store.incident(start.incidentId())
                    .filter(row -> context.sessionId().equals(row.sessionId()) && row.actorId() == start.actorId()
                            && row.planId() == plan.id())
                    .orElse(null);
            if (incident == null) return null;
            if (incident.subscriptionId() != null) {
                // These sessions can read their own frozen metric, never a probe's full output or host tools.
                return new Scope(plan, incident, context.executionMode(), bounded, Map.of(), List.of(), null);
            }
            boolean current = contexts.current(plan, incident, true);
            var hosts = current && incident.agentId() != null
                    ? Map.of(incident.agentId(), incident.generation()) : Map.<String, Long>of();
            var allowed = restrict(context, hosts);
            boolean networkIncident = !bounded && plan.enabled() && plan.wakeEnabled() && incident.agentId() == null
                    && MonitorObservation.NETWORK_KINDS.contains(incident.trigger().kind())
                    && plan.networkTargets().contains(incident.target());
            Long draft = networkIncident ? draftProbe(start, plan, incident) : null;
            var endpoints = networkIncident && (current || draft != null) ? List.of(incident.target()) : List.<String>of();
            return new Scope(plan, incident, context.executionMode(), bounded, allowed, endpoints, draft);
        }
        if (!plan.enabled() || !start.configurationAllowed(plan)
                || store.latestConfiguration(plan.id()).filter(s -> s.sessionId().equals(context.sessionId())).isEmpty()) {
            return null;
        }
        var hosts = targets.generations(plan.definition(), plan.actorId());
        var allowed = restrict(context, hosts);
        var endpoints = bounded ? List.<String>of() : plan.networkTargets();
        return new Scope(plan, null, context.executionMode(), bounded, allowed, endpoints, null);
    }

    IncidentRow requireMetric(AiToolContext context, long subscriptionId) {
        IncidentRow incident;
        if (context.links().reviewRef() != null) {
            if (context.executionMode() != ChatExecutionMode.PLAN || context.links().operations() != null
                    || !Objects.equals(contexts.reviewSubscription(context), subscriptionId)) throw unavailable();
            incident = store.incident(Long.parseLong(context.links().reviewRef().substring(4))).orElseThrow(AiOpsSessionAccess::unavailable);
        } else {
            incident = require(context, false).incident();
        }
        if (incident == null || incident.actorId() != context.userId()
                || !Objects.equals(incident.subscriptionId(), subscriptionId)
                || ResourceScopes.isBound(context.scope())
                || !contexts.current(store.plan(incident.planId(), false), incident, true)) throw unavailable();
        return incident;
    }

    private static BusinessException unavailable() {
        return new BusinessException(403, "AI_OPS_SESSION_SCOPE_UNAVAILABLE");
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
            if (Objects.equals(hosts.get(host.hostId()), host.generation())) {
                allowed.put(host.hostId(), host.generation());
            }
        });
        return allowed;
    }

    Scope require(AiToolContext context, boolean write) {
        Scope scope = check(context, write);
        if (scope == null || write && !scope.mayWrite()) throw unavailable();
        return scope;
    }

    Scope requireNetwork(AiToolContext context, boolean write) {
        Scope scope = check(context, write);
        if (scope == null || scope.networkTargets().isEmpty() || write && !scope.mayWriteNetwork()) throw unavailable();
        return scope;
    }
}
