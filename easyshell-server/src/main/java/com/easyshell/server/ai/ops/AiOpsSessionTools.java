package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.OpsSessionToolProvider;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorCustomReadOnlyScript;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.easyshell.server.ai.ops.AiOpsModels.*;

/** Exact operation allowlist. A present value, including an empty array, replaces ordinary chat tools. */
@Component
@RequiredArgsConstructor
public class AiOpsSessionTools implements OpsSessionToolProvider {
    private static final Set<String> CONFIG_READ = Set.of("describeOpsPlan", "readOpsNetworkProbe");
    private static final Set<String> INCIDENT_READ = Set.of("readOpsIncident", "readOpsNetworkProbe");
    private static final Set<String> RULE_READ = Set.of("listOpsRules", "inspectOpsRule", "readOpsRuleSample");
    private static final Set<String> RULE_WRITE = Set.of("createOpsRule", "updateOpsRule", "deleteOpsRule",
            "setOpsRuleEnabled", "tryOpsRule");
    private static final Set<String> NATIVE_READ = Set.of("listOpsNetworkMonitors", "inspectOpsNetworkMonitor");
    private static final Set<String> REUSE_READ = Set.of("findReusableOpsNetworkMonitors");
    private static final Set<String> REUSE_WRITE = Set.of("reuseOpsNetworkMonitor");
    private static final Set<String> NATIVE_WRITE = Set.of("updateOpsNetworkMonitor", "setOpsNetworkMonitorEnabled",
            "tryOpsNetworkMonitor");
    private static final Set<String> NATIVE_MANAGE = Set.of("createOpsNetworkMonitor", "deleteOpsNetworkMonitor");
    private final AiOpsSessionAccess sessions;
    private final AiOpsStore store;
    private final AiOpsRules rules;
    private final AiOpsIncidents incidents;
    private final AiOpsIncidentContext contexts;
    private final AiOpsNativeMonitors nativeMonitors;

    @Override
    public String operationsInstructions(AiToolContext context) {
        if (context.sessionId() == null || !context.sessionId().startsWith("ops_config_")) return "";
        return """
                Configure this operations plan with the user. First use describeOpsPlan to check the selected scope and review existing rules to avoid duplicates.
                Briefly explain what you are configuring in the user's language. When there is real progress, report which monitors were reused, created, trialed, or are awaiting approval.
                Use only the hosts and endpoints selected by the user. For network monitoring, first check for suitable rules with findReusableOpsNetworkMonitors.
                Reuse a suitable rule with reuseOpsNetworkMonitor; otherwise use createOpsNetworkMonitor and copy the endpoint exactly from networkTargets.
                Use HTTP or BANDWIDTH for an HTTP URL, TCP for host:port, and PING for a host.
                Create new rules disabled, then enable them only after a trial produces a valid reading. For network rules, use tryOpsNetworkMonitor, inspectOpsNetworkMonitor, and setOpsNetworkMonitorEnabled.
                If the built-in host metrics are insufficient, use CUSTOM_SHELL with a read-only script that outputs a single number. The server assesses risk and requests built-in approval when necessary.
                Wait for the user's decision instead of submitting a separate execution request. COLLECTOR_APPROVED means the server will run a trial and enable the rule only after a valid reading.
                Use relatedRuleId only when rules clearly observe the same fault. Custom readings can trigger an investigation, but cannot serve as remediation or verification evidence and must not be used to group faults with other rules.
                If ambiguity affects the configuration, use the existing question tool to ask the user. Do not describe rules awaiting approval, being trialed, or still disabled as active.
                End this round with a concise overview of what is monitored, metrics and thresholds, sampling frequency, when an investigation starts, and what still needs attention.
                """;
    }

    @Override
    public ToolCallback[] operationsCallbacks(AiToolContext context) {
        return callbacks(context).orElseGet(() -> new ToolCallback[0]);
    }

