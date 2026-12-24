package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.extension.SkillChatTool;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.service.ChatSessionLinks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Bound only during trusted server wiring. Neither callbacks nor grants are shared between turns. */
public final class CapabilityRegistry {
    public enum Effect { READ, OUTBOUND, NOTE, PREPARE, CHANGE, DISPATCH, STOP, INTERACT, DISCOVER }
    public enum ScopeKind { GLOBAL, BOUND, OPERATIONS, REVIEW, GENERATION, METRIC_SUBSCRIPTION, RETRIEVAL, SITE, SOURCE, TURN }

    public record Identity(String capabilityKey, Origin origin, Effect effect, ScopeKind scopeKind,
                           int contractVersion, String revision, String definitionDigest) {}
    public record Entry(Identity identity, ToolCallback callback, int schemaBytes, String connectionId) {
        public String name() { return identity.capabilityKey(); }
        public Origin origin() { return identity.origin(); }
        public ChatExecutionMode minimumMode() { return PlanToolPolicy.minimumMode(origin(), name()); }
    }

    public sealed interface Denial extends ToolCallback permits RequiresBuild, RequiresConnection, OutsideScope {}

    public record OutsideScope(ToolDefinition definition) implements Denial {
        @Override public ToolDefinition getToolDefinition() { return definition; }
        @Override public String call(String input) {
            return "{\"status\":\"SCOPE_REQUIRED\",\"executed\":false,\"retryable\":false}";
        }
    }

    /** The PLAN snapshot holds only the reviewed contract. It cannot reach the BUILD delegate. */
    public record RequiresBuild(ToolDefinition definition) implements Denial {
        public static final String RESPONSE = "{\"status\":\"MODE_REQUIRED\",\"requiredMode\":\"BUILD\",\"executed\":false,\"retryable\":false}";
        @Override public ToolDefinition getToolDefinition() { return definition; }
        @Override public String call(String input) { return RESPONSE; }
    }

    public record RequiresConnection(ToolDefinition definition) implements Denial {
        @Override public ToolDefinition getToolDefinition() { return definition; }
        @Override public String call(String input) {
            return "{\"status\":\"MCP_SELECTION_REQUIRED\",\"executed\":false,\"retryable\":false}";
        }
    }

    private record Registration(Origin origin, String sourceId, ToolCallback callback) {}
    private final List<Registration> registrations = new ArrayList<>();
    private List<String> initialTools = List.of();
    private final ChatExecutionMode mode;
    private final ScopeKind scope;
    private final boolean interactive;
    private final SessionToolBindings.Selection reviewedSelection;

    public CapabilityRegistry(ChatExecutionMode mode, ScopeKind scope) {
        this(mode, scope, false);
    }

    public CapabilityRegistry(ChatExecutionMode mode, ScopeKind scope, boolean interactive) {
        this(mode, scope, interactive, null);
    }

    /** A legacy incident without bindings can only use temporary retrieval tools. */
    public static CapabilityRegistry incidentReview(SessionToolBindings.Selection selection) {
        return selection == null ? new CapabilityRegistry(ChatExecutionMode.PLAN, ScopeKind.RETRIEVAL)
                : new CapabilityRegistry(ChatExecutionMode.PLAN, ScopeKind.OPERATIONS, true, selection);
    }

    private CapabilityRegistry(ChatExecutionMode mode, ScopeKind scope, boolean interactive,
                               SessionToolBindings.Selection reviewedSelection) {
        this.mode = Objects.requireNonNull(mode);
        this.scope = Objects.requireNonNull(scope);
        this.reviewedSelection = reviewedSelection;
        this.interactive = interactive && (scope == ScopeKind.GLOBAL || scope == ScopeKind.BOUND
                || scope == ScopeKind.OPERATIONS || scope == ScopeKind.REVIEW || generationOnly());
    }

    public boolean interactive() { return interactive; }

    boolean generationOnly() { return scope == ScopeKind.GENERATION; }

