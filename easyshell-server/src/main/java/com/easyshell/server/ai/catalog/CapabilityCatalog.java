package com.easyshell.server.ai.catalog;

import com.easyshell.server.ai.catalog.NativeGroups.Topic;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.resource.ResourceAgentRepository;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.service.ChatTurnService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** A preview describes candidates, never a dispatch decision or a reconstruction of an earlier turn. */
@Service
@RequiredArgsConstructor
public class CapabilityCatalog {
    private final AiSessionAccess access;
    private final ResourceAgentRepository resources;
    private final JdbcTemplate jdbc;
    private final AiChatRuns runs;
    private final ChatTurnService turns;
    private final CatalogModels models;
    private final NativeGroups nativeGroups;
    private final OrchestratorEngine engine;
    private final Optional<SharedReadRegistration> sharedReads;

    public enum Scope { NEW, GLOBAL, HOST, CLUSTER, SELECTION, OPERATIONS, INVESTIGATION, REVIEW, HISTORY, UNAVAILABLE }
    public enum State { EXPECTED, CONDITIONAL }
    public enum Reason { DISABLED, MODEL, TOOLS, SETTINGS, HISTORY, TARGET, GLOBAL, BUILD_HOST, BUILD_FORM, EXTENSION, REVIEW }
    public enum Effect { READ, PREPARE, DISPATCH, OUTBOUND }
    public record Group(String key, Effect effect, State state, Reason reason) {}
    public record Attempt(String runId, int number, String status) {}
    public record Preview(String sessionId, Scope scope, ChatExecutionMode mode, Boolean toolsEnabled,
                          String model, boolean embeddingConfigured, List<Group> groups, List<Attempt> attempts) {}

    @Transactional(readOnly = true)
    public Preview preview(Long actor, String sourceIp, String sessionId) {
        var session = sessionId == null ? null : access.requireReadable(sessionId, actor);
        if (sessionId != null && (session == null || !sessionId.equals(session.getId()))) {
            throw new BusinessException(404, "Session unavailable");
        }
        var turn = session == null ? null : turns.current(sessionId);
        var attempts = attempts(sessionId, turn);
        // Shared history is not a grant to reuse another actor's target or model preferences.
        boolean own = session != null && actor.equals(session.getUserId()) && session.getParentSessionId() == null
                && AiSessionAccess.isLegacyWritable(session);
        var settings = own && turn != null && actor.equals(turn.userId()) ? settings(turn, attempts) : null;
        var scope = scope(session, own, settings);
        var mode = settings == null ? null : mode(settings.executionMode());
        Boolean enabled = settings == null ? null : !Boolean.FALSE.equals(settings.enableTools());
        var config = models.read(settings == null ? null : settings.provider(),
                settings == null ? null : settings.model());
        var gate = condition(scope, mode, enabled, config, settings == null ? null : settings.targetAgentIds());
        Set<String> registered = Set.of();
        if (scope == Scope.GLOBAL && gate == null) {
            // Only an actual unbound session reaches this branch. Binding a workspace can create
            // identities and qualifying a stale resource can archive it; neither belongs in a GET.
            var context = new AiToolContext(actor, sourceIp, sessionId, new AiToolContext.Global(), mode);
            registered = Arrays.stream(engine.executionCallbacks(context, false, settings.agentKey()))
                    .map(callback -> callback.getToolDefinition().name()).collect(Collectors.toSet());
        }
        var candidates = registered;
        var groups = nativeGroups.registrations().stream()
                .map(registration -> group(registration, gate, scope, candidates)).toList();
        return new Preview(sessionId, scope, mode, enabled, config.model(), config.embeddingConfigured(), groups, attempts);
    }

    private List<Attempt> attempts(String sessionId, ChatTurnService.Turn turn) {
        if (turn == null || !sessionId.equals(turn.sessionId()) || turn.id() == null || turn.id().isBlank()) {
            return List.of();
        }
        return turns.attempts(turn.id()).stream()
                .filter(a -> sessionId.equals(a.sessionId()) && turn.id().equals(a.turnId()))
                .map(a -> new Attempt(a.runId(), a.attemptNo(), a.status())).toList();
    }

