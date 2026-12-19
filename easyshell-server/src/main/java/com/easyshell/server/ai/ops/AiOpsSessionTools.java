package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.tool.Jackson2ToolResultConverter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.OpsSessionToolProvider;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorCustomReadOnlyScript;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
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
    private static final Set<String> SOURCE_READ = Set.of("findOpsMonitorSources");
    private static final Set<String> SOURCE_WRITE = Set.of("subscribeOpsMonitorSource");
    private static final Set<String> NATIVE_WRITE = Set.of("updateOpsNetworkMonitor", "setOpsNetworkMonitorEnabled",
            "tryOpsNetworkMonitor");
    private static final Set<String> NATIVE_MANAGE = Set.of("createOpsNetworkMonitor", "deleteOpsNetworkMonitor");
    private final AiOpsSessionAccess sessions;
    private final AiOpsStore store;
    private final AiOpsRules rules;
    private final AiOpsIncidents incidents;
    private final AiOpsIncidentContext contexts;
    private final AiOpsNativeMonitors nativeMonitors;
    private final MonitorSourceDecisions sources;

    @Override
    public String operationsInstructions(AiToolContext context) {
        return context.links().configuration() && context.links().operations().actorId() == context.userId()
                ? BuiltinPrompt.CONFIGURATION.content() : "";
    }

    /** Rebuild a bounded reference from the current grant, never from suspended tool output. */
    String configurationResume(AiToolContext context) {
        var scope = sessions.require(context, false);
        if (!scope.configuration()) throw outside();
        var plan = scope.plan();
        return store.json(Map.of("planId", plan.id(), "planVersion", plan.version(),
                "hosts", scope.hosts(), "networkTargets", scope.networkTargets(),
                "hostWritesAllowed", scope.mayWrite(), "networkWritesAllowed", scope.mayWriteNetwork()));
    }

    @Override
    public ToolCallback[] operationsCallbacks(AiToolContext context) {
        return callbacks(context).orElseGet(() -> new ToolCallback[0]);
    }

    public Optional<ToolCallback[]> callbacks(AiToolContext context) {
        return callbacks(context, false);
    }

    /** Include reviewed write definitions for PLAN without handing out the underlying actions. */
    @Override
    public ToolCallback[] catalog(AiToolContext context) {
        return callbacks(context, true).orElseGet(() -> new ToolCallback[0]);
    }

    private Optional<ToolCallback[]> callbacks(AiToolContext context, boolean catalog) {
        AiOpsSessionAccess.Scope scope;
        try {
            scope = sessions.check(context, false);
        } catch (BusinessException revoked) {
            return Optional.of(new ToolCallback[0]);
        }
        if (scope == null) {
            if (context.links().operations() == null && store.start(context.sessionId()).isEmpty()
                    && store.jdbc.queryForList("SELECT id FROM ai_ops_incident WHERE session_id=?",
                            Long.class, context.sessionId()).isEmpty()) return Optional.empty();
            return Optional.of(new ToolCallback[0]);
        }
        var callbacks = new ArrayList<ToolCallback>();
        boolean describeWrites = catalog && context.executionMode() == com.easyshell.server.ai.context.ChatExecutionMode.PLAN;
        boolean hostWrite = describeWrites ? scope.hostWriteEligible() : scope.mayWrite();
        boolean networkWrite = describeWrites ? scope.networkWriteEligible() : scope.mayWriteNetwork();
        var writes = new ArrayList<ToolCallback>();
        if (scope.configuration()) {
            add(callbacks, new ConfigRead(context), CONFIG_READ);
            if (catalog && visibleNetworkProbes(scope).isEmpty()) {
                if (scope.hosts().isEmpty() && scope.networkTargets().isEmpty()) return Optional.of(new ToolCallback[0]);
                callbacks.removeIf(tool -> "readOpsNetworkProbe".equals(tool.getToolDefinition().name()));
            }
            if (!scope.hosts().isEmpty() || !scope.networkTargets().isEmpty()) {
                add(callbacks, new SourceRead(context), SOURCE_READ);
                if (hostWrite || networkWrite) add(writes, new SourceWrite(context), SOURCE_WRITE);
            }
        } else if (scope.incident().subscriptionId() != null) {
            return Optional.of(metricCallbacks(context, scope.incident().subscriptionId()));
        } else {
            add(callbacks, new IncidentRead(context), INCIDENT_READ);
        }
        if (!scope.hosts().isEmpty()) add(callbacks, new RuleRead(context), RULE_READ);
        if (hostWrite) add(writes, new RuleWrite(context), RULE_WRITE);
        if (!scope.networkTargets().isEmpty()) add(callbacks, new NativeRead(context), NATIVE_READ);
        if (scope.configuration() && !scope.networkTargets().isEmpty()) {
            add(callbacks, new ReuseRead(context), REUSE_READ);
            if (networkWrite) add(writes, new ReuseWrite(context), REUSE_WRITE);
        }
        if (networkWrite) {
            add(writes, new NativeWrite(context), NATIVE_WRITE);
            if (scope.draftProbeId() == null) add(writes, new NativeManage(context), NATIVE_MANAGE);
        }
        for (var write : writes) callbacks.add(describeWrites
                ? new com.easyshell.server.ai.capability.CapabilityRegistry.RequiresBuild(write.getToolDefinition()) : write);
        return Optional.of(callbacks.toArray(ToolCallback[]::new));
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
                            List<String> collectors, Map<String, String> collectorUnits, List<String> clusterIds) {}
    public record IncidentReadout(Incident incident, Evidence latestValid, List<Long> linkedProbeIds) {}

    public ToolCallback[] metricCallbacks(AiToolContext context, long subscriptionId) {
        return ToolCallbacks.from(new MetricRead(context, subscriptionId));
    }

    public record Measurement(String metric, double value, String unit, java.time.LocalDateTime observedAt) {
        static Measurement from(Evidence sample) {
            return new Measurement(sample.metric(), sample.value(), sample.unit(), sample.observedAt());
        }
    }

    @RequiredArgsConstructor
    public class MetricRead {
        private final AiToolContext context;
        private final long subscriptionId;

        @Tool(description = "Read only the subscribed numeric measurement at trigger time and the latest valid point.")
        public Map<String, Measurement> readOpsIncident() {
            var incident = sessions.requireMetric(context, subscriptionId);
            var latest = store.latest(incident).orElse(incident.latest());
            var trigger = incident.trigger();
            if (!Objects.equals(trigger.metric(), latest.metric()) || !Objects.equals(trigger.unit(), latest.unit())) throw outside();
            return Map.of("trigger", Measurement.from(trigger), "latestValid", Measurement.from(latest));
        }
    }

    @RequiredArgsConstructor
    public class ConfigRead {
        private final AiToolContext context;

        @Tool(description = "Read the objective, current hosts, exact authorized networkTargets, network metrics with units, linked legacy probe IDs and available host collectors.")
        public PlanScope describeOpsPlan() {
            var scope = sessions.require(context, false);
            if (!scope.configuration()) throw outside();
            List<MonitorReadOnlyProbeScripts.Definition> collectors = scope.hosts().isEmpty() ? List.of() : AiOpsCollectors.available();
            var networkMetrics = scope.networkTargets().isEmpty() && scope.plan().definition().probeIds().isEmpty()
                    ? Map.<String, Map<String, String>>of() : AiOpsNativeMonitors.METRICS;
            return new PlanScope(scope.plan().id(), scope.plan().definition().objective(), scope.hosts(),
                    visibleNetworkProbes(scope), scope.networkTargets(), networkMetrics,
                    collectors.stream().map(MonitorReadOnlyProbeScripts.Definition::id).toList(),
                    collectors.stream().collect(Collectors.toUnmodifiableMap(
                            MonitorReadOnlyProbeScripts.Definition::id, MonitorReadOnlyProbeScripts.Definition::unit)),
                    !scope.bounded() && "cluster".equals(scope.plan().definition().targetType())
                            ? scope.plan().definition().targetIds() : List.of());
        }

        @Tool(resultConverter = Jackson2ToolResultConverter.class,
                description = "Read the latest trigger metric of a network probe explicitly linked to this plan. This does not send traffic.")
        public AiOpsRules.Sample readOpsNetworkProbe(@ToolParam(description = "Existing linked probe ID") long probeId) {
            return networkSample(context, probeId);
        }
    }

    private static final String SOURCE_FIELDS = """
            requestKey (stable per intent), targetType (agent, cluster or network), targetId (one authorized ID,
            '*' for all plan hosts with targetType agent, or exact networkTargets entry), kind (HEARTBEAT, CLUSTER,
            SHELL, HTTP, TCP, PING or BANDWIDTH), intervalSeconds (exact, 10–86400 for passive, otherwise 5–86400),
            name, metric, comparator (GT/GTE/LT/LTE/EQ/NE), threshold, consecutive, recoveryConsecutive, enabled.
            Passive: only cpu_percent or memory_percent, unit %, aggregation HOST for HEARTBEAT or ANY/AVERAGE for CLUSTER.
            Optional unit, timeoutSeconds, recoveryThreshold. Built-in collectors always use kind SHELL, metric value,
            exact collector ID and collectorUnits from describeOpsPlan, no scriptContent. For network use networkMetrics.
            For other SHELL sources use a declared field. Only send scriptContent to match a specific requested script.
            To select one existing source supply both probeId and probeVersion. No plan, consent or execution fields.
            """;

    @RequiredArgsConstructor
    public class SourceRead {
        private final AiToolContext context;

        @Tool(description = "Preview compatible metric sources for this configuration session, per target, with expected additional tasks/day. Does not create, execute or reveal script or sample contents.")
        public MonitorSourceDecisions.Result findOpsMonitorSources(
                @ToolParam(description = SOURCE_FIELDS) MonitorSourceDecisions.Input source) {
            try {
                return sources.search(context, source);
            } catch (BusinessException invalid) {
                if (invalid.getCode() == 400 && invalid.getErrorCode() != null) {
                    ServerToolInvocation.report(ToolOutcome.Status.REJECTED, invalid.getErrorCode());
                }
                throw invalid;
            }
        }
    }

    @RequiredArgsConstructor
    public class SourceWrite {
        private final AiToolContext context;

        @Tool(description = "Apply the preview to this plan only, rechecking all grants. Subscribe only to eligible fields and create missing passive sources. TRIAL_REQUIRED needs a separate private draft only for those targets.")
        public MonitorSourceDecisions.Result subscribeOpsMonitorSource(
                @ToolParam(description = SOURCE_FIELDS) MonitorSourceDecisions.Input source) {
            return sources.subscribe(context, source);
        }
    }

    private List<Long> visibleNetworkProbes(AiOpsSessionAccess.Scope scope) {
        return visibleNetworkProbes(scope, scope.plan().definition().probeIds());
    }

    private List<Long> visibleNetworkProbes(AiOpsSessionAccess.Scope scope, List<Long> requested) {
        var incident = scope.incident();
        if (incident != null && incident.subscriptionId() != null) return List.of();
        if (incident != null && incident.agentId() == null) {
            return !scope.bounded() && requested.contains(incident.probeId()) && contexts.current(scope.plan(), incident, true)
                    ? List.of(incident.probeId()) : List.of();
        }
        var selected = Set.copyOf(scope.plan().definition().probeIds());
        var ids = requested.stream().filter(selected::contains).toList();
        var visible = store.linkedNetwork(scope.plan(), ids).stream().filter(link -> {
            if (scope.configuration() && !scope.bounded()) return true;
            return link.agentId() != null && link.generation() != null
                    && Objects.equals(scope.hosts().get(link.agentId()), link.generation());
        }).map(AiOpsStore.NetworkRow::probeId).collect(Collectors.toSet());
        return ids.stream().filter(visible::contains).toList();
    }

    private AiOpsRules.Sample networkSample(AiToolContext context, long probeId) {
        var scope = sessions.require(context, false);
        if (visibleNetworkProbes(scope, List.of(probeId)).isEmpty()) throw outside();
        record Reading(long version, String metric, String unit) {}
        var reading = store.optional("""
                SELECT version,kind,alert_json,config_json FROM monitor_probe
                WHERE id=? AND created_by=? AND retired_at IS NULL
                """, (rs, n) -> {
            String kind = rs.getString("kind");
            String config = rs.getString("config_json");
            var metrics = AiOpsNativeMonitors.METRICS.get(kind);
            var condition = contexts.triggerCondition(kind, rs.getString("alert_json"),
                    () -> contexts.expectedHttpStatus(config));
            if (condition == null || metrics == null || !metrics.containsKey(condition.metric())) throw outside();
            return new Reading(rs.getLong("version"), condition.metric(), metrics.get(condition.metric()));
        }, probeId, context.userId()).orElseThrow(AiOpsSessionTools::outside);
        var sample = rules.sample(probeId);
        if (sample == null) return null;
        if (sample.probeVersion() != reading.version()) throw outside();
        var metrics = JsonNodeFactory.instance.objectNode();
        if (sample.metrics() != null) {
            var metric = sample.metrics().path(reading.metric());
            var value = metric.path("value");
            if (value.isNumber() && Double.isFinite(value.doubleValue())
                    && reading.unit().equals(metric.path("unit").textValue())) {
                metrics.putObject(reading.metric()).put("key", reading.metric())
                        .put("unit", reading.unit()).put("value", value.doubleValue());
            }
        }
        return new AiOpsRules.Sample(probeId, reading.version(), sample.runId(), sample.status(), sample.trusted(),
                sample.observedAt(), sample.errorCode(), metrics);
    }

    @RequiredArgsConstructor
    public class IncidentRead {
        private final AiToolContext context;

        @Tool(description = "Read this incident's trigger, latest valid observation, related rule evidence, recovery evidence, trend and IDs of linked network probes you can inspect. Use during investigation or an approval wait.")
        public IncidentReadout readOpsIncident() {
            var scope = sessions.require(context, false);
            if (scope.incident() == null || scope.incident().subscriptionId() != null) throw outside();
            var incident = scope.incident();
            var latest = contexts.current(scope.plan(), incident, true)
                    ? store.latest(incident).orElse(incident.latest()) : incident.latest();
            return new IncidentReadout(incidents.detail(incident.id()), latest, visibleNetworkProbes(scope));
        }

        @Tool(resultConverter = Jackson2ToolResultConverter.class,
                description = "Read only network probes from readOpsIncident.linkedProbeIds. Use readOpsRuleSample for host rules. This does not send traffic.")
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

        @Tool(resultConverter = Jackson2ToolResultConverter.class,
                description = "Read the latest sample or trial failure for the current version of an in-scope rule and host. Does not run a command.")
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

        @Tool(resultConverter = Jackson2ToolResultConverter.class,
                description = "Inspect an owned monitor's condition, declared metric, current-revision sample or trial failure, lock state and recent changes. A queued trial is not a result; check trialPassed before enabling.")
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

        @Tool(resultConverter = Jackson2ToolResultConverter.class,
                description = "Replace an owned and unlocked monitor's full definition. This pauses it and requires a new trial, read and enable. The existing and proposed endpoints must both be in scope.")
        public NativeMonitor updateOpsNetworkMonitor(long probeId, NativeMonitorInput monitor) {
            return nativeMonitors.update(0, probeId, context.userId(), monitor, context);
        }

        @Tool(description = "Queue a trial of the current disabled revision through the normal Monitor service. Read its result with inspectOpsNetworkMonitor before enabling.")
        public NativeTrial tryOpsNetworkMonitor(long probeId) {
            return nativeMonitors.run(0, probeId, context);
        }

        @Tool(resultConverter = Jackson2ToolResultConverter.class,
                description = "Enable an owned monitor only after its current disabled revision has a finite trial value for the declared metric, or pause it.")
        public NativeMonitor setOpsNetworkMonitorEnabled(long probeId, boolean enabled, String reason) {
            return nativeMonitors.enabled(0, probeId, context.userId(), new EnableRule(enabled, reason), context);
        }
    }

    @RequiredArgsConstructor
    public class NativeManage {
        private final AiToolContext context;

        @Tool(resultConverter = Jackson2ToolResultConverter.class,
                description = "Create a disabled native monitor. Copy target exactly from the plan's authorized networkTargets or the current network incident. HTTP and BANDWIDTH use a URL; TCP uses host:port; PING uses a host. Set one numeric condition and a reason. No raw config, script, or separate port.")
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
