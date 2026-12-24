package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.evidence.IncidentReviews;
import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.extension.SkillChatTool;
import com.easyshell.server.ai.extension.SkillReferences;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.knowledge.external.ConnectorService;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.ops.AiOpsToolCatalog;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceScope.HostTarget;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ResourceSelection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.HostAclService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/** Historical bindings identify what to check; only current local policy can authorize disclosure. */
@Component
@RequiredArgsConstructor
class RequestAudience {
    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;
    private final ResourceAgentService resources;
    private final AiOpsToolCatalog operations;
    private final IncidentReviews reviews;
    private final HostAclService hosts;
    private final ConnectorService connectors;
    private final ExtensionService extensions;
    private final McpChatTools mcp;
    private final SkillScriptTools scripts;
    private final RequestAttemptStore attempts;

    // Resource qualification requires a fresh READ COMMITTED view and takes ordered ledger locks.
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    void authorize(RequestAttemptStore.Row row, int step, long actor, String ip, RequestEvidence.Snapshot snapshot) {
        attempts.requireCurrent(row, actor, step);
        requireCurrent(row.sessionId(), actor, ip, snapshot);
    }

    void requireCurrent(String session, long actor, String ip, RequestEvidence.Snapshot snapshot) {
        try {
            var audience = snapshot.audience();
            require(!audience.delegated() && snapshot.inputs().stream()
                    .noneMatch(input -> input.kind() == RequestEvidence.Kind.DELEGATION));
            var root = sessions.requireReadable(session, actor);
            require(session.equals(root.getId()) && root.getParentSessionId() == null && root.getArchivedAt() == null);
            var links = audience.links().requireCurrent(jdbc, session);
            var context = new AiToolContext(actor, ip, session, scope(root, actor, ip, audience), snapshot.mode(), links);
            requireBusiness(root, context);
            requireSources(context, snapshot);
        } catch (RuntimeException unavailable) {
            throw BusinessException.coded(403, "CHAT_REQUEST_UNAVAILABLE");
        }
    }

    private AiToolContext.Scope scope(AiChatSession root, long actor, String ip, RequestEvidence.Audience audience) {
        var proofs = audience.resources();
        var selected = audience.hosts();
        if (root.getResourceAgentId() != null) {
            require(root.getWorkspaceClusterId() == null && proofs.size() == 1);
            var p = proofs.get(0);
            require(root.getResourceAgentId().equals(p.agent()));
            var frozen = new ResourceScope(p.agent(), ResourceType.valueOf(p.type()), p.id(), p.generation(),
                    actor, ip, selected, p.membership());
            require(selected.equals(frozen.hosts())
                    && frozen.equals(resources.requireConversationScopeInCurrentTransaction(frozen)));
            return new AiToolContext.Resource(frozen);
        }
        if (root.getWorkspaceClusterId() != null) {
            require(proofs.size() == 1);
            var p = proofs.get(0);
            require(root.getWorkspaceClusterId().toString().equals(p.id()) && ResourceType.CLUSTER.name().equals(p.type()));
            // Workspace selections can be a strict subset. Never replace them with all current members.
            var parent = resources.resolveCurrentReadScopeInCurrentTransaction(p.agent(), actor, ip);
            require(p.agent().equals(parent.resourceAgentId()) && p.id().equals(parent.resourceId())
                    && p.generation() == parent.resourceGeneration() && p.membership() == parent.membershipRevision());
            return new AiToolContext.Selected(new ResourceSelection(parent, selected));
        }
        if (proofs.isEmpty()) {
            require(selected.isEmpty());
            return new AiToolContext.Global();
        }
        var selection = new HostSelection(proofs.stream().map(p -> new ResourceScope(p.agent(),
                ResourceType.valueOf(p.type()), p.id(), p.generation(), actor, ip,
                List.of(new HostTarget(p.id(), p.generation())), p.membership())).toList());
        require(selected.equals(selection.selectedHosts()) && selection.proofs().equals(
                resources.requireExactReadScopesInCurrentTransaction(selection.proofs())));
        return new AiToolContext.Hosts(selection);
    }

    private void requireBusiness(AiChatSession root, AiToolContext context) {
        var links = context.links();
        if (ChatSessionLinks.NONE.equals(links)) return;
        var actor = context.userId();
        require(actor.equals(root.getUserId()) && root.getResourceAgentId() == null && root.getWorkspaceClusterId() == null);
        var start = links.operations();
        if (start != null) {
            require(start.actorId() == actor && start.firstRunId() != null && !start.firstRunId().isBlank()
                    && start.origin().validFor(actor, start.incidentId()));
            if (start.incidentId() != null) {
                var incident = operations.incidents().findBySession(context.sessionId()).orElseThrow();
                require(incident.active() && context.sessionId().equals(incident.sessionId()) && incident.actorId() == actor
                        && incident.planId() == start.planId() && incident.incidentId() == start.incidentId());
            }
            String read = links.configuration() ? "describeOpsPlan" : "readOpsIncident";
            require(Arrays.stream(operations.nativeTools().catalog(context))
                    .anyMatch(tool -> !(tool instanceof CapabilityRegistry.Denial)
                            && read.equals(tool.getToolDefinition().name())));
        } else if (links.reviewRef() != null) {
            require(context.executionMode() == ChatExecutionMode.PLAN && links.reviewRef().equals(root.getReviewIncidentRef()));
            reviews.revalidate(root, actor, links.reviewRef(), true);
        } else if (links.investigation()) {
            require(links.scan() != null && links.scan().actorId() == actor);
            var targets = jdbc.query("SELECT agent_id,generation FROM host_security_scan_target WHERE scan_id=?",
                    (rs, n) -> new HostTarget(rs.getString(1), rs.getLong(2)), links.scan().scanId());
            require(!targets.isEmpty() && hosts.matchesGenerations(actor, targets.stream()
                    .collect(Collectors.toMap(HostTarget::hostId, HostTarget::generation))));
        } else {
            var ref = links.generation();
            require(ref.actorId() == actor && context.executionMode() == ChatExecutionMode.BUILD
                    && jdbc.queryForList("SELECT agent_id FROM host_security_finding WHERE id=? AND generation=?",
                    String.class, ref.findingId(), ref.generation()).equals(List.of(ref.agentId()))
                    && hosts.isActiveGeneration(actor, ref.agentId(), ref.generation()));
        }
    }