    /** Only definitions registered for this launch can appear in the first offer. */
    public void selectInitialTools(ChatSessionLinks links) {
        if (generationOnly()) initialTools = List.of("getSecurityFinding", "saveSecurityFindingScript");
        else if (scope == ScopeKind.REVIEW) initialTools = List.of("searchSiteRecords", "readSiteRecord");
        else if (links.configuration()) initialTools = List.of("describeOpsPlan", "findOpsMonitorSources",
                "listOpsRules", "listOpsNetworkMonitors", "readOpsNetworkProbe");
        else if (links.operations() != null) initialTools = List.of("readOpsIncident");
        else if (links.scan() != null) initialTools = List.of("listSecurityFindings", "getSecurityFinding", "getInvestigationSummary");
        else initialTools = List.of();
    }

    List<String> initialTools() { return initialTools; }

    /** Build the same groups as an interactive request without instantiating any delegates. */
    void describeGroup(Origin origin, Class<?> owner) {
        for (var method : owner.getDeclaredMethods()) {
            if (method.isAnnotationPresent(org.springframework.ai.tool.annotation.Tool.class)
                    && OperationTool.member(method.getName())) {
                register(origin, new OutsideScope(org.springframework.ai.tool.support.ToolDefinitions.from(method)));
            }
        }
    }

    /** Describe restricted core contracts without creating a global delegate or changing the scope. */
    public void describeMissing(Origin origin, Class<?> owner, String... names) {
        if (!interactive) return;
        for (var name : names) {
            if (registrations.stream().anyMatch(r -> name.equals(r.callback().getToolDefinition().name()))) continue;
            var method = Arrays.stream(owner.getDeclaredMethods()).filter(m -> name.equals(m.getName())
                    && m.isAnnotationPresent(org.springframework.ai.tool.annotation.Tool.class)).findFirst().orElseThrow();
            register(origin, new OutsideScope(org.springframework.ai.tool.support.ToolDefinitions.from(method)));
        }
    }

    public void register(Origin origin, ToolCallback... callbacks) {
        registerSource(origin, null, callbacks);
    }

    public boolean metricOnly() {
        return scope == ScopeKind.METRIC_SUBSCRIPTION;
    }

    SessionToolBindings.Selection reviewedSelection() { return reviewedSelection; }

    public boolean reviewOnly() { return scope == ScopeKind.REVIEW || reviewedSelection != null; }

    public void registerSource(Origin origin, String sourceId, ToolCallback... callbacks) {
        if (origin == Origin.SKILL_SCRIPT && (sourceId != null || mode != ChatExecutionMode.BUILD
                || !interactive || scope != ScopeKind.GLOBAL)) return;
        if (origin == Origin.BUSINESS_FORM && (sourceId != null || scope != ScopeKind.GLOBAL && scope != ScopeKind.BOUND)) return;
        boolean describe = interactive || scope == ScopeKind.RETRIEVAL && origin == Origin.EXTERNAL_KNOWLEDGE;
        for (var callback : PlanToolPolicy.register(describe ? ChatExecutionMode.BUILD : mode, origin, callbacks)) {
            if (!reservedOrigin(callback.getToolDefinition().name(), origin, callback)) continue;
            if (generationOnly() && !generationTool(origin, callback)) continue;
            if (reviewOnly() && !(callback instanceof OutsideScope) && !reviewRead(origin, callback)) continue;
            if (metricOnly() && (origin != Origin.OPERATIONS
                    || !"readOpsIncident".equals(callback.getToolDefinition().name()))) continue;
            if (origin == Origin.EXTERNAL_KNOWLEDGE && (sourceId == null || sourceId.isBlank())) continue;
            if (scope == ScopeKind.RETRIEVAL && !retrievalRead(origin, callback)) continue;
            var definition = callback.getToolDefinition();
            if (interactive && !ToolCatalog.known(definition.name()) && origin != Origin.MCP) continue;
            String source = callback instanceof McpChatTools.Lookup lookup ? lookup.connectionId() : sourceId;
            if (callback instanceof SkillChatTool skill) source = skill.catalogRevision();
            if (callback instanceof SkillScriptTools.Run script) {
                source = script.catalogRevision();
                if (source == null || source.isBlank()) continue;
            }
            if (origin == Origin.MCP && (source == null || source.isBlank() || sourceId != null && !sourceId.equals(source))) continue;
            if (mode == ChatExecutionMode.PLAN && PlanToolPolicy.minimumMode(origin, definition.name()) == ChatExecutionMode.BUILD) {
                callback = new RequiresBuild(definition);
            } else if (interactive && callback instanceof McpChatTools.Lookup lookup && !lookup.selected()) {
                callback = new RequiresConnection(definition);
            }
            registrations.add(new Registration(origin, source, callback));
        }
    }