    public Optional<ToolCallback[]> callbacks(AiToolContext context) {
        if (!isOpsSessionId(context.sessionId())) return Optional.empty();
        AiOpsSessionAccess.Scope scope;
        try {
            scope = sessions.check(context, false);
        } catch (BusinessException revoked) {
            return Optional.of(new ToolCallback[0]);
        }
        if (scope == null) return Optional.of(new ToolCallback[0]);
        var callbacks = new ArrayList<ToolCallback>();
        if (scope.configuration()) {
            add(callbacks, new ConfigRead(context), CONFIG_READ);
        } else {
            add(callbacks, new IncidentRead(context), INCIDENT_READ);
        }
        if (!scope.hosts().isEmpty()) add(callbacks, new RuleRead(context), RULE_READ);
        if (scope.mayWrite()) add(callbacks, new RuleWrite(context), RULE_WRITE);
        if (!scope.networkTargets().isEmpty()) add(callbacks, new NativeRead(context), NATIVE_READ);
        if (scope.configuration() && !scope.networkTargets().isEmpty()) {
            add(callbacks, new ReuseRead(context), REUSE_READ);
            if (scope.mayWriteNetwork()) add(callbacks, new ReuseWrite(context), REUSE_WRITE);
        }
        if (scope.mayWriteNetwork()) {
            add(callbacks, new NativeWrite(context), NATIVE_WRITE);
            if (scope.draftProbeId() == null) add(callbacks, new NativeManage(context), NATIVE_MANAGE);
        }
        return Optional.of(callbacks.toArray(ToolCallback[]::new));
    }

    public static boolean isOpsSessionId(String sessionId) {
        return sessionId != null && (sessionId.startsWith("ops_incident_") || sessionId.startsWith("ops_config_"));
    }

    private static void add(List<ToolCallback> output, Object bound, Set<String> approved) {
        ToolCallback[] callbacks = ToolCallbacks.from(bound);
        var actual = Arrays.stream(callbacks).map(c -> c.getToolDefinition().name()).collect(Collectors.toSet());
        if (callbacks.length != approved.size() || !actual.equals(approved)) {
            throw new IllegalStateException("Unreviewed AI ops callback registration");
        }
        output.addAll(Arrays.asList(callbacks));
    }

    public record PlanScope(long planId, String objective, Map<String, Long> hosts, List<Long> linkedProbeIds,
                            List<String> networkTargets, Map<String, Map<String, String>> networkMetrics,
                            List<String> collectors, Map<String, String> collectorUnits) {}
    public record IncidentReadout(Incident incident, Evidence latestValid, List<Long> linkedProbeIds) {}

    @RequiredArgsConstructor
    public class ConfigRead {
        private final AiToolContext context;

        @Tool(description = "Read the objective, current hosts, exact authorized networkTargets, network metrics with units, linked legacy probe IDs and available host collectors.")
        public PlanScope describeOpsPlan() {
            var scope = sessions.require(context, false);
            if (!scope.configuration()) throw outside();
            var collectors = AiOpsCollectors.available();
            return new PlanScope(scope.plan().id(), scope.plan().definition().objective(), scope.hosts(),
                    visibleNetworkProbes(scope), scope.networkTargets(), AiOpsNativeMonitors.METRICS,
                    collectors.stream().map(MonitorReadOnlyProbeScripts.Definition::id).toList(),
                    collectors.stream().collect(Collectors.toUnmodifiableMap(
                            MonitorReadOnlyProbeScripts.Definition::id, MonitorReadOnlyProbeScripts.Definition::unit)));
        }

        @Tool(description = "Read the latest recorded result of a network probe already linked to this plan. This does not send traffic.")
        public AiOpsRules.Sample readOpsNetworkProbe(@ToolParam(description = "Existing linked probe ID") long probeId) {
            return networkSample(context, probeId);
        }
    }

    private boolean networkVisible(AiOpsSessionAccess.Scope scope, long probeId) {
        var incident = scope.incident();
        if (incident != null && incident.agentId() == null) {
            return !scope.bounded() && incident.probeId() == probeId && contexts.current(scope.plan(), incident, false);
        }
        if (!scope.plan().definition().probeIds().contains(probeId)) return false;
        return store.network(scope.plan().id(), probeId).filter(AiOpsStore.NetworkRow::linked).filter(link -> {
            if (scope.configuration() && !scope.bounded()) return true;
            return link.agentId() != null && link.generation() != null
                    && Objects.equals(scope.hosts().get(link.agentId()), link.generation());
        }).isPresent();
    }

