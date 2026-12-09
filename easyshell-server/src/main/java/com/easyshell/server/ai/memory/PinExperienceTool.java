package com.easyshell.server.ai.memory;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.regex.Pattern;

/** Offered only on a top-level turn whose actual user text asks to remember something. */
public final class PinExperienceTool {
    private static final Pattern EXPLICIT_REQUEST = Pattern.compile(
            "(?iu)^\\s*(?:(?:请|麻烦|可以|能不能|能否|帮我|给我)\\s*)*(?:"
            + "固定(?:一下)?(?:(?:这条|这个|本次)?经验|这(?:条|个)(?:下来)?(?=\\s*(?:$|[，。！？：,.!?:])))"
            + "|记住(?!了|吗)"
            + "|(?:把|将).{1,100}?(?:经验|教训|做法|规则|结论|要点).{0,20}?(?:固定|记住)"
            + "|(?:把|将).{1,120}?(?:固定为|保存为|记为|记录为)经验"
            + "|(?:(?:could|can|would)\\s+you\\s+)?(?:please\\s+)?(?:remember\\b"
            + "|pin\\s+(?:(?:this|that|the|my)\\s+(?:lesson|experience|note|memory)\\b|(?:this|that)(?=\\s*(?:$|[,.!?:])))"
            + "|save\\s+(?:this|that|the).{0,100}?\\bas\\s+(?:a\\s+)?(?:lesson|experience|memory)\\b))");

    private final PinnedExperienceService memories;
    private final Long userId;
    private final String sessionId;

    public PinExperienceTool(PinnedExperienceService memories, Long userId, String sessionId) {
        this.memories = memories;
        this.userId = userId;
        this.sessionId = sessionId;
    }

    public static boolean requested(String userMessage) {
        return userMessage != null && EXPLICIT_REQUEST.matcher(userMessage).find();
    }

    @Tool(description = """
            Pin reusable knowledge privately for the current user, only when this turn's user explicitly asks to pin or
            remember it. Save the user's requested facts or a concise lesson from this conversation. If the reference is
            unclear, ask what to pin. Exclude secrets, credentials, raw output and unrelated details. Use the user's language.
            A successful result means the item appears at Knowledge > Experience and can be recalled without embeddings.
            """)
    public String pinExperience(@ToolParam(description = "Standalone private lesson or fact to remember, at most 1600 characters")
                                String content) {
        var item = memories.capture(userId, sessionId, content);
        return "Pinned private experience #" + item.getId() + " in Knowledge > Experience.";
    }
}
