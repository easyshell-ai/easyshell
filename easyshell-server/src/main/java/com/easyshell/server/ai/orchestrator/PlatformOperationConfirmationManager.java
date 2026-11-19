package com.easyshell.server.ai.orchestrator;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Short-lived, exact-intent confirmation for non-shell platform mutations. */
@Component
public class PlatformOperationConfirmationManager {
    private com.easyshell.server.service.AuditLogService audit;
    private com.easyshell.server.security.LiteUserAccess users;

    public PlatformOperationConfirmationManager() { }
    public PlatformOperationConfirmationManager(com.easyshell.server.service.AuditLogService audit) { this.audit = audit; }
    @org.springframework.beans.factory.annotation.Autowired
    public void setAudit(com.easyshell.server.service.AuditLogService audit) { this.audit = audit; }
    @org.springframework.beans.factory.annotation.Autowired
    public void setUsers(com.easyshell.server.security.LiteUserAccess users) { this.users = users; }
    public record Pending(String id, String sessionId, Long actorId, Map<String, Object> intent,
                          CompletableFuture<Boolean> decision) {}

    private final java.util.concurrent.ConcurrentHashMap<String, Pending> pending = new java.util.concurrent.ConcurrentHashMap<>();

    public Pending register(String sessionId, Long actorId, Map<String, Object> intent) {
        if (sessionId == null || sessionId.isBlank() || actorId == null || actorId <= 0 || intent == null || intent.isEmpty())
            throw new IllegalArgumentException("A session, actor and exact intent are required");
        String id = UUID.randomUUID().toString();
        var result = new Pending(id, sessionId, actorId, Map.copyOf(intent), new CompletableFuture<>());
        pending.put(id, result);
        CompletableFuture.delayedExecutor(5, java.util.concurrent.TimeUnit.MINUTES).execute(() -> cancel(id));
        return result;
    }

    public Pending find(String id, String sessionId, Long actorId) {
        Pending value = pending.get(id);
        return value != null && !value.decision().isDone() && value.sessionId().equals(sessionId) && value.actorId().equals(actorId) ? value : null;
    }

    public boolean decide(String id, String sessionId, Long actorId, boolean accepted, String sourceIp) {
        Pending value = find(id, sessionId, actorId);
        if (value == null) return false;
        if (value.decision().isDone()) return false;
        synchronized (value) {
            if (value.decision().isDone()) return false;
            if (users != null) users.requireActive(actorId);
            if (audit != null) audit.logSync(actorId, "USER", accepted ? "AI_PLATFORM_OPERATION_CONFIRM" : "AI_PLATFORM_OPERATION_REJECT",
                    "ai_platform_operation", id, String.valueOf(value.intent().get("action")), sourceIp, accepted ? "confirmed" : "rejected");
            if (!value.decision().complete(accepted)) return false;
            pending.remove(id, value);
        }
        return true;
    }

    public void cancel(String id) {
        Pending value = pending.remove(id);
        if (value != null) {
            synchronized (value) { value.decision().complete(false); }
        }
    }
}
