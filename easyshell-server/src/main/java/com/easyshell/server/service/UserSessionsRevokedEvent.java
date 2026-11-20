package com.easyshell.server.service;

/**
 * Published inside the account mutation transaction after the session generation changes.
 * WebSocket handlers close that user's live connections after commit; the periodic
 * revalidation remains as a fallback for multi-instance or lost events.
 */
public record UserSessionsRevokedEvent(Long userId) {
    public UserSessionsRevokedEvent {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("userId is required");
        }
    }
}
