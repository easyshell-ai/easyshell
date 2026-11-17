package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;

import java.util.Objects;

/** Internal, server-created context. Never bind this type from HTTP or model arguments. */
public record AiToolContext(Long userId, String sourceIp, String sessionId, Scope scope,
                            com.easyshell.server.ai.context.ChatExecutionMode executionMode) {
    public AiToolContext(Long userId, String sourceIp, String sessionId, Scope scope) {
        this(userId, sourceIp, sessionId, scope, com.easyshell.server.ai.context.ChatExecutionMode.BUILD);
    }

    public AiToolContext withExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode mode) {
        Objects.requireNonNull(mode, "Explicit execution mode required");
        if (executionMode == mode) return this;
        return new AiToolContext(userId, sourceIp, sessionId, scope, executionMode.inherit(mode));
    }

    public AiToolContext {
        Objects.requireNonNull(executionMode, "Explicit execution mode required");
        if (userId == null || userId <= 0 || sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("Complete user and session identity required");
        }
        Objects.requireNonNull(scope, "Explicit tool scope required");
        if (scope instanceof Hosts hosts && hosts.value().proofs().stream().anyMatch(proof ->
                !userId.equals(proof.userId()) || !Objects.equals(sourceIp, proof.sourceIp()))) {
            throw new IllegalArgumentException("Tool actor does not match host proofs");
        }
        if (scope instanceof Selected selected
                && (!userId.equals(selected.value().parentProof().userId())
                || !Objects.equals(sourceIp, selected.value().parentProof().sourceIp()))) {
            throw new IllegalArgumentException("Tool actor does not match selection proof");
        }
        if (scope instanceof Resource resource
                && (!userId.equals(resource.value().userId())
                || !Objects.equals(sourceIp, resource.value().sourceIp()))) {
            throw new IllegalArgumentException("Tool actor does not match resource scope");
        }
    }

    public sealed interface Scope permits Global, Resource, Selected, Hosts { }

    public record Hosts(HostSelection value) implements Scope {
        public Hosts { Objects.requireNonNull(value, "Host selection required"); }
    }

    public record Selected(ResourceSelection value) implements Scope {
        public Selected { Objects.requireNonNull(value, "Resource selection required"); }
    }

    public record Global() implements Scope { }

    public record Resource(ResourceScope value) implements Scope {
        public Resource {
            Objects.requireNonNull(value, "Resource scope required");
        }
    }
}
