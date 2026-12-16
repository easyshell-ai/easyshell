package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.extension.SkillChatTool;
import org.springframework.ai.tool.ToolCallback;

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
    public enum ScopeKind { GLOBAL, BOUND, OPERATIONS, METRIC_SUBSCRIPTION, RETRIEVAL, SITE, SOURCE, TURN }

    public record Identity(String capabilityKey, Origin origin, Effect effect, ScopeKind scopeKind,
                           int contractVersion, String revision, String definitionDigest) {}
    public record Entry(Identity identity, ToolCallback callback, int schemaBytes) {
        public String name() { return identity.capabilityKey(); }
        public Origin origin() { return identity.origin(); }
    }

    private record Registration(Origin origin, String sourceId, ToolCallback callback) {}
    private final List<Registration> registrations = new ArrayList<>();
    private final ChatExecutionMode mode;
    private final ScopeKind scope;

    public CapabilityRegistry(ChatExecutionMode mode, ScopeKind scope) {
        this.mode = Objects.requireNonNull(mode);
        this.scope = Objects.requireNonNull(scope);
    }

    public void register(Origin origin, ToolCallback... callbacks) {
        registerSource(origin, null, callbacks);
    }

    public boolean metricOnly() {
        return scope == ScopeKind.METRIC_SUBSCRIPTION;
    }

    public void registerSource(Origin origin, String sourceId, ToolCallback... callbacks) {
        if (origin == Origin.BUSINESS_FORM && (sourceId != null || scope != ScopeKind.GLOBAL && scope != ScopeKind.BOUND)) return;
        for (var callback : PlanToolPolicy.register(mode, origin, callbacks)) {
            if (metricOnly() && (origin != Origin.OPERATIONS
                    || !"readOpsIncident".equals(callback.getToolDefinition().name()))) continue;
            if (origin == Origin.EXTERNAL_KNOWLEDGE && (sourceId == null || sourceId.isBlank())) continue;
            if (scope == ScopeKind.RETRIEVAL && !retrievalRead(origin, callback)) continue;
            registrations.add(new Registration(origin, sourceId, callback));
        }
    }

    /** Only prepared reads, a bound document catalog and local discovery. */
    static boolean retrievalRead(Origin origin, ToolCallback callback) {
        String name = callback.getToolDefinition().name();
        return switch (origin) {
            case SITE -> name.equals("searchSiteRecords") || name.equals("readSiteRecord");
            case LOCAL_KNOWLEDGE, EXTERNAL_KNOWLEDGE -> name.equals("searchKnowledge") || name.equals("readKnowledgeBlock");
            case DISCOVERY -> name.equals("findCapabilities") && callback instanceof CapabilityDiscoveryTool;
            case DOCUMENT_SKILL -> name.equals("loadDocumentSkill") && callback instanceof SkillChatTool;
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
            if (!reservedOrigin(name, origin, callback)) continue;
            String contract = name + '\0' + definition.description() + '\0' + definition.inputSchema();
            byte[] bytes = contract.getBytes(StandardCharsets.UTF_8);
            // MCP callback names already commit to endpoint, revision and the reviewed tool digest.
            String revision = switch (origin) {
                case MCP -> name;
                case DOCUMENT_SKILL -> digest(bytes);
                default -> sourceId == null ? "" : digest(sourceId.getBytes(StandardCharsets.UTF_8));
            };
            var kind = switch (origin) {
                case SITE -> ScopeKind.SITE;
                case LOCAL_KNOWLEDGE, EXTERNAL_KNOWLEDGE, KNOWLEDGE, MCP, DOCUMENT_SKILL -> ScopeKind.SOURCE;
                case DISCOVERY, USER_QUESTION, BUSINESS_FORM -> ScopeKind.TURN;
                default -> scope;
            };
            var identity = new Identity(name, origin, effect(origin, name), kind, 1, revision, digest(bytes));
            if (entries.putIfAbsent(name, new Entry(identity, callback, bytes.length)) != null) {
                throw new IllegalStateException("Conflicting tool registration: " + name);
            }
        }
        return List.copyOf(entries.values());
    }

    private static boolean reservedOrigin(String name, Origin origin, ToolCallback callback) {
        if (name.startsWith("mcpLookup_") || origin == Origin.MCP) {
            return origin == Origin.MCP && name.startsWith("mcpLookup_") && callback instanceof McpChatTools.Lookup;
        }
        if (name.equals("loadDocumentSkill") || origin == Origin.DOCUMENT_SKILL) {
            return origin == Origin.DOCUMENT_SKILL && callback instanceof SkillChatTool;
        }
        return switch (name) {
            case "searchSiteRecords", "readSiteRecord" -> origin == Origin.SITE;
            case "searchKnowledge", "readKnowledgeBlock" -> origin == Origin.LOCAL_KNOWLEDGE
                    || origin == Origin.EXTERNAL_KNOWLEDGE || origin == Origin.KNOWLEDGE && name.equals("searchKnowledge");
            case "findCapabilities" -> origin == Origin.DISCOVERY && callback instanceof CapabilityDiscoveryTool;
            case "askUser" -> origin == Origin.USER_QUESTION;
            case "pinExperience" -> origin == Origin.PRIVATE_EXPERIENCE;
            case "delegateTask" -> origin == Origin.TRUSTED_DELEGATION;
            default -> origin != Origin.SITE && origin != Origin.LOCAL_KNOWLEDGE && origin != Origin.EXTERNAL_KNOWLEDGE
                    && origin != Origin.DISCOVERY && origin != Origin.KNOWLEDGE;
        };
    }

    private static Effect effect(Origin origin, String name) {
        return switch (origin) {
            case MCP, WEB_FETCH, WEB_SEARCH, EXTERNAL_KNOWLEDGE -> Effect.OUTBOUND;
            case USER_QUESTION -> Effect.INTERACT;
            case DISCOVERY -> Effect.DISCOVER;
            case PRIVATE_EXPERIENCE -> Effect.NOTE;
            case PROJECT_KNOWLEDGE, SESSION_TODO -> PlanToolPolicy.planning(origin, name) ? Effect.READ : Effect.NOTE;
            case BUSINESS_FORM -> Effect.PREPARE;
            case SOFTWARE, SHELL, TRUSTED_DELEGATION -> Effect.DISPATCH;
            case SITE, KNOWLEDGE, LOCAL_KNOWLEDGE, DOCUMENT_SKILL -> Effect.READ;
            default -> {
                if (PlanToolPolicy.planning(origin, name)) yield Effect.READ;
                yield switch (name) {
                    case "executeScript", "createTask", "triggerScheduledTask", "tryOpsRule", "tryOpsNetworkMonitor",
                            "reuseOpsRepair", "proposeOpsRepair", "addHost", "takeoverHost" -> Effect.DISPATCH;
                    case "sendNotification" -> Effect.OUTBOUND;
                    case "listChannels", "getHostProvisionStatus", "getInvestigationSummary",
                            "readWorkflow", "validateWorkflowDefinition" -> Effect.READ;
                    default -> origin == Origin.OPERATIONS && (name.startsWith("get") || name.startsWith("read")
                            || name.startsWith("list") || name.startsWith("describe") || name.startsWith("inspect")
                            || name.startsWith("find")) ? Effect.READ : Effect.CHANGE;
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

    public ToolCallback[] planning() {
        return entries().stream().filter(entry -> entry.identity().effect() == Effect.READ
                        && PlanToolPolicy.planning(entry.origin(), entry.name()))
                .map(Entry::callback).toArray(ToolCallback[]::new);
    }

    CapabilityRegistry copy() {
        var copy = new CapabilityRegistry(mode, scope);
        copy.registrations.addAll(registrations);
        return copy;
    }

    /** Project registered origins first; agent permissions can only narrow this independent view. */
    public CapabilityRegistry planner() {
        return copy().retain(planning());
    }

    /** A selector may prune registered callbacks, never substitute objects sharing the same name. */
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

    public void restrictKnowledgeSource() {
        removeOrigins(Origin.TRUSTED_DELEGATION, Origin.WEB_FETCH, Origin.WEB_SEARCH, Origin.PROJECT_KNOWLEDGE,
                Origin.DOCUMENT_SKILL, Origin.BUSINESS_FORM);
        registrations.removeIf(entry -> entry.origin() == Origin.OPERATIONS
                && "listOpsRepairExperience".equals(entry.callback().getToolDefinition().name()));
    }
}
