package com.easyshell.server.ai.memory;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;


public final class PinExperienceTool {
    private final PinnedExperienceService memories;
    private final Long userId;
    private final String sessionId;

    public PinExperienceTool(PinnedExperienceService memories, Long userId, String sessionId) {
        this.memories = memories;
        this.userId = userId;
        this.sessionId = sessionId;
    }

    @Tool(description = """
            Pin reusable knowledge privately for the current user, only when this turn's user explicitly asks to pin or
            remember it. Save the user's requested facts or a concise lesson from this conversation. If the reference is
            unclear, ask what to pin. Exclude secrets, credentials, raw output and unrelated details. Use the user's language.
            A successful result means the item appears privately at Knowledge > Experience.
            """)
    public String pinExperience(@ToolParam(description = "Standalone private lesson or fact to remember, at most 1600 characters")
                                String content) {
        var item = memories.capture(userId, sessionId, content);
        return "Pinned private experience #" + item.getId() + " in Knowledge > Experience.";
    }
}