    /** Generation has a closed catalog, including during discovery and suspended batch rebinding. */
    private static boolean generationTool(Origin origin, ToolCallback callback) {
        String name = callback.getToolDefinition().name();
        return switch (origin) {
            case SECURITY_READ -> name.equals("getSecurityFinding");
            case SECURITY_WRITE -> name.equals("saveSecurityFindingScript");
            case USER_QUESTION, FILES, DISCOVERY -> PlanToolPolicy.minimumMode(origin, name) == ChatExecutionMode.PLAN;
            case PROJECT_KNOWLEDGE, SESSION_TODO, TIME, CALCULATOR, TEXT, DATA, ENCODING ->
                    OperationTool.member(name) && PlanToolPolicy.minimumMode(origin, name) == ChatExecutionMode.PLAN;
            case NOTEBOOK, TODOS, UTILITIES -> callback instanceof OperationTool;
            default -> callback instanceof OutsideScope;
        };
    }

    private boolean reviewRead(Origin origin, ToolCallback callback) {
        return switch (origin) {
            case SITE, LOCAL_KNOWLEDGE, DISCOVERY -> retrievalRead(origin, callback);
            case OPERATIONS, KNOWLEDGE -> reviewedSelection != null && PlanToolPolicy.isRead(origin, callback.getToolDefinition().name());
            case PROJECT_KNOWLEDGE, SESSION_TODO, FILES, TIME, CALCULATOR, TEXT, DATA, ENCODING ->
                    PlanToolPolicy.isRead(origin, callback.getToolDefinition().name());
            case NOTEBOOK, TODOS, UTILITIES -> callback instanceof OperationTool;
            default -> false;
        };
    }

    public void describeForm(com.easyshell.server.ai.action.BusinessFormTools.Form form) {
        if (interactive && mode == ChatExecutionMode.PLAN && (scope == ScopeKind.GLOBAL || scope == ScopeKind.BOUND)
                && form.step().toolName.equals(form.definition().name())) {
            registrations.add(new Registration(Origin.BUSINESS_FORM, null, new RequiresBuild(form.definition())));
        }
    }

    /** Fold only methods that survived origin and scope checks, after any per-agent filtering. */
    public void groupOperations() {
        var members = registrations.stream().filter(r -> switch (r.origin()) {
            case PROJECT_KNOWLEDGE, SESSION_TODO, TIME, CALCULATOR, TEXT, DATA, ENCODING ->
                    OperationTool.member(r.callback().getToolDefinition().name());
            default -> false;
        }).toList();
        var grouped = OperationTool.from(members.stream().map(Registration::callback).toList());
        registrations.removeAll(members);
        for (var callback : grouped) {
            register(switch (callback.getToolDefinition().name()) {
                case "notebook" -> Origin.NOTEBOOK;
                case "sessionTodos" -> Origin.TODOS;
                case "utilities" -> Origin.UTILITIES;
                default -> throw new IllegalStateException("Unreviewed operation group");
            }, callback);
        }
    }

    /** Only prepared reads, a bound document catalog and local discovery. */
    static boolean retrievalRead(Origin origin, ToolCallback callback) {
        String name = callback.getToolDefinition().name();
        return switch (origin) {
            case SITE -> name.equals("searchSiteRecords") || name.equals("readSiteRecord");
            case LOCAL_KNOWLEDGE, EXTERNAL_KNOWLEDGE -> name.equals("searchKnowledge") || name.equals("readKnowledgeBlock");
            case DISCOVERY -> Set.of("toolCatalog", "manageTools").contains(name) && callback instanceof CapabilityDiscoveryTool;
            case DOCUMENT_SKILL -> name.equals("loadDocumentSkill") && callback instanceof SkillChatTool skill && skill.selected();
            default -> false;
        };
    }