    private AiChatRuns.DeliverySettings settings(ChatTurnService.Turn turn, List<Attempt> attempts) {
        if (attempts.isEmpty()) return null;
        // Attempts are ordered by attempt number. Terminal turns clear their active run ID.
        String runId = attempts.get(attempts.size() - 1).runId();
        if (runId == null || runId.isBlank()) return null;
        if (turn.activeRunId() == null && !turn.terminal()) return null;
        if (turn.activeRunId() != null && !runId.equals(turn.activeRunId())) return null;
        return runs.deliverySettings(turn.sessionId(), runId);
    }

    private Scope scope(AiChatSession session, boolean own, AiChatRuns.DeliverySettings settings) {
        if (session == null) return Scope.NEW;
        if (!own) return Scope.HISTORY;
        if (sharedReads.isPresent() && sharedReads.get().reviewOnly(session)) return Scope.REVIEW;
        var links = ChatSessionLinks.read(jdbc, session.getId());
        if (links.reviewRef() != null) return Scope.REVIEW;
        if (links.operations() != null) return Scope.OPERATIONS;
        if (links.investigation()) return Scope.INVESTIGATION;
        if (links.generation() != null) return Scope.HISTORY;
        if (session.getResourceAgentId() != null) {
            return resources.findById(session.getResourceAgentId()).filter(resource -> !resource.isArchived())
                    .map(resource -> resource.getResourceType() == ResourceType.HOST ? Scope.HOST : Scope.CLUSTER)
                    .orElse(Scope.UNAVAILABLE);
        }
        if (session.getWorkspaceClusterId() != null) return Scope.CLUSTER;
        if (settings != null && settings.targetAgentIds() != null) return Scope.SELECTION;
        return Scope.GLOBAL;
    }

    private static ChatExecutionMode mode(String mode) {
        return Arrays.stream(ChatExecutionMode.values()).filter(value -> value.name().equals(mode))
                .findFirst().orElse(null);
    }

    private static Reason condition(Scope scope, ChatExecutionMode mode, Boolean enabled,
                                    CatalogModels.Configuration config, List<String> targets) {
        if (scope == Scope.HISTORY) return Reason.HISTORY;
        if (scope == Scope.UNAVAILABLE) return Reason.TARGET;
        if (!config.enabled()) return Reason.DISABLED;
        if (!config.configured()) return Reason.MODEL;
        if (Boolean.FALSE.equals(enabled)) return Reason.TOOLS;
        if (scope != Scope.NEW && (mode == null || enabled == null)) return Reason.SETTINGS;
        if (targets != null && (targets.isEmpty() || targets.stream().anyMatch(String::isBlank)
                || Set.copyOf(targets).size() != targets.size())) return Reason.TARGET;
        return null;
    }

    private Group group(NativeGroups.Registration entry, Reason gate, Scope scope, Set<String> registered) {
        var topic = entry.topic();
        var effect = switch (topic) {
            case SHELL -> Effect.DISPATCH;
            case INVESTIGATION, OPS_PLAN -> Effect.PREPARE;
            case MCP, EXTERNAL -> Effect.OUTBOUND;
            case SITE, HOSTS, CLUSTERS, MONITORING, SECURITY, TASKS, INSPECTIONS, AUDIT, KNOWLEDGE -> Effect.READ;
        };
        Reason reason = gate;
        if (reason == null) {
            // The human-turn facade supplies these reads independently of the execution target.
            boolean shared = sharedReads.isPresent() && (topic == Topic.SITE || topic == Topic.KNOWLEDGE);
            if (scope == Scope.REVIEW && !shared) reason = Reason.REVIEW;
            else if (effect == Effect.PREPARE) reason = scope == Scope.OPERATIONS || scope == Scope.INVESTIGATION
                    ? Reason.GLOBAL : Reason.BUILD_FORM;
            else if (effect == Effect.OUTBOUND) reason = Reason.EXTENSION;
            else if (effect == Effect.DISPATCH) reason = Reason.BUILD_HOST;
            else if (!shared && scope != Scope.NEW && scope != Scope.GLOBAL) reason = Reason.TARGET;
            else if (scope == Scope.GLOBAL && topic != Topic.SITE
                    && entry.names().stream().noneMatch(registered::contains)) reason = Reason.GLOBAL;
        }
        return new Group(topic.name(), effect, reason == null ? State.EXPECTED : State.CONDITIONAL, reason);
    }
}
