package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import com.easyshell.server.ai.ops.AiOpsStore.StartRow;

import java.util.List;
import java.util.Map;

/** Immutable facts about a worker launch. They never grant permission to execute a tool. */
record ConfigurationTask(Start start, Scope scope, Input input) {
    record Start(String action, OpsStartOrigin.Kind trigger, String requestedBy, String actingAs,
                 String runner, long planId, long planVersion, Long wakeVersion) {}
    record Host(String id, long generation) {}
    record Scope(List<Host> hosts, List<String> networkTargets, String mode, boolean generalShell) {}
    record Input(String kind, String objective) {}

    static ConfigurationTask capture(StartRow launch, PlanRow plan, Map<String, Long> allowed) {
        if (!plan.enabled() || !launch.configurationAllowed(plan)) {
            throw new IllegalStateException("Invalid configuration task");
        }
        var origin = launch.origin();
        var start = new Start("CONFIGURE_EXISTING_PLAN", origin.kind(), "PLAN_OWNER", "PLAN_OWNER",
                "OPS_WORKER", plan.id(), plan.version(), origin.wakeVersion());
        var hosts = allowed.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> new Host(entry.getKey(), entry.getValue())).toList();
        return new ConfigurationTask(start, new Scope(hosts, List.copyOf(plan.networkTargets()), "BUILD", false),
                new Input("TASK_START", plan.definition().objective()));
    }
}
