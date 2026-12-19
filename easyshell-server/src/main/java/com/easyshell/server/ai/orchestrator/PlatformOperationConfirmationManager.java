package com.easyshell.server.ai.orchestrator;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Short-lived, exact-intent confirmation for non-shell platform mutations. */
@Component
public class PlatformOperationConfirmationManager {
    private static final Duration CONFIRMATION_TTL = Duration.ofMinutes(5);
    private com.easyshell.server.service.AuditLogService audit;
    private com.easyshell.server.security.LiteUserAccess users;

    public PlatformOperationConfirmationManager() { }
    public PlatformOperationConfirmationManager(com.easyshell.server.service.AuditLogService audit) { this.audit = audit; }
    @org.springframework.beans.factory.annotation.Autowired
    public void setAudit(com.easyshell.server.service.AuditLogService audit) { this.audit = audit; }
    @org.springframework.beans.factory.annotation.Autowired
    public void setUsers(com.easyshell.server.security.LiteUserAccess users) { this.users = users; }
    public enum Decision { APPROVED, DECLINED, EXPIRED, CANCELLED }

    public record Pending(String id, String sessionId, Long actorId, Map<String, Object> intent, Instant expiresAt,
                          CompletableFuture<Decision> decision) {
        // Only the manager can resolve the live decision.
        public CompletableFuture<Decision> decision() { return decision.copy(); }
    }

    private final java.util.concurrent.ConcurrentHashMap<String, Pending> pending = new java.util.concurrent.ConcurrentHashMap<>();

    public Pending register(String sessionId, Long actorId, Map<String, Object> intent) {
        return register(sessionId, actorId, intent, newDeadline());
    }

    Instant newDeadline() {
        return Instant.now().plus(CONFIRMATION_TTL);
    }

    Pending register(String sessionId, Long actorId, Map<String, Object> intent, Instant expiresAt) {
        if (sessionId == null || sessionId.isBlank() || actorId == null || actorId <= 0 || intent == null || intent.isEmpty())
            throw new IllegalArgumentException("A session, actor and exact intent are required");
        String id = UUID.randomUUID().toString();
        var result = new Pending(id, sessionId, actorId, Map.copyOf(intent), expiresAt, new CompletableFuture<>());
        pending.put(id, result);
        long delay = Math.max(0, Duration.between(Instant.now(), expiresAt).toNanos());
        if (delay == 0) finish(result, Decision.EXPIRED);
        else CompletableFuture.delayedExecutor(delay, TimeUnit.NANOSECONDS).execute(() -> {
            Pending live = pending.get(id);
            if (live != null) finish(live, Decision.EXPIRED);
        });
        return result;
    }

    public Pending find(String id, String sessionId, Long actorId) {
        Pending value = pending.get(id);
        return value != null && Instant.now().isBefore(value.expiresAt())
                && value.sessionId().equals(sessionId) && value.actorId().equals(actorId) ? value : null;
    }

    public boolean decide(String id, String sessionId, Long actorId, boolean accepted, String sourceIp) {
        Pending value = find(id, sessionId, actorId);
        if (value == null) return false;
        synchronized (value) {
            if (find(id, sessionId, actorId) != value) return false;
            if (users != null) users.requireActive(actorId);
            if (audit != null) audit.logSync(actorId, "USER", accepted ? "AI_PLATFORM_OPERATION_CONFIRM" : "AI_PLATFORM_OPERATION_REJECT",
                    "ai_platform_operation", id, String.valueOf(value.intent().get("action")), sourceIp, accepted ? "confirmed" : "rejected");
            return finish(value, accepted ? Decision.APPROVED : Decision.DECLINED);
        }
    }

    public void cancel(String id) {
        Pending value = pending.get(id);
        if (value != null) finish(value, Decision.CANCELLED);
    }

    private boolean finish(Pending value, Decision decision) {
        // Cancellation or expiry during the synchronous audit must prevent a late approval.
        if (!pending.remove(value.id(), value)) return false;
        Decision actual = Instant.now().isBefore(value.expiresAt()) ? decision : Decision.EXPIRED;
        value.decision.complete(actual);
        return actual == decision;
    }
}
