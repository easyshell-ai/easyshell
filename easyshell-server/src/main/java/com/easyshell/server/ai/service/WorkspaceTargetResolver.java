package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceQualification.ResourceState;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

/** Server-only capture using the existing resource qualification and exact revalidation chain.
 * ResourceScope is a read capability, never dispatch authority. No user/model scope is accepted. */
@Service
@RequiredArgsConstructor
public class WorkspaceTargetResolver {
    private final ResourceAgentService resources;
    private final LiteUserAccess users;
    private final AiSessionWorkspaceService workspaces;

    /** Prepared selection-aware interface. Consumers MUST enforce selection on every tool,
     * aggregate and delegate before switching from the legacy full-cluster capture method. */
    public record SelectedCapture(Long workspaceClusterId, String sessionId,
            com.easyshell.server.ai.tool.scope.ResourceSelection selection) {
        public SelectedCapture {
            Objects.requireNonNull(selection);
            if (workspaceClusterId == null || workspaceClusterId <= 0 || sessionId == null || sessionId.isBlank()
                    || !workspaceClusterId.toString().equals(selection.parentProof().resourceId())) {
                throw new IllegalArgumentException("Workspace selection identity mismatch");
            }
        }

        public boolean hasHosts() { return !selection.selectedHosts().isEmpty(); }
    }

    /** Strict subsets are accepted here without dropping the complete trusted parent proof. */
    public SelectedCapture captureSelection(AiChatSession session, List<String> explicitTargets,
                                             Long userId, String sourceIp) {
        Capture full = capture(session, null, userId, sourceIp);
        if (full == null) return null;
        var proof = ((AiToolContext.Resource) full.context().scope()).value();
        return new SelectedCapture(full.workspaceClusterId(), session.getId(),
                com.easyshell.server.ai.tool.scope.ResourceSelection.select(proof, explicitTargets));
    }

    public void revalidateSelection(AiChatSession currentSession, SelectedCapture capture) {
        var proof = capture.selection().parentProof();
        users.requireActive(proof.userId());
        workspaces.requireCompatible(currentSession, capture.workspaceClusterId(), proof.userId());
        if (!capture.sessionId().equals(currentSession.getId())) {
            throw new BusinessException(409, "Workspace selection session mismatch");
        }
        capture.selection().requireExactParent(resources.revalidateReadScope(proof));
    }

    /** Captures a cluster workspace or an explicit global host selection. Empty means no host access.
     * Engine integration must consume context through ScopedReadToolFactory.createBound; it must
     * never register global callbacks. Planning and delegation must inherit this exact context. */
    public record Capture(Long workspaceClusterId, AiToolContext context) {
        public Capture {
            if ((workspaceClusterId != null && workspaceClusterId <= 0) || context == null
                    || !com.easyshell.server.ai.tool.scope.ResourceScopes.isBound(context.scope())) {
                throw new IllegalArgumentException("Workspace resource context required");
            }
            if (context.scope() instanceof AiToolContext.Hosts) {
                if (workspaceClusterId != null) throw new IllegalArgumentException("Global selection workspace mismatch");
            } else {
                var scope = com.easyshell.server.ai.tool.scope.ResourceScopes.parentProof(context.scope());
                if (scope.resourceType() != ResourceType.CLUSTER || workspaceClusterId == null
                        || !workspaceClusterId.toString().equals(scope.resourceId())) {
                    throw new IllegalArgumentException("Workspace scope mismatch");
                }
            }
        }

        public boolean hasHosts() {
            return !com.easyshell.server.ai.tool.scope.ResourceScopes.selectedHosts(context.scope()).isEmpty();
        }
    }

    public Capture capture(AiChatSession session, List<String> explicitTargets, Long userId, String sourceIp) {
        users.requireActive(userId);
        if (session.getWorkspaceClusterId() == null) {
            if (explicitTargets == null) return null;
            var ids = new java.util.TreeSet<String>();
            for (String id : explicitTargets) {
                if (id == null || id.isBlank() || !ids.add(id))
                    throw new BusinessException(400, "Invalid or duplicate selected host");
            }
            var authentication = new UsernamePasswordAuthenticationToken(userId, null, List.of());
            var proofs = new java.util.ArrayList<ResourceScope>();
            for (String id : ids) {
                var identity = resources.resolveOrCreate(ResourceType.HOST, id, authentication, sourceIp);
                if (identity.qualification().resourceState() != ResourceState.ACTIVE || identity.scope().isEmpty())
                    throw new BusinessException(409, "Selected host scope unavailable");
                var proof = identity.scope().orElseThrow();
                if (!identity.id().equals(proof.resourceAgentId()) || !id.equals(proof.resourceId()))
                    throw new BusinessException(409, "Selected host identity mismatch");
                proofs.add(proof);
            }
            var capture = new Capture(null, new AiToolContext(userId, sourceIp, session.getId(),
                    new AiToolContext.Hosts(new com.easyshell.server.ai.tool.scope.HostSelection(proofs))));
            revalidate(session, capture);
            return capture;
        }
        var workspace = session.getWorkspaceClusterId();
        // The authenticated principal comes exclusively from the established server actor.
        var authentication = new UsernamePasswordAuthenticationToken(userId, null, List.of());
        var identity = resources.resolveOrCreate(ResourceType.CLUSTER, workspace.toString(), authentication, sourceIp);
        if (identity.qualification().resourceState() != ResourceState.ACTIVE || identity.scope().isEmpty()) {
            throw new BusinessException(409, "Workspace target scope unavailable");
        }
        ResourceScope scope = identity.scope().orElseThrow();
        if (!identity.id().equals(scope.resourceAgentId()) || !Objects.equals(userId, scope.userId())
                || !Objects.equals(sourceIp, scope.sourceIp())) {
            throw new BusinessException(409, "Workspace target identity mismatch");
        }
        AiToolContext.Scope selectedScope = explicitTargets == null ? new AiToolContext.Resource(scope)
                : new AiToolContext.Selected(com.easyshell.server.ai.tool.scope.ResourceSelection.select(scope, explicitTargets));
        var capture = new Capture(workspace, new AiToolContext(userId, sourceIp, session.getId(), selectedScope));
        revalidate(session, capture);
        return capture;
    }

    /** Reuse the captured scope for this run; membership/generation changes fail rather than expand. */
    public void revalidate(AiChatSession currentSession, Capture capture) {
        revalidate(currentSession, capture, resources::revalidateReadScope);
    }

    public void revalidateInCurrentTransaction(AiChatSession currentSession, Capture capture) {
        revalidate(currentSession, capture, resources::requireExactReadScopeInCurrentTransaction);
    }

    private void revalidate(AiChatSession currentSession, Capture capture,
                            java.util.function.UnaryOperator<ResourceScope> check) {
        var context = capture.context();
        users.requireActive(context.userId());
        if (!Objects.equals(currentSession.getWorkspaceClusterId(), capture.workspaceClusterId())) {
            throw new BusinessException(409, "Workspace target scope changed");
        }
        workspaces.requireCompatible(currentSession, capture.workspaceClusterId(), context.userId());
        if (!context.sessionId().equals(currentSession.getId())) {
            throw new BusinessException(409, "Workspace target session mismatch");
        }
        for (var frozen : com.easyshell.server.ai.tool.scope.ResourceScopes.parentProofs(context.scope())) {
            if (!frozen.equals(check.apply(frozen))) {
                throw new BusinessException(409, "Workspace target scope changed");
            }
        }
    }
}
