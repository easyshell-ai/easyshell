package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.capability.CapabilityRegistry.Entry;
import com.easyshell.server.ai.capability.CapabilityRegistry.Identity;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Server-owned browse order. Membership describes a tool, never grants it. */
final class ToolCatalog {
    private record Group(String id, String description, String... names) {
        String module() { return id.substring(0, id.indexOf('.')); }

        List<Entry> members(Map<String, Entry> eligible) {
            if (this == MCP) {
                return eligible.values().stream().filter(entry -> entry.origin() == Origin.MCP)
                        .sorted(Comparator.comparing(Entry::name)).toList();
            }
            return Arrays.stream(names).map(eligible::get).filter(Objects::nonNull).toList();
        }
    }

    private static final Group MCP = new Group("network.mcp", "Reviewed external lookups");
    private static final List<Group> GROUPS = List.of(
            new Group("session.control", "Interaction, delegation and tools",
                    "toolCatalog", "manageTools", "askUser", "delegateTask", "getTaskResult"),
            new Group("session.notes", "Notes, plans, todos and experience",
                    "notebook", "sessionTodos", "pinExperience", "listProjectKnowledge", "saveProjectNote",
                    "saveProjectPlan", "saveProjectTodo", "updateProjectTodo", "readSessionTodos", "writeSessionTodos"),
            new Group("records.site", "Site records", "searchSiteRecords", "readSiteRecord"),
            new Group("records.knowledge", "Knowledge and document Skills",
                    "searchKnowledge", "readKnowledgeBlock", "loadDocumentSkill"),
            new Group("records.files", "Session files", "findFiles", "readFile"),
            new Group("network.lookup", "Search and web pages", "webSearch", "fetchUrl"),
            MCP,
            new Group("utility.time", "Time and calculations",
                    "getCurrentTime", "parseTime", "timeDiff", "calculate", "convertStorageUnit"),
            new Group("utility.data", "Utilities, text, data and encoding",
                    "utilities", "extractByRegex", "diffText", "textStats", "convertFormat", "prettyPrintJson",
                    "extractJsonPath", "base64", "urlEncode", "hash"),
            new Group("hosts.access", "Hosts, provisioning and tags",
                    "listHosts", "listHostsByStatus", "getHostTags", "requestAddHostTag", "requestRemoveHostTag",
                    "addHost", "takeoverHost", "getHostProvisionStatus", "requestRemoveHost"),
            new Group("hosts.inventory", "Software inventory",
                    "detectSoftware", "listSoftwareInventory", "saveSoftwareInventoryEntry",
                    "deleteSoftwareInventoryEntry", "requestAddSelectedHostTag"),
            new Group("clusters.manual", "Clusters and membership",
                    "listClusters", "getClusterDetail", "requestAddClusterMembers", "requestRemoveClusterMember",
                    "requestCreateCluster", "requestUpdateCluster", "requestDeleteCluster"),
            new Group("clusters.rules", "Rule-based clusters",
                    "listRuleClusters", "getRuleCluster", "requestCreateRuleCluster", "requestUpdateRuleCluster",
                    "requestDeleteRuleCluster"),
            new Group("execution.scripts", "Scripts and tasks",
                    "listScripts", "getScriptDetail", "requestCreateScript", "executeScript", "createTask",
                    "listRecentTasks", "getTaskDetail", "getTaskStatus", "getTaskOutput"),
            new Group("execution.skills", "Approved sandbox execution of published Skill scripts",
                    SkillScriptTools.NAME),
            new Group("execution.workflow", "Workflow drafts",
                    "createWorkflowDraft", "readWorkflow", "validateWorkflowDefinition", "saveWorkflowDraft"),
            new Group("monitoring.overview", "Metrics, inspections, notifications and audit",
                    "getDashboardStats", "getHostMetrics", "listScheduledTasks", "getInspectReports",
                    "triggerScheduledTask", "listChannels", "sendNotification", "queryAuditLogs"),
            new Group("ops.intake", "Operations plan setup", "prepareOpsPlan", "openManualOpsPlan"),
            new Group("ops.sources", "Plans, sources and incident evidence",
                    "describeOpsPlan", "readOpsNetworkProbe", "findOpsMonitorSources", "subscribeOpsMonitorSource",
                    "readOpsIncident"),
            new Group("ops.rules", "Host monitoring rules",
                    "listOpsRules", "inspectOpsRule", "readOpsRuleSample", "createOpsRule", "updateOpsRule",
                    "deleteOpsRule", "setOpsRuleEnabled", "tryOpsRule"),
            new Group("ops.network", "Network monitors",
                    "listOpsNetworkMonitors", "inspectOpsNetworkMonitor", "findReusableOpsNetworkMonitors",
                    "reuseOpsNetworkMonitor", "createOpsNetworkMonitor", "updateOpsNetworkMonitor",
                    "tryOpsNetworkMonitor", "setOpsNetworkMonitorEnabled", "deleteOpsNetworkMonitor"),
            new Group("ops.repair", "Host repairs",
                    "proposeOpsRepair", "reuseOpsRepair", "getOpsRepairStatus", "listOpsRepairExperience",
                    "shareOpsRepairExperience"),
            new Group("security.investigation", "Investigations and findings",
                    "prepareSecurityInvestigation", "listSecurityFindings", "getSecurityFinding",
                    "getInvestigationSummary", "summarizeSecurityInvestigation", "createOrUpdateSecurityFinding",
                    "reviseInvestigationFinding", "saveSecurityFindingScript"));

