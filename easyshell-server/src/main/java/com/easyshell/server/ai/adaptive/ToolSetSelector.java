package com.easyshell.server.ai.adaptive;

import com.easyshell.server.ai.config.AgenticConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

/**
 * Filters available tools by task type.
 * Reduces irrelevant tools to improve LLM decision accuracy and lower token consumption.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ToolSetSelector {

    private final AgenticConfigService configService;

    // Preserve these capabilities across classifications only when trusted wiring registered them.
    private static final Set<String> WORKFLOW_DRAFT_TOOLS = Set.of(
            "createWorkflowDraft", "readWorkflow", "validateWorkflowDefinition", "saveWorkflowDraft"
    );

    // Classification never grants capabilities: retain only server-registered coordination tools.
    private static final Set<String> COORDINATION_TOOLS = Set.of("delegateTask", "getTaskResult", "askUser");

    // The model's own project notebook. Classification never grants these; it only preserves
    // callbacks already registered by trusted server wiring.
    private static final Set<String> PROJECT_KNOWLEDGE_TOOLS = Set.of(
            "listProjectKnowledge", "saveProjectNote", "saveProjectPlan", "saveProjectTodo", "updateProjectTodo");
    private static final Set<String> SESSION_TODO_TOOLS = Set.of("readSessionTodos", "writeSessionTodos");
    private static final Set<String> INVESTIGATION_TOOLS = Set.of(
            "getInvestigationSummary", "summarizeSecurityInvestigation", "reviseInvestigationFinding");
    private static final Set<String> RULE_CLUSTER_TOOLS = Set.of(
            "listRuleClusters", "getRuleCluster",
            "requestCreateRuleCluster", "requestUpdateRuleCluster", "requestDeleteRuleCluster");
    private static final Set<String> INVENTORY_TOOLS = Set.of(
            "listSoftwareInventory", "saveSoftwareInventoryEntry", "deleteSoftwareInventoryEntry", "requestAddSelectedHostTag");
    // Follow-up status questions can be classified differently from the original onboarding request.
    private static final Set<String> HOST_PROVISION_READ_TOOLS = Set.of("getHostProvisionStatus");

    // Universal tools available to all task types (always included)
    private static final Set<String> UNIVERSAL_TOOLS = Set.of(
            "getCurrentTime", "parseTime", "timeDiff",
            "calculate", "convertStorageUnit",
            "extractByRegex", "diffText", "textStats",
            "convertFormat", "prettyPrintJson", "extractJsonPath",
            "base64", "urlEncode", "hash"
    );

    // Tool whitelists by task type.
    // Names MUST match the actual @Tool annotated method names in tool classes.
    // Read-only restriction is enforced by PlanToolPolicy in PLAN mode; BUILD-mode queries
    // still retain executeScript/createTask so host inspection commands remain available.
    // EXECUTE, TROUBLESHOOT, DEPLOY → null → all tools allowed.
    private static final Map<TaskType, Set<String>> TOOL_WHITELIST = Map.ofEntries(
            Map.entry(TaskType.QUERY, Set.of(
                    "listHosts", "listHostsByStatus", "getHostTags",
                    "listRecentTasks", "getTaskDetail",
                    "getTaskStatus", "getTaskOutput",
                    "executeScript", "createTask",
                    "listSecurityFindings", "getSecurityFinding", "createOrUpdateSecurityFinding",
                    "listScripts", "getScriptDetail",
                    "listClusters", "getClusterDetail",
                    "getDashboardStats", "getHostMetrics",
                    "queryAuditLogs", "listScheduledTasks", "getInspectReports",
                    "fetchUrl", "webSearch", "searchKnowledge", "listChannels"
            )),
            Map.entry(TaskType.MONITOR, Set.of(
                    "listHosts", "listHostsByStatus",
                    "getDashboardStats", "getHostMetrics",
                    "executeScript", "createTask", "getTaskDetail",
                    "getTaskStatus", "getTaskOutput",
                    "queryAuditLogs", "listScheduledTasks", "getInspectReports",
                    "triggerScheduledTask", "searchKnowledge", "listChannels", "sendNotification"
            )),
            Map.entry(TaskType.GENERAL, Set.of(
                    "listHosts", "listHostsByStatus", "getHostTags",
                    "listRecentTasks", "listScripts", "getScriptDetail", "listClusters", "getClusterDetail",
                    "requestAddClusterMembers", "requestRemoveClusterMember",
                    "requestCreateCluster", "requestUpdateCluster", "requestDeleteCluster",
                    "addHost", "takeoverHost", "requestRemoveHost",
                    "requestAddHostTag", "requestRemoveHostTag", "requestCreateScript",
                    "getDashboardStats", "getHostMetrics", "queryAuditLogs", "listScheduledTasks", "getInspectReports",
                    "executeScript", "createTask", "getTaskDetail",
                    "getTaskStatus", "getTaskOutput",
                    "listSecurityFindings", "getSecurityFinding", "createOrUpdateSecurityFinding",
                    "saveSecurityFindingScript", "detectSoftware",
                    "fetchUrl", "webSearch", "searchKnowledge", "listChannels", "sendNotification"
            ))
    );

    /**
     * Select tools appropriate for the given task type.
     * Returns filtered array for QUERY/MONITOR/GENERAL, full array for EXECUTE/TROUBLESHOOT/DEPLOY.
     * Safety: if filtering produces 0 tools, falls back to all tools to prevent LLM from having no capabilities.
     */
    public ToolCallback[] selectTools(TaskType taskType, ToolCallback[] allTools) {
        if (!configService.getBoolean("ai.adaptive.enabled", true)) {
            return allTools;
        }

        Set<String> whitelist = TOOL_WHITELIST.get(taskType);
        if (whitelist == null) {
            return allTools;  // EXECUTE, TROUBLESHOOT, DEPLOY → all tools
        }

        ToolCallback[] filtered = Arrays.stream(allTools)
                .filter(t -> {
                    String name = t.getToolDefinition().name();
                    return whitelist.contains(name) || UNIVERSAL_TOOLS.contains(name)
                            || WORKFLOW_DRAFT_TOOLS.contains(name) || COORDINATION_TOOLS.contains(name)
                            || PROJECT_KNOWLEDGE_TOOLS.contains(name) || SESSION_TODO_TOOLS.contains(name)
                            || INVESTIGATION_TOOLS.contains(name) || RULE_CLUSTER_TOOLS.contains(name)
                            || INVENTORY_TOOLS.contains(name) || HOST_PROVISION_READ_TOOLS.contains(name)
                            || name.equals("pinExperience");
                })
                .toArray(ToolCallback[]::new);

        // Safety fallback: if filtering removes ALL tools, return full set instead of empty
        if (filtered.length == 0 && allTools.length > 0) {
            log.warn("Task type {}: whitelist filtered ALL {} tools to 0 — falling back to full tool set. " +
                    "Check TOOL_WHITELIST names match actual @Tool method names.", taskType, allTools.length);
            return allTools;
        }

        log.debug("Task type {}: filtered {} -> {} tools", taskType, allTools.length, filtered.length);
        return filtered;
    }
}
