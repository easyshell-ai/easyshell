package com.easyshell.server.ai.service;

/**
 * Published after a chat run's terminal finalizer (assistant message, audit and title work)
 * has completed. It is never published from a transaction; consumers may schedule work
 * without ever calling back into {@link AiChatRuns}.
 *
 * <p>{@code WAITING_INPUT} runs end their execution but must not wake the queue: the next
 * queued message may only be sent after the answer resumes and that run finishes.</p>
 */
public record ChatRunEndedEvent(String sessionId, String runId, String status,
                                boolean stoppedByUser, boolean waitingInput, boolean draftReceipt) {
    public ChatRunEndedEvent(String sessionId, String runId, String status, boolean stoppedByUser, boolean waitingInput) {
        this(sessionId, runId, status, stoppedByUser, waitingInput, false);
    }
}