    private void requireSources(AiToolContext context, RequestEvidence.Snapshot snapshot) {
        var audience = snapshot.audience();
        var actor = context.userId();
        if (audience.connector() != null) require(connectors.current(actor, audience.connector()));
        if (audience.knowledge() != null) {
            require(!audience.knowledge().isBlank() && jdbc.queryForList(
                    "SELECT id FROM ai_knowledge_base WHERE id=? AND enabled=TRUE", String.class, audience.knowledge())
                    .equals(List.of(audience.knowledge())));
        }
        if (audience.skill() == null) {
            require(audience.skillRevision() == null && audience.skillPath() == null
                    && snapshot.inputs().stream().noneMatch(input -> input.kind() == RequestEvidence.Kind.SKILL));
        } else {
            var selection = new SkillReferences.Selection(actor, context.sessionId(), audience.skill(),
                    audience.skillPath(), audience.skillRevision());
            require(context.executionMode() == ChatExecutionMode.BUILD && context.scope() instanceof AiToolContext.Global
                    && !selection.id().isBlank() && (selection.path() == null || !selection.path().isBlank())
                    && selection.revision() > 0 && selection.current(extensions, context));
        }
        requireOffers(context, snapshot);
    }

    private void requireOffers(AiToolContext context, RequestEvidence.Snapshot snapshot) {
        var audience = snapshot.audience();
        boolean checkMcp = audience.mcp() != null;
        boolean checkSkills = false;
        boolean checkScripts = false;
        for (var tool : snapshot.tools()) {
            var id = tool.identity();
            require((id.origin() == Origin.MCP) == (tool.connectionId() != null)
                    && (id.origin() == Origin.MCP) == id.capabilityKey().startsWith("mcpLookup_")
                    && (id.origin() == Origin.DOCUMENT_SKILL) == id.capabilityKey().equals("loadDocumentSkill")
                    && (id.origin() == Origin.SKILL_SCRIPT) == SkillScriptTools.NAME.equals(id.capabilityKey()));
            switch (id.origin()) {
                case MCP -> checkMcp = true;
                case DOCUMENT_SKILL -> checkSkills = true;
                case SKILL_SCRIPT -> checkScripts = true;
                case EXTERNAL_KNOWLEDGE -> require(audience.connector() != null
                        && RequestEvidence.digest(audience.connector()).equals(id.revision()));
                case KNOWLEDGE, LOCAL_KNOWLEDGE -> require(id.revision().isEmpty()
                        || audience.knowledge() != null && RequestEvidence.digest(audience.knowledge()).equals(id.revision()));
                default -> { }
            }
        }
        if (!checkMcp && !checkSkills && !checkScripts) return;
        require(context.scope() instanceof AiToolContext.Global && ChatSessionLinks.NONE.equals(context.links()));
        // Rebuild only local contracts, including PLAN denials. No lookup, approval or skill load runs here.
        var catalog = new CapabilityRegistry(context.executionMode(), CapabilityRegistry.ScopeKind.GLOBAL, true);
        if (checkMcp) {
            var grants = mcp.catalog(context, audience.mcp());
            require(grants.length > 0 && (audience.mcp() == null || !audience.mcp().isBlank()
                    && Arrays.stream(grants).allMatch(grant -> audience.mcp().equals(grant.connectionId()))));
            catalog.registerSource(Origin.MCP, audience.mcp(), grants);
        }
        if (checkSkills && audience.skill() != null) {
            var selected = new SkillReferences.Selection(context.userId(), context.sessionId(), audience.skill(),
                    audience.skillPath(), audience.skillRevision());
            catalog.register(Origin.DOCUMENT_SKILL, SkillChatTool.selected(extensions, context, selected, new SkillReferences()));
        } else if (checkSkills || checkScripts) {
            require(audience.skill() == null && audience.connector() == null && audience.mcp() == null
                    && audience.knowledge() == null);
            var skills = extensions.publishedSkills(context.userId(), context.sessionId());
            require(!skills.isEmpty());
            if (checkSkills) catalog.register(Origin.DOCUMENT_SKILL, new SkillChatTool(extensions, context, skills));
            if (checkScripts) {
                var script = scripts.callback(context, skills);
                require(script != null);
                catalog.register(Origin.SKILL_SCRIPT, script);
            }
        }
        var current = catalog.entries().stream().collect(Collectors.toMap(CapabilityRegistry.Entry::identity, entry -> entry));
        for (var tool : snapshot.tools()) {
            var origin = tool.identity().origin();
            if (origin == Origin.MCP || origin == Origin.DOCUMENT_SKILL || origin == Origin.SKILL_SCRIPT) {
                var entry = current.get(tool.identity());
                require(entry != null && Objects.equals(entry.connectionId(), tool.connectionId()));
            }
        }
    }

    private static void require(boolean authorized) {
        if (!authorized) throw new IllegalArgumentException();
    }
}
