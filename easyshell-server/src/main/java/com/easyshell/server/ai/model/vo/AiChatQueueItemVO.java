package com.easyshell.server.ai.model.vo;

/** A queued follow-up as seen by its owner; request internals stay server-side. */
public record AiChatQueueItemVO(long id, String sessionId, String message, String state,
                                String delivery, int attempts, String lastError, String createdAt) {
    /** Legacy shape; rows without an explicit delivery are queue rows. */
    public AiChatQueueItemVO(long id, String sessionId, String message, String state,
                             int attempts, String lastError, String createdAt) {
        this(id, sessionId, message, state, "queue", attempts, lastError, createdAt);
    }
}
