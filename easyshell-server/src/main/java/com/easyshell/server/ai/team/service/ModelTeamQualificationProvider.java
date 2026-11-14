package com.easyshell.server.ai.team.service;

/** Runtime-owned read-only check of the central policy and controlled session/topic qualification. */
public interface ModelTeamQualificationProvider {
    Qualification qualify(String sessionId, long actualUserId);

    record Qualification(boolean conversationAvailable, String reason) {}
}
