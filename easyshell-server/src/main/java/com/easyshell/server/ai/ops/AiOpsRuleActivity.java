package com.easyshell.server.ai.ops;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.easyshell.server.ai.ops.AiOpsCollectorApprovals.*;
import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static com.easyshell.server.ai.ops.AiOpsStore.*;

/** Shared read projection. A configured probe alone is not evidence of current authorization. */
record AiOpsRuleActivity(List<InstanceState> current, boolean completeScope, CollectorAuthorization authorization) {
    static ListProjection batch(AiOpsCollectorApprovals approvals, PlanRow plan, List<RuleRow> rows,
                                Map<String, Long> hosts, Map<Long, List<InstanceState>> states) {
        var scripts = new LinkedHashMap<Long, String>();
        for (var row : rows) {
            if (AiOpsCollectors.custom(row.definition())) scripts.put(row.id(), AiOpsCollectors.script(row.definition()));
        }
        return scripts.isEmpty() ? null : approvals.project(plan, scripts, hosts.keySet(), states);
    }

    static AiOpsRuleActivity evaluate(AiOpsCollectorApprovals approvals, PlanRow plan, RuleRow row,
                                      Map<String, Long> hosts, List<InstanceState> states, LocalDateTime now,
                                      ListProjection projection) {
        var d = row.definition();
        boolean custom = AiOpsCollectors.custom(d);
        String script = projection != null && custom ? projection.scripts().get(row.id()) : AiOpsCollectors.script(d);
        var current = states.stream().filter(state -> {
            var instance = state.instance();
            return !row.deleted() && state.probeVersion() != null && instance.ruleVersion() == row.probeRevision()
                    && Objects.equals(hosts.get(instance.agentId()), instance.generation())
                    && instance.agentId().equals(state.probeAgent())
                    && (d.agentId() == null || d.agentId().equals(instance.agentId()))
                    && Objects.equals(script, state.script())
                    && (state.probeEnabled() ? "ACTIVE" : "PAUSED").equals(instance.status());
        }).toList();
        int expected = d.agentId() == null ? hosts.size() : hosts.containsKey(d.agentId()) ? 1 : 0;
        boolean complete = expected > 0 && current.size() == expected;
        if (!custom) return new AiOpsRuleActivity(current, complete, CollectorAuthorization.notRequired());
        var grants = current.stream().map(InstanceState::instance).sorted(Comparator.comparing(Instance::agentId))
                .map(i -> new ProbeGrant(i.probeId(), i.agentId(), i.generation())).toList();
        return new AiOpsRuleActivity(current, complete,
                approvals.currentAuthorization(plan, row, script, grants, complete, now, projection));
    }

    boolean active(InstanceState state) {
        return state.probeEnabled() && authorization.permitsInstance(state.instance());
    }

    private record ActiveProbe(RuleInput definition, String agent, LocalDateTime approvedAt) {}

    static Monitoring monitoring(AiOpsStore store, AiOpsCollectorApprovals approvals, PlanRow plan,
                                 Map<String, Long> hosts) {
        var rows = store.enabledRules(plan.id());
        if (rows.isEmpty()) return new Monitoring(0, 0);
        var states = store.activeInstances(plan).stream().collect(Collectors.groupingBy(InstanceState::ruleId));
        if (states.isEmpty()) return new Monitoring(0, 0);
        var projection = batch(approvals, plan, rows, hosts, states);
        // Custom collector grants already enforce continuous membership in currentAuthorization.
        var cluster = "cluster".equals(plan.definition().targetType());
        var joined = cluster && rows.stream().anyMatch(row -> !AiOpsCollectors.custom(row.definition()))
                ? new AiOpsMembership(store.jdbc, plan.definition()).membershipSince(hosts.keySet())
                : Map.<String, LocalDateTime>of();
        var now = LocalDateTime.now();
        var active = new HashMap<Long, ActiveProbe>();
        for (var row : rows) {
            var instances = states.get(row.id());
            if (instances == null || !row.enabled()) continue;
            var activity = evaluate(approvals, plan, row, hosts, instances, now, projection);
            if (activity.current().isEmpty()) continue;
            var auth = activity.authorization();
            if (auth.blocked() != null && auth.blocked().status() == CollectorTrialStatus.UNKNOWN) return null;
            for (var state : activity.current()) {
                if (!activity.active(state)) continue;
                var instance = state.instance();
                if (cluster && !AiOpsCollectors.custom(row.definition()) && (state.probeCreatedAt() == null
                        || joined.getOrDefault(instance.agentId(), LocalDateTime.MAX).isAfter(state.probeCreatedAt()))) continue;
                active.put(instance.probeId(), new ActiveProbe(row.definition(), instance.agentId(), auth.approvedAt()));
            }
        }
        var samples = store.periodicSamples(plan, active.keySet());
        // A missing plan-version fence cannot establish which samples belong to the current scope.
        if (samples.size() != active.size()) return null;
        long sampled = 0;
        for (var entry : samples.entrySet()) {
            var probe = active.get(entry.getKey());
            var sample = entry.getValue();
            if (!probe.agent().equals(sample.agent())) continue;
            if (probe.approvedAt() != null && sample.startedAt().isBefore(probe.approvedAt())) continue;
            if (sample.metrics() == null) return null;
            if (store.validReading(probe.definition(), sample.metrics())) sampled++;
        }
        return new Monitoring(active.size(), sampled);
    }
}
