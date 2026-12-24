package com.easyshell.server.ai.context;

import com.easyshell.server.ai.action.BusinessFormTools;
import org.springframework.ai.tool.ToolCallback;

import java.util.Arrays;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Server-owned registration review. Each origin is registered separately by trusted code;
 * a model-supplied tool name can never select an origin or grant an effect.
 * New/unreviewed methods from even a reviewed origin are absent in PLAN.
 */
public final class PlanToolPolicy {
    private PlanToolPolicy() { }

    public static boolean retired(String name) {
        return "startSecurityInvestigation".equals(name) || "createOpsPlan".equals(name);
    }

    public enum Origin {
        HOSTS("listHosts", "listHostsByStatus"),
        HOST_TAGS("getHostTags"),
        MONITORING("getDashboardStats", "getHostMetrics"),
        AUDIT("queryAuditLogs"),
        TASKS("listRecentTasks", "getTaskDetail"),
        SCRIPTS("listScripts", "getScriptDetail"),
        CLUSTERS("listClusters", "getClusterDetail"),
        RULE_CLUSTERS("listRuleClusters", "getRuleCluster"),
        /** Mutating cluster tools are BUILD-only. */
        CLUSTER_MUTATIONS("requestAddClusterMembers", "requestRemoveClusterMember",
                "requestCreateCluster", "requestUpdateCluster", "requestDeleteCluster"),
        SCHEDULES("listScheduledTasks", "getInspectReports"),
        SCOPED_READ("listHosts", "listHostsByStatus", "getHostTags", "getDashboardStats", "listClusters", "getClusterDetail"),
        SCOPED_OPERATIONS("getTaskStatus", "getTaskOutput", "getTaskDetail"),
        SCOPED_INVENTORY("listSoftwareInventory"),
        SECURITY_READ("listSecurityFindings", "getSecurityFinding", "getInvestigationSummary"),
        // Only registered by the owner-bound scheduled PLAN summary callback factory.
        SECURITY_PLAN_SUMMARY("getInvestigationSummary", "summarizeSecurityInvestigation"),
        /** Writes are BUILD-only and registered only for a session with an active scan. */
        SECURITY_WRITE("createOrUpdateSecurityFinding"),
        BUSINESS_FORM(),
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
        HOST_MANAGEMENT(), SHELL(), SOFTWARE(), NOTIFICATION(), WORKFLOW(),
        OPERATIONS("describeOpsPlan", "readOpsNetworkProbe", "readOpsIncident", "listOpsRules",
                "inspectOpsRule", "readOpsRuleSample", "listOpsNetworkMonitors", "inspectOpsNetworkMonitor",
                "findReusableOpsNetworkMonitors", "findOpsMonitorSources",
                "listHosts", "listHostsByStatus", "getHostTags", "getDashboardStats", "getTaskStatus", "getTaskOutput"),
        SITE("searchSiteRecords", "readSiteRecord"),
        LOCAL_KNOWLEDGE("searchKnowledge", "readKnowledgeBlock"),
        EXTERNAL_KNOWLEDGE(), MCP(), DOCUMENT_SKILL(), SKILL_SCRIPT(), DISCOVERY("toolCatalog", "manageTools"),
        FILES("findFiles", "readFile"), UTILITIES("utilities"),
        NOTEBOOK("notebook"), TODOS("sessionTodos"),
        PROJECT_KNOWLEDGE("listProjectKnowledge", "saveProjectNote", "saveProjectPlan", "saveProjectTodo", "updateProjectTodo"),
        SESSION_TODO("readSessionTodos", "writeSessionTodos");

        private final Set<String> allowed;
        Origin(String... allowed) { this.allowed = Set.of(allowed); }
    }

    // Read effects are narrower than PLAN permissions, which also include notes and delegation.
    private static final Set<Origin> READ_ORIGINS = Set.of(
            Origin.HOSTS, Origin.HOST_TAGS, Origin.MONITORING, Origin.AUDIT,
            Origin.TASKS, Origin.SCRIPTS, Origin.CLUSTERS, Origin.RULE_CLUSTERS, Origin.SCHEDULES,
            Origin.SCOPED_READ, Origin.SCOPED_OPERATIONS, Origin.SCOPED_INVENTORY, Origin.SECURITY_READ,
            Origin.TIME, Origin.CALCULATOR, Origin.TEXT, Origin.DATA, Origin.ENCODING, Origin.KNOWLEDGE,
            Origin.DELEGATED_RESULT, Origin.OPERATIONS, Origin.FILES, Origin.UTILITIES);

    /** Origins whose effects must never be reachable from PLAN, even when explicitly registered. */
    private static final Set<Origin> BUILD_ONLY_ORIGINS = Set.of(
            Origin.CLUSTER_MUTATIONS, Origin.SECURITY_WRITE, Origin.BUSINESS_FORM, Origin.SKILL_SCRIPT);

    public static boolean isRead(Origin origin, String name) {
        return origin != null && origin.allowed.contains(name) && (READ_ORIGINS.contains(origin)
                || origin == Origin.PROJECT_KNOWLEDGE && "listProjectKnowledge".equals(name)
                || origin == Origin.SESSION_TODO && "readSessionTodos".equals(name));
    }

    public static ChatExecutionMode minimumMode(Origin origin, String name) {
        return !BUILD_ONLY_ORIGINS.contains(origin) && origin.allowed.contains(name)
                ? ChatExecutionMode.PLAN : ChatExecutionMode.BUILD;
    }

    public static ToolCallback[] register(ChatExecutionMode mode, Origin origin, ToolCallback[] callbacks) {
        java.util.Objects.requireNonNull(mode, "Explicit execution mode required");
        java.util.Objects.requireNonNull(origin, "Explicit callback origin required");
        if (mode == ChatExecutionMode.BUILD) {
            Predicate<ToolCallback> permitted = callback -> {
                String name = callback.getToolDefinition().name();
                if (origin == Origin.BUSINESS_FORM) {
                    return callback instanceof BusinessFormTools.Preparation form && form.step().toolName.equals(name);
                }
                // A legacy array cannot restore the retired direct action or substitute a namesake.
                return !BusinessFormTools.isForm(name) && !retired(name);
            };
            return Arrays.stream(callbacks).allMatch(permitted) ? callbacks
                    : Arrays.stream(callbacks).filter(permitted).toArray(ToolCallback[]::new);
        }
        return Arrays.stream(callbacks)
                .filter(callback -> minimumMode(origin, callback.getToolDefinition().name()) == ChatExecutionMode.PLAN)
                .toArray(ToolCallback[]::new);
    }
}