    public List<Entry> entries() {
        var entries = new LinkedHashMap<String, Entry>();
        for (var registration : registrations) {
            var origin = registration.origin();
            var sourceId = registration.sourceId();
            var callback = registration.callback();
            var definition = callback.getToolDefinition();
            var name = definition.name();
            String contract = name + '\0' + definition.description() + '\0' + definition.inputSchema();
            byte[] bytes = contract.getBytes(StandardCharsets.UTF_8);
            // MCP callback names already commit to endpoint, revision and the reviewed tool digest.
            String revision = switch (origin) {
                case MCP -> name;
                case DOCUMENT_SKILL, SKILL_SCRIPT -> sourceId == null ? digest(bytes) : sourceId;
                default -> sourceId == null ? "" : digest(sourceId.getBytes(StandardCharsets.UTF_8));
            };
            var kind = switch (origin) {
                case SITE -> ScopeKind.SITE;
                case LOCAL_KNOWLEDGE, EXTERNAL_KNOWLEDGE, KNOWLEDGE, MCP, DOCUMENT_SKILL, SKILL_SCRIPT -> ScopeKind.SOURCE;
                case DISCOVERY, USER_QUESTION, BUSINESS_FORM -> ScopeKind.TURN;
                default -> scope;
            };
            var identity = new Identity(name, origin, effect(origin, name), kind, 1, revision, digest(bytes));
            var entry = new Entry(identity, callback, bytes.length, origin == Origin.MCP ? sourceId : null);
            if (entries.putIfAbsent(name, entry) != null) {
                throw new IllegalStateException("Conflicting tool registration: " + name);
            }
        }
        return List.copyOf(entries.values());
    }

    private static boolean reservedOrigin(String name, Origin origin, ToolCallback callback) {
        if (SkillScriptTools.NAME.equals(name) || origin == Origin.SKILL_SCRIPT || callback instanceof SkillScriptTools.Run) {
            return origin == Origin.SKILL_SCRIPT && SkillScriptTools.NAME.equals(name) && callback instanceof SkillScriptTools.Run;
        }
        if (name.startsWith("mcpLookup_") || origin == Origin.MCP) {
            return origin == Origin.MCP && name.startsWith("mcpLookup_") && callback instanceof McpChatTools.Lookup;
        }
        if (name.equals("loadDocumentSkill") || origin == Origin.DOCUMENT_SKILL) {
            return origin == Origin.DOCUMENT_SKILL && callback instanceof SkillChatTool;
        }
        return switch (name) {
            case "findFiles", "readFile" -> origin == Origin.FILES;
            case "utilities" -> origin == Origin.UTILITIES && callback instanceof OperationTool;
            case "notebook" -> origin == Origin.NOTEBOOK && callback instanceof OperationTool;
            case "sessionTodos" -> origin == Origin.TODOS && callback instanceof OperationTool;
            case "listHosts", "listClusters", "getTaskDetail" -> PlanToolPolicy.isRead(origin, name);
            case "executeScript" -> origin == Origin.SHELL || origin == Origin.SCOPED_OPERATIONS;
            case "webSearch" -> origin == Origin.WEB_SEARCH;
            case "fetchUrl" -> origin == Origin.WEB_FETCH;
            case "listProjectKnowledge", "saveProjectNote", "saveProjectPlan", "saveProjectTodo", "updateProjectTodo" ->
                    origin == Origin.PROJECT_KNOWLEDGE;
            case "readSessionTodos", "writeSessionTodos" -> origin == Origin.SESSION_TODO;
            case "searchSiteRecords", "readSiteRecord" -> origin == Origin.SITE;
            case "searchKnowledge", "readKnowledgeBlock" -> origin == Origin.LOCAL_KNOWLEDGE
                    || origin == Origin.EXTERNAL_KNOWLEDGE || origin == Origin.KNOWLEDGE && name.equals("searchKnowledge");
            case "findCapabilities", "deepAnalysis", "scriptSafetyReview" -> false;
            case "toolCatalog", "manageTools" -> origin == Origin.DISCOVERY && callback instanceof CapabilityDiscoveryTool;
            case "askUser" -> origin == Origin.USER_QUESTION;
            case "pinExperience" -> origin == Origin.PRIVATE_EXPERIENCE;
            case "delegateTask" -> origin == Origin.TRUSTED_DELEGATION;
            case "getTaskResult" -> origin == Origin.DELEGATED_RESULT;
            default -> origin != Origin.SITE && origin != Origin.LOCAL_KNOWLEDGE && origin != Origin.EXTERNAL_KNOWLEDGE
                    && origin != Origin.DISCOVERY && origin != Origin.KNOWLEDGE;
        };
    }

