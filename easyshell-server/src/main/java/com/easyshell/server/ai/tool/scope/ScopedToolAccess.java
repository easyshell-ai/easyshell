package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Validates read capability only. This is neither an ACL nor dispatch authority. */
public final class ScopedToolAccess {
    private final LiteUserAccess users;
    private final ScopeRevalidator revalidator;

    public ScopedToolAccess(LiteUserAccess users, ScopeRevalidator revalidator) {
        this.users = Objects.requireNonNull(users);
        this.revalidator = Objects.requireNonNull(revalidator);
    }

    public ResourceScope requireReadable(AiToolContext context) {
        ResourceScope expected = requireResource(context);
        requireBoundReadable(context);
        return expected;
    }

    public void requireBoundReadable(AiToolContext context) {
        if (context == null || !ResourceScopes.isBound(context.scope())) {
            throw new BusinessException(403, "Bound resource context required");
        }
        try { users.requireActive(context.userId()); }
        catch (RuntimeException failure) { throw new BusinessException(403, "Resource read scope unavailable"); }
        for (var proof : ResourceScopes.parentProofs(context.scope())) {
            requireExact(context, proof);
        }
    }

    private void requireExact(AiToolContext context, ResourceScope expected) {
        validateResource(context, expected);
        ResourceScope actual;
        try {
            actual = revalidator.revalidateReadScope(expected);
        } catch (RuntimeException failure) {
            // This callback boundary must not expose database or provider diagnostics.
            throw new BusinessException(403, "Resource read scope unavailable");
        }
        // Never adopt a newly resolved scope: additions, removals and generation changes all fail.
        if (!expected.equals(actual)) {
            throw new BusinessException(409, "Resource scope changed");
        }
    }

    public ResourceScope requireResource(AiToolContext context) {
        if (context == null || !ResourceScopes.isBound(context.scope())) {
            throw new BusinessException(403, "Bound resource context required");
        }
        ResourceScope scope = ResourceScopes.parentProof(context.scope());
        validateResource(context, scope);
        return scope;
    }

    private void validateResource(AiToolContext context, ResourceScope scope) {
        if (!context.userId().equals(scope.userId())
                || !Objects.equals(context.sourceIp(), scope.sourceIp())
                || scope.resourceAgentId().isBlank() || scope.resourceId().isBlank()) {
            throw new BusinessException(403, "Invalid resource context");
        }
        List<ResourceScope.HostTarget> hosts = scope.hosts();
        if (new HashSet<>(hosts.stream().map(ResourceScope.HostTarget::hostId).toList()).size() != hosts.size()) {
            throw new BusinessException(403, "Ambiguous host generation");
        }
        if (scope.resourceType() == ResourceType.HOST) {
            if (scope.membershipRevision() != 0 || scope.resourceGeneration() <= 0 || hosts.size() != 1
                    || !hosts.get(0).hostId().equals(scope.resourceId())
                    || hosts.get(0).generation() != scope.resourceGeneration()) {
                throw new BusinessException(403, "Invalid host scope");
            }
        } else if (scope.membershipRevision() <= 0 || scope.resourceGeneration() != 0
                || !canonicalClusterId(scope.resourceId())) {
            throw new BusinessException(403, "Invalid cluster scope");
        }
    }

    public <T> T readBound(AiToolContext context, java.util.function.Supplier<T> query) {
        requireBoundReadable(context);
        T result;
        try { result = query.get(); }
        catch (BusinessException denied) { throw denied; }
        catch (RuntimeException failure) { throw new BusinessException(409, "Resource read unavailable"); }
        requireBoundReadable(context);
        return result;
    }

    public void requireHost(ResourceScope scope, String hostId) {
        if (hostId == null || scope.hosts().stream().noneMatch(host -> host.hostId().equals(hostId))) {
            throw new BusinessException(403, "Host outside resource scope");
        }
    }

    public void requireCluster(ResourceScope scope, Long clusterId) {
        if (scope.resourceType() != ResourceType.CLUSTER || clusterId == null
                || !scope.resourceId().equals(clusterId.toString())) {
            throw new BusinessException(403, "Cluster outside resource scope");
        }
    }

    /** Recheck before releasing output as well as before data access. No snapshot/locking claim. */
    public <T> T read(AiToolContext context, Function<ResourceScope, T> query) {
        ResourceScope scope = requireReadable(context);
        T result;
        try {
            result = query.apply(scope);
        } catch (BusinessException denied) {
            throw denied;
        } catch (RuntimeException failure) {
            // Repository/serializer diagnostics may contain values; never return them to a model.
            throw new BusinessException(409, "Resource read unavailable");
        }
        requireReadable(context);
        return result;
    }

    private boolean canonicalClusterId(String value) {
        try {
            long id = Long.parseLong(value);
            return id > 0 && Long.toString(id).equals(value);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }
}
