package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PinnedExperienceService {
    private final JdbcTemplate jdbc;
    private final AiSessionSummaryRepository summaries;
    private final LiteUserAccess users;
    private final AgenticConfigService config;
    private final SensitiveDataFilter sensitive;

    public boolean enabled() {
        return config.getBoolean("ai.memory.enabled", true);
    }

    public AiSessionSummary capture(Long userId, String conversationId, String content) {
        users.requireActive(userId);
        requireEnabled();
        String text = sensitive.filter(content == null ? "" : content.strip());
        if (text.isBlank() || text.length() > 1600) {
            throw new BusinessException(400, "Pinned experience must contain 1–1600 characters");
        }
        String key = "pin_" + UUID.nameUUIDFromBytes(
                (userId + "\n" + conversationId + "\n" + text).getBytes(StandardCharsets.UTF_8));
        try {
            int added = jdbc.update("""
                    INSERT INTO ai_session_summary(session_id,user_id,summary,outcome,pinned_at,origin_session_id,created_at,updated_at)
                    SELECT ?,user_id,?,'UNKNOWN',CURRENT_TIMESTAMP(6),id,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6)
                    FROM ai_chat_session WHERE id=? AND user_id=? AND archived_at IS NULL
                        AND parent_session_id IS NULL AND workspace_cluster_id IS NULL AND resource_agent_id IS NULL
                    """, key, text, conversationId, userId);
            if (added != 1) throw new BusinessException(404, "Conversation is unavailable for private pins");
        } catch (DuplicateKeyException duplicate) {
            var existing = lookup(userId, key);
            if (existing.getPinnedAt() == null) return setPinned(userId, existing.getId(), true);
            return existing;
        }
        return lookup(userId, key);
    }

    public AiSessionSummary setPinned(Long userId, Long id, boolean pinned) {
        users.requireActive(userId);
        if (pinned) requireEnabled();
        summaries.updatePin(userId, id, pinned);
        return summaries.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new BusinessException(404, "EXPERIENCE_NOT_FOUND", "Experience not found"));
    }

    /** Owner-only view. Never use this material as a prompt for a shared or automated conversation. */
    public String recentContext(Long userId) {
        if (userId == null || userId <= 0 || !enabled()) return "";
        users.requireActive(userId);
        StringBuilder context = new StringBuilder();
        for (var summary : summaries.findTop8ByUserIdAndPinnedAtIsNotNullOrderByPinnedAtDescIdDesc(userId)) {
            String text = summary.getSummary();
            if (text == null || text.isBlank()) continue;
            context.append("\n- ").append(text, 0, Math.min(text.length(), 500));
        }
        return context.toString();
    }

    private AiSessionSummary lookup(Long userId, String key) {
        return summaries.findBySessionIdAndUserId(key, userId)
                .orElseThrow(() -> new BusinessException(404, "EXPERIENCE_NOT_FOUND", "Experience not found"));
    }

    private void requireEnabled() {
        if (!enabled()) throw new BusinessException(409, "MEMORY_DISABLED", "MEMORY_DISABLED");
    }
}
