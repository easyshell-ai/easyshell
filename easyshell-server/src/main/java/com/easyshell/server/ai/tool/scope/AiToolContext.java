package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;

import java.util.Objects;

/** Internal, server-created context. Never bind this type from HTTP or model arguments. */
public record AiToolContext(Long userId, String sourceIp, String sessionId, Scope scope) {
    public AiToolContext {
        if (userId == null || userId <= 0 || sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("Complete user and session identity required");
        }
        Objects.requireNonNull(scope, "Explicit tool scope required");
        if (scope instanceof Resource resource
                && (!userId.equals(resource.value().userId())
                || !Objects.equals(sourceIp, resource.value().sourceIp()))) {
            throw new IllegalArgumentException("Tool actor does not match resource scope");
        }
    }

    public sealed interface Scope permits Global, Resource { }

    public record Global() implements Scope { }

    public record Resource(ResourceScope value) implements Scope {
        public Resource {
            Objects.requireNonNull(value, "Resource scope required");
        }
    }
}