    private List<Long> visibleNetworkProbes(AiOpsSessionAccess.Scope scope) {
        return scope.plan().definition().probeIds().stream().filter(id -> networkVisible(scope, id)).toList();
    }

    private AiOpsRules.Sample networkSample(AiToolContext context, long probeId) {
        var scope = sessions.require(context, false);
        if (!networkVisible(scope, probeId)) throw outside();
        return rules.sample(probeId);
    }

    @RequiredArgsConstructor
    public class IncidentRead {
        private final AiToolContext context;

        @Tool(description = "Read this incident's trigger, latest valid observation, related rule evidence, recovery evidence, trend and IDs of linked network probes you can inspect. Use during investigation or an approval wait.")
        public IncidentReadout readOpsIncident() {
            var scope = sessions.require(context, false);
            if (scope.incident() == null) throw outside();
            return new IncidentReadout(incidents.detail(scope.incident().id()),
                    contexts.findBySession(context.sessionId()).orElseThrow(AiOpsSessionTools::outside).latest(),
                    visibleNetworkProbes(scope));
        }

        @Tool(description = "Read the latest recorded result of a network probe explicitly mapped to this incident's current host. If the incident has no execution host, only its triggering probe can be read. This does not send traffic.")
        public AiOpsRules.Sample readOpsNetworkProbe(@ToolParam(description = "Existing linked probe ID") long probeId) {
            return networkSample(context, probeId);
        }
    }

    @RequiredArgsConstructor
    public class RuleRead {
        private final AiToolContext context;

        @Tool(description = "List this session's monitored rules, applicable instances, and recent version changes.")
        public List<Rule> listOpsRules() {
            return rules.list(0, context);
        }

        @Tool(description = "Read an in-scope monitoring rule, bound instances, lock state, and recent change history.")
        public Rule inspectOpsRule(long ruleId) {
            return rules.detail(0, ruleId, context);
        }

        @Tool(description = "Read the latest sample or trial failure for the current version of an in-scope rule and host. Does not run a command.")
        public AiOpsRules.Sample readOpsRuleSample(long ruleId, @ToolParam(required = false) String agentId) {
            return rules.sample(0, ruleId, agentId, context);
        }
    }

    @RequiredArgsConstructor
    public class RuleWrite {
        private final AiToolContext context;

        @Tool(description = "Create a disabled host monitor. Use CUSTOM_SHELL when a built-in does not measure the requested signal. Set scriptContent to a read-only Linux Shell script that prints one finite number and metricUnit to its unit. "
                + "The server checks Shell risk at creation and, if required, sends a personal approval for recurring collection. For approved collectors the server queues a trial and enables the rule only after a valid result. For an automatically admitted collector, trial it before enabling. The following syntax can be proven read-only without asking for approval: "
                + MonitorCustomReadOnlyScript.SYNTAX)
        public Rule createOpsRule(@ToolParam(description = "name, collector, comparator (GT/GTE/LT/LTE/EQ), threshold, intervalSeconds, timeoutSeconds, enabled=false, reason; optional agentId. For CUSTOM_SHELL use scriptContent and metricUnit, and omit relatedRuleId.") RuleInput rule) {
            return rules.create(0, context.userId(), rule, context);
        }

        @Tool(description = "Change an AI-manageable rule's full definition. A user lock blocks changes; incident sessions may change only rules pinned to their host.")
        public Rule updateOpsRule(long ruleId,
                                  @ToolParam(description = "name, collector, comparator, threshold, intervalSeconds, timeoutSeconds, enabled, reason. A custom script or unit change must be saved disabled, sampled again, and then enabled. For other collectors, relatedRuleId links only a rule for the same fault (omit to preserve, 0 clears).") RuleInput rule) {
            return rules.update(0, ruleId, context.userId(), rule, context);
        }

        @Tool(description = "Retire an AI-manageable rule and its instances without removing historical evidence.")
        public String deleteOpsRule(long ruleId, String reason) {
            rules.delete(0, ruleId, context.userId(), reason, context);
            return "RETIRED";
        }

        @Tool(description = "Enable or pause an AI-manageable rule. User-locked rules are not changed.")
        public Rule setOpsRuleEnabled(long ruleId, boolean enabled, String reason) {
            return rules.enabled(0, ruleId, context.userId(), new EnableRule(enabled, reason), context);
        }

