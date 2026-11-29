package com.easyshell.server.ai.service;

/**
 * Published after a turn transition has committed. Projections (workspace status, host
 * security scans, notifications) consume this event instead of inferring business state
 * from a raw run flag.
 */
public record ChatTurnChangedEvent(String turnId, String sessionId, String status,
                                   String activeRunId, String approvalTaskId,
                                   String questionId, String lastError) {
    public static ChatTurnChangedEvent of(ChatTurnService.Turn turn) {
        if (turn == null) return null;
        return new ChatTurnChangedEvent(turn.id(), turn.sessionId(), turn.status(),
                turn.activeRunId(), turn.approvalTaskId(), turn.questionId(), turn.lastError());
    }
}
