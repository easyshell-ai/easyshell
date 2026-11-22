package com.easyshell.server.ai.model.vo;

/**
 * Result of POST /api/v1/ai/chat/queue/{id}/send-now.
 *
 * <p>Actions: {@code STEER} (row became a steer), {@code DISPATCHED} (a run was started
 * synchronously or the server dispatcher was woken), {@code QUEUED_AFTER_RUN} (row stays
 * queued until the current answer ends), {@code QUEUED} (row stays queued) and
 * {@code REJECTED} (409; nothing changed).</p>
 */
public record AiChatQueueSendNowResult(long id, String delivery, String action,
                                       String runId, String sessionId, String reason) {
    public static final String STEER = "STEER";
    public static final String DISPATCHED = "DISPATCHED";
    public static final String QUEUED = "QUEUED";
    public static final String QUEUED_AFTER_RUN = "QUEUED_AFTER_RUN";
    public static final String REJECTED = "REJECTED";

    public static AiChatQueueSendNowResult steer(long id, String sessionId) {
        return new AiChatQueueSendNowResult(id, "steer", STEER, null, sessionId, null);
    }

    public static AiChatQueueSendNowResult dispatched(long id, String runId, String sessionId) {
        return new AiChatQueueSendNowResult(id, "queue", DISPATCHED, runId, sessionId, null);
    }

    public static AiChatQueueSendNowResult queued(long id, String sessionId, String reason) {
        return new AiChatQueueSendNowResult(id, "queue", QUEUED, null, sessionId, reason);
    }

    public static AiChatQueueSendNowResult queuedAfterRun(long id, String sessionId, String reason) {
        return new AiChatQueueSendNowResult(id, "queue", QUEUED_AFTER_RUN, null, sessionId, reason);
    }

    public static AiChatQueueSendNowResult rejected(long id, String reason) {
        return rejected(id, "queue", reason);
    }

    public static AiChatQueueSendNowResult rejected(long id, String delivery, String reason) {
        return new AiChatQueueSendNowResult(id, delivery, REJECTED, null, null, reason);
    }
}
