package com.easyshell.server.ai.context;

import org.springframework.ai.tool.ToolCallback;

import java.util.Arrays;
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
        SCHEDULES("listScheduledTasks", "getInspectReports"),
        SCOPED_READ("listHosts", "listHostsByStatus", "getHostTags", "getDashboardStats", "listClusters", "getClusterDetail"),
        SCOPED_OPERATIONS("getTaskStatus", "getTaskOutput"),
        // This origin must only wrap DelegateTaskTool.forContext: children inherit the ceiling.
        TRUSTED_DELEGATION("delegateTask"),
        DELEGATED_RESULT("getTaskResult"),
        TIME("getCurrentTime", "parseTime", "timeDiff"),
        CALCULATOR("calculate", "convertStorageUnit"),
        TEXT("extractByRegex", "diffText", "textStats"),
        DATA("convertFormat", "prettyPrintJson", "extractJsonPath"),
        ENCODING("base64", "urlEncode", "hash"),
        WEB_FETCH("fetchUrl"), WEB_SEARCH("webSearch"), KNOWLEDGE("searchKnowledge");

        private final Set<String> allowed;
        Origin(String... allowed) { this.allowed = Set.of(allowed); }
    }

    public static ToolCallback[] register(ChatExecutionMode mode, Origin origin, ToolCallback[] callbacks) {
        java.util.Objects.requireNonNull(mode, "Explicit execution mode required");
        java.util.Objects.requireNonNull(origin, "Explicit callback origin required");
        if (mode == ChatExecutionMode.BUILD) return callbacks;
        return Arrays.stream(callbacks)
                .filter(callback -> origin.allowed.contains(callback.getToolDefinition().name()))
                .toArray(ToolCallback[]::new);
    }
}
