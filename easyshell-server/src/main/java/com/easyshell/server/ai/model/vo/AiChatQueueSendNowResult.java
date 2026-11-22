package com.easyshell.server.ai.model.vo;

/**
 * Result of POST /api/v1/ai/chat/queue/{id}/send-now.
 *
 * <p>MD-1 only emits DISPATCHED, QUEUED_AFTER_RUN and REJECTED. STEER/QUEUED are
 * reserved for the persistent-steer phase and stay in the frontend type for a
 * rolling deploy.</p>
 */
public record AiChatQueueSendNowResult(long id, String delivery, String action,
                                       String runId, String sessionId, String reason) {
    public static final String DISPATCHED = "DISPATCHED";
    public static final String QUEUED_AFTER_RUN = "QUEUED_AFTER_RUN";
    public static final String REJECTED = "REJECTED";

    public static AiChatQueueSendNowResult dispatched(long id, String runId, String sessionId) {
        return new AiChatQueueSendNowResult(id, "queue", DISPATCHED, runId, sessionId, null);
    }

    public static AiChatQueueSendNowResult queuedAfterRun(long id, String sessionId, String reason) {
        return new AiChatQueueSendNowResult(id, "queue", QUEUED_AFTER_RUN, null, sessionId, reason);
    }

    public static AiChatQueueSendNowResult rejected(long id, String reason) {
        return new AiChatQueueSendNowResult(id, "queue", REJECTED, null, null, reason);
    }
}
