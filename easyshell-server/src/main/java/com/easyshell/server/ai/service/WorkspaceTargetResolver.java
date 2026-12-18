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
            var requested = List.copyOf(ids);
            List<ResourceScope> proofs = ids.isEmpty() ? List.of() : resources.resolveHosts(requested, authentication, sourceIp);
            if (!requested.equals(proofs.stream().map(ResourceScope::resourceId).toList())) {
                throw new BusinessException(409, "Selected host identity mismatch");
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
        revalidate(currentSession, capture, resources::revalidateReadScopes);
    }

    public void revalidateInCurrentTransaction(AiChatSession currentSession, Capture capture) {
        revalidate(currentSession, capture, resources::requireExactReadScopesInCurrentTransaction);
    }

    private void revalidate(AiChatSession currentSession, Capture capture,
                            java.util.function.UnaryOperator<List<ResourceScope>> check) {
        var context = capture.context();
        users.requireActive(context.userId());
        if (!Objects.equals(currentSession.getWorkspaceClusterId(), capture.workspaceClusterId())) {
            throw new BusinessException(409, "Workspace target scope changed");
        }
        workspaces.requireCompatible(currentSession, capture.workspaceClusterId(), context.userId());
        if (!context.sessionId().equals(currentSession.getId())) {
            throw new BusinessException(409, "Workspace target session mismatch");
        }
        var frozen = com.easyshell.server.ai.tool.scope.ResourceScopes.parentProofs(context.scope());
        if (frozen.isEmpty()) return;
        var current = check.apply(frozen);
        if (context.scope() instanceof AiToolContext.Selected selected && current != null && current.size() == 1) {
            selected.value().requireExactParent(current.get(0));
        } else if (!frozen.equals(current)) {
            throw new BusinessException(409, "Workspace target scope changed");
        }
    }
}