    private static Effect effect(Origin origin, String name) {
        return switch (origin) {
            case MCP, WEB_FETCH, WEB_SEARCH, EXTERNAL_KNOWLEDGE -> Effect.OUTBOUND;
            case USER_QUESTION -> Effect.INTERACT;
            case DISCOVERY -> Effect.DISCOVER;
            case PRIVATE_EXPERIENCE, NOTEBOOK, TODOS -> Effect.NOTE;
            case PROJECT_KNOWLEDGE, SESSION_TODO -> PlanToolPolicy.isRead(origin, name) ? Effect.READ : Effect.NOTE;
            case BUSINESS_FORM -> Effect.PREPARE;
            case SOFTWARE, SHELL, TRUSTED_DELEGATION, SKILL_SCRIPT -> Effect.DISPATCH;
            case SITE, KNOWLEDGE, LOCAL_KNOWLEDGE, DOCUMENT_SKILL -> Effect.READ;
            case WORKFLOW -> switch (name) {
                case "readWorkflow", "validateWorkflowDefinition" -> Effect.READ;
                default -> Effect.CHANGE;
            };
            case NOTIFICATION -> "listChannels".equals(name) ? Effect.READ : Effect.OUTBOUND;
            case HOST_MANAGEMENT -> "getHostProvisionStatus".equals(name) ? Effect.READ : Effect.DISPATCH;
            case SECURITY_PLAN_SUMMARY, SECURITY_WRITE -> "getInvestigationSummary".equals(name) ? Effect.READ : Effect.CHANGE;
            default -> {
                if (PlanToolPolicy.isRead(origin, name)) yield Effect.READ;
                if (origin == Origin.OPERATIONS && ("getOpsRepairStatus".equals(name)
                        || "listOpsRepairExperience".equals(name))) yield Effect.READ;
                yield switch (name) {
                    case "executeScript", "createTask", "triggerScheduledTask", "tryOpsRule", "tryOpsNetworkMonitor",
                            "reuseOpsRepair", "proposeOpsRepair", "addHost", "takeoverHost" -> Effect.DISPATCH;
                    default -> Effect.CHANGE;
                };
            }
        };
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public ToolCallback[] callbacks() {
        return registrations.stream().map(Registration::callback).toArray(ToolCallback[]::new);
    }

    CapabilityRegistry copy() {
        var copy = new CapabilityRegistry(mode, scope, interactive, reviewedSelection);
        copy.registrations.addAll(registrations);
        copy.initialTools = initialTools;
        return copy;
    }

    /** Keep only exact callback instances authorized for this agent. */
    public CapabilityRegistry retain(ToolCallback[] selected) {
        var allowed = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<ToolCallback, Boolean>());
        if (selected != null) allowed.addAll(Arrays.asList(selected));
        registrations.removeIf(entry -> !allowed.contains(entry.callback()));
        return this;
    }

    public void removeOrigins(Origin... removed) {
        var origins = Set.of(removed);
        registrations.removeIf(entry -> origins.contains(entry.origin()));
    }

    public boolean allowsDelegation() {
        return registrations.stream().anyMatch(entry -> entry.origin() == Origin.TRUSTED_DELEGATION
                && !(entry.callback() instanceof Denial)
                && "delegateTask".equals(entry.callback().getToolDefinition().name()));
    }
}
