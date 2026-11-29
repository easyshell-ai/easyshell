package com.easyshell.server.ai.context;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Single-server ownership, transferable across reactor threads; never a thread-bound lock. */
@Component
public final class SessionMutationLease {
    private final ConcurrentHashMap<String, Token> owners = new ConcurrentHashMap<>();

    public Token acquire(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) throw new BusinessException(400, "Session id required");
        Token token = new Token(sessionId);
        if (owners.putIfAbsent(sessionId, token) != null) {
            throw new BusinessException(409, "Session already has an active operation");
        }
        return token;
    }

    public boolean isHeld(String sessionId) { return owners.containsKey(sessionId); }

    /** Reserve once during prepare, release on persistence/audit finalization, not SSE termination. */
    public Token reserveUntilFinalized(String sessionId, java.util.concurrent.CompletionStage<?> finalized) {
        java.util.Objects.requireNonNull(finalized, "Finalization signal required");
        Token token = acquire(sessionId);
        finalized.whenComplete((result, error) -> token.close());
        return token;
    }

    public final class Token implements AutoCloseable {
        private final String sessionId;
        private final AtomicBoolean closed = new AtomicBoolean();
        private Token(String sessionId) { this.sessionId = sessionId; }
        @Override public void close() {
            if (closed.compareAndSet(false, true)) owners.remove(sessionId, this);
        }
    }
}