        @Tool(description = "Queue one trial of a rule's collector on a bound host. Read the result separately. A custom collector needs a successful trial on every current host covered by the rule.")
        public Trial tryOpsRule(long ruleId, @ToolParam(required = false) String agentId) {
            return rules.run(0, ruleId, new RunRule(agentId), context);
        }
    }

    @RequiredArgsConstructor
    public class NativeRead {
        private final AiToolContext context;

        @Tool(description = "List the plan-owned native monitors for the current session's exact authorized endpoints. Does not send traffic.")
        public List<PlanMonitor> listOpsNetworkMonitors() {
            return nativeMonitors.list(0, context);
        }

        @Tool(description = "Inspect an owned monitor's condition, declared metric, current-revision sample or trial failure, lock state and recent changes. A queued trial is not a result; check trialPassed before enabling.")
        public NativeMonitor inspectOpsNetworkMonitor(long probeId) {
            return nativeMonitors.detail(0, probeId, context);
        }
    }

    @RequiredArgsConstructor
    public class ReuseRead {
        private final AiToolContext context;

        @Tool(description = "Find existing enabled Monitor rules that already check an exact endpoint selected for this plan. Read their metric and wake-up condition without sending traffic.")
        public List<AiOpsNativeMonitors.ReusableMonitor> findReusableOpsNetworkMonitors() {
            return nativeMonitors.reusable(context);
        }
    }

    @RequiredArgsConstructor
    public class ReuseWrite {
        private final AiToolContext context;

        @Tool(description = "Reuse an existing Monitor from findReusableOpsNetworkMonitors if its condition already meets the goal. Copy probeId and probeVersion. This adds an investigation trigger without modifying or running the original monitor or granting host execution access.")
        public AiOpsNativeMonitors.ReusableMonitor reuseOpsNetworkMonitor(long probeId, long probeVersion) {
            return nativeMonitors.reuse(context, probeId, probeVersion);
        }
    }

    @RequiredArgsConstructor
    public class NativeWrite {
        private final AiToolContext context;

        @Tool(description = "Replace an owned and unlocked monitor's full definition. This pauses it and requires a new trial, read and enable. The existing and proposed endpoints must both be in scope.")
        public NativeMonitor updateOpsNetworkMonitor(long probeId, NativeMonitorInput monitor) {
            return nativeMonitors.update(0, probeId, context.userId(), monitor, context);
        }

        @Tool(description = "Queue a trial of the current disabled revision through the normal Monitor service. Read its result with inspectOpsNetworkMonitor before enabling.")
        public NativeTrial tryOpsNetworkMonitor(long probeId) {
            return nativeMonitors.run(0, probeId, context);
        }

        @Tool(description = "Enable an owned monitor only after its current disabled revision has a finite trial value for the declared metric, or pause it.")
        public NativeMonitor setOpsNetworkMonitorEnabled(long probeId, boolean enabled, String reason) {
            return nativeMonitors.enabled(0, probeId, context.userId(), new EnableRule(enabled, reason), context);
        }
    }

    @RequiredArgsConstructor
    public class NativeManage {
        private final AiToolContext context;

        @Tool(description = "Create a disabled native monitor. Copy target exactly from the plan's authorized networkTargets or the current network incident. HTTP and BANDWIDTH use a URL; TCP uses host:port; PING uses a host. Set one numeric condition and a reason. No raw config, script, or separate port.")
        public NativeMonitor createOpsNetworkMonitor(@ToolParam(description = "name, kind, exact target, metric, comparator (GT/GTE/LT/LTE/EQ), threshold, intervalSeconds (5–86400), timeoutSeconds (1–120), reason") NativeMonitorInput monitor) {
            return nativeMonitors.create(0, context.userId(), monitor, context);
        }

        @Tool(description = "Retire an owned and unlocked monitor from sampling and wakeup without deleting its existing evidence.")
        public String deleteOpsNetworkMonitor(long probeId, String reason) {
            nativeMonitors.delete(0, probeId, context.userId(), reason, context);
            return "RETIRED";
        }
    }

    private static BusinessException outside() {
        return new BusinessException(403, "AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }
}
