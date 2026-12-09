package com.easyshell.server.ai.context;

import org.springframework.ai.tool.ToolCallback;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Server-owned registration review. Each origin is registered separately by trusted code;
 * a model-supplied tool name can never select an origin or grant an effect.
 * New/unreviewed methods from even a reviewed origin are absent in PLAN.
 */
public final class PlanToolPolicy {
    private PlanToolPolicy() { }

    public enum Origin {
        HOSTS("listHosts", "listHostsByStatus"),
        HOST_TAGS("getHostTags"),
        MONITORING("getDashboardStats", "getHostMetrics"),
        AUDIT("queryAuditLogs"),
        TASKS("listRecentTasks", "getTaskDetail"),
        SCRIPTS("listScripts", "getScriptDetail"),
        CLUSTERS("listClusters", "getClusterDetail"),
        RULE_CLUSTERS("listRuleClusters", "getRuleCluster"),
        /** Mutating cluster tools are BUILD-only; never listed in the planning allowlist. */
        CLUSTER_MUTATIONS("requestAddClusterMembers", "requestRemoveClusterMember",
                "requestCreateCluster", "requestUpdateCluster", "requestDeleteCluster"),
        SCHEDULES("listScheduledTasks", "getInspectReports"),
        SCOPED_READ("listHosts", "listHostsByStatus", "getHostTags", "getDashboardStats", "listClusters", "getClusterDetail"),
        SCOPED_OPERATIONS("getTaskStatus", "getTaskOutput"),
        SCOPED_INVENTORY("listSoftwareInventory"),
        SECURITY_READ("listSecurityFindings", "getSecurityFinding"),
        // Only registered by the owner-bound scheduled PLAN summary callback factory.
        SECURITY_PLAN_SUMMARY("getInvestigationSummary", "summarizeSecurityInvestigation"),
        /** Writes are BUILD-only and registered only for a session with an active scan. */
        SECURITY_WRITE("createOrUpdateSecurityFinding"),
        // This origin must only wrap DelegateTaskTool.forContext: children inherit the ceiling.
        TRUSTED_DELEGATION("delegateTask"),
        USER_QUESTION("askUser"),
        DELEGATED_RESULT("getTaskResult"),
        TIME("getCurrentTime", "parseTime", "timeDiff"),
        CALCULATOR("calculate", "convertStorageUnit"),
        TEXT("extractByRegex", "diffText", "textStats"),
        DATA("convertFormat", "prettyPrintJson", "extractJsonPath"),
        ENCODING("base64", "urlEncode", "hash"),
        WEB_FETCH("fetchUrl"), WEB_SEARCH("webSearch"), KNOWLEDGE("searchKnowledge"),
        PRIVATE_EXPERIENCE("pinExperience"),
        PROJECT_KNOWLEDGE("listProjectKnowledge", "saveProjectNote", "saveProjectPlan", "saveProjectTodo", "updateProjectTodo"),
        SESSION_TODO("readSessionTodos", "writeSessionTodos");

        private final Set<String> allowed;
        Origin(String... allowed) { this.allowed = Set.of(allowed); }
    }

    /**
     * Planning is analysis, never execution: the planner may inspect facts but must not dispatch,
     * mutate, or spawn a child that could inherit BUILD. The allowlist is server-owned; a tool
     * added later stays unavailable until it is explicitly reviewed here.
     */
    private static final Set<String> PLANNING_ALLOWED = planningAllowlist();

    /** Origins whose effects must never be reachable from PLAN, even when explicitly registered. */
    private static final Set<Origin> BUILD_ONLY_ORIGINS = Set.of(
            Origin.CLUSTER_MUTATIONS, Origin.SECURITY_WRITE);

    private static Set<String> planningAllowlist() {
        Set<String> names = new LinkedHashSet<>();
        for (Origin origin : new Origin[] {
                Origin.HOSTS, Origin.HOST_TAGS, Origin.MONITORING, Origin.AUDIT,
                 Origin.TASKS, Origin.SCRIPTS, Origin.CLUSTERS, Origin.RULE_CLUSTERS, Origin.SCHEDULES,
                 Origin.SCOPED_READ, Origin.SCOPED_OPERATIONS, Origin.SCOPED_INVENTORY, Origin.SECURITY_READ,
                Origin.TIME, Origin.CALCULATOR, Origin.TEXT, Origin.DATA, Origin.ENCODING,
                Origin.WEB_FETCH, Origin.WEB_SEARCH, Origin.KNOWLEDGE, Origin.PROJECT_KNOWLEDGE, Origin.SESSION_TODO }) {
            names.addAll(origin.allowed);
        }
        return Set.copyOf(names);
    }

    public static ToolCallback[] planning(ToolCallback[] callbacks) {
        return Arrays.stream(callbacks)
                .filter(callback -> PLANNING_ALLOWED.contains(callback.getToolDefinition().name()))
                .toArray(ToolCallback[]::new);
    }

    public static ToolCallback[] register(ChatExecutionMode mode, Origin origin, ToolCallback[] callbacks) {
        java.util.Objects.requireNonNull(mode, "Explicit execution mode required");
        java.util.Objects.requireNonNull(origin, "Explicit callback origin required");
        if (mode == ChatExecutionMode.BUILD) return callbacks;
        if (BUILD_ONLY_ORIGINS.contains(origin)) return new ToolCallback[0];
        return Arrays.stream(callbacks)
                .filter(callback -> origin.allowed.contains(callback.getToolDefinition().name()))
                .toArray(ToolCallback[]::new);
    }
}