    private static final Set<String> KNOWN = Set.of(GROUPS.stream().flatMap(group -> Arrays.stream(group.names()))
            .toArray(String[]::new));

    /** Dynamic MCP IDs are reviewed separately by callback origin and type. */
    static boolean known(String name) { return name != null && KNOWN.contains(name); }

    record Query(String module, String group, String id, String connectionId, String cursor, int limit) {
        static final Query FIRST = new Query(null, null, null, null, null, 20);
    }

    private final Map<Group, List<Entry>> visible = new LinkedHashMap<>();

    ToolCatalog(Map<String, Entry> eligible) {
        for (var group : GROUPS) {
            var members = group.members(eligible);
            if (!members.isEmpty()) visible.put(group, members);
        }
    }

    Map<String, Object> page(Query query, Map<String, Identity> bindings) {
        var modules = new LinkedHashMap<String, List<Map<String, Object>>>();
        var tools = new ArrayList<Map<String, Object>>();
        boolean afterCursor = query.cursor() == null;
        boolean more = false;
        for (var row : visible.entrySet()) {
            var group = row.getKey();
            if (query.module() != null && !query.module().equals(group.module())) continue;
            if (query.group() != null && !query.group().equals(group.id())) continue;
            int count = 0;
            for (var entry : row.getValue()) {
                if (query.id() != null && !query.id().equals(entry.name())) continue;
                if (query.connectionId() != null && !query.connectionId().equals(entry.connectionId())) continue;
                count++;
                if (!afterCursor) afterCursor = entry.name().equals(query.cursor());
                else if (tools.size() < query.limit()) tools.add(item(group, entry, bindings));
                else more = true;
            }
            if (count > 0) modules.computeIfAbsent(group.module(), ignored -> new ArrayList<>())
                    .add(Map.of("id", group.id(), "description", group.description(), "count", count));
        }
        if (!afterCursor) return Map.of("status", "INVALID_CURSOR");
        var result = new LinkedHashMap<String, Object>();
        result.put("modules", modules.entrySet().stream()
                .map(module -> Map.of("id", module.getKey(), "groups", module.getValue())).toList());
        result.put("tools", tools);
        if (more) result.put("nextCursor", tools.get(tools.size() - 1).get("id"));
        return result;
    }

    private static Map<String, Object> item(Group group, Entry entry, Map<String, Identity> bindings) {
        var identity = entry.identity();
        var item = new LinkedHashMap<String, Object>(Map.of("id", entry.name(), "module", group.module(), "group", group.id(),
                "effect", identity.effect().name(), "minimumMode", entry.minimumMode().name(),
                "origin", entry.origin().name(), "scope", identity.scopeKind().name(),
                "contractVersion", identity.contractVersion(), "description", description(entry),
                "bound", entry.origin() == Origin.DISCOVERY || identity.equals(bindings.get(entry.name()))));
        if (entry.connectionId() != null) item.put("connectionId", entry.connectionId());
        return item;
    }

    private static String description(Entry entry) {
        // Revision-specific Skill metadata and MCP endpoint details belong only in the revalidated definition.
        return switch (entry.origin()) {
            case DOCUMENT_SKILL -> "Read a published document Skill by ID. Bind to see permitted Skills.";
            case SKILL_SCRIPT -> "Run a packaged Skill script in isolation with one-time human approval. Read it with loadDocumentSkill.";
            case MCP -> "Reviewed read-only lookup. Bind this ID for the definition. Requires connection selection and approval.";
            default -> {
                String text = entry.callback().getToolDefinition().description();
                yield text.codePointCount(0, text.length()) <= 120 ? text : text.substring(0, text.offsetByCodePoints(0, 120)) + "…";
            }
        };
    }

    /** Expand the entire eligible group, independent of the last page read. Controls are permanent. */
    Set<String> expand(List<String> ids, List<String> groupIds) {
        if (groupIds.contains(MCP.id())) return null;
        var names = new LinkedHashSet<>(ids);
        var remaining = new LinkedHashSet<>(groupIds);
        visible.forEach((group, members) -> {
            if (remaining.remove(group.id())) {
                for (var entry : members) if (entry.origin() != Origin.DISCOVERY) names.add(entry.name());
            }
        });
        return remaining.isEmpty() ? names : null;
    }
}
