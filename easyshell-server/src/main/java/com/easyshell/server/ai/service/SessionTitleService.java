package com.easyshell.server.ai.service;

import com.easyshell.server.ai.memory.AiBackgroundTasks;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** A single optional inference over bounded, active, owner-authored excerpts. */
@Service
public class SessionTitleService {
    public static final String DEFAULT_TITLE = "New chat";
    private static final int TITLE_LIMIT = 30;
    private static final String EXCERPTS = """
            SELECT s.provider,m.id,m.content,c.revision
            FROM ai_chat_session s JOIN sys_user u ON u.id=s.user_id AND u.status=1
            JOIN ai_chat_input i ON i.session_id=s.id AND i.execution_user_id=u.id AND i.requested_by=u.id
            JOIN ai_chat_message m ON m.id=i.message_id AND m.session_id=s.id AND m.role='user'
            LEFT JOIN ai_chat_context_state c ON c.session_id=s.id
            WHERE s.id=? AND s.user_id=? AND s.title_pending=TRUE AND s.archived_at IS NULL
              AND s.parent_session_id IS NULL AND s.resource_agent_id IS NULL
              AND i.input_kind IN ('CHAT','CHANNEL') AND i.delivery IN ('DIRECT','QUEUE','STEER')
              AND (i.delivery<>'STEER' OR i.delivered_digest IS NOT NULL)
              AND m.content IS NOT NULL AND LENGTH(TRIM(m.content))>0
              AND c.branch_source_session_id IS NULL AND (c.session_id IS NULL OR EXISTS (
                  SELECT 1 FROM ai_chat_context_entry e WHERE e.session_id=s.id AND e.revision=c.revision
                    AND e.source_session_id=s.id AND e.source_message_id=m.id))
            """ + ChatSessionLinks.UNMANAGED + " ORDER BY i.id LIMIT 3";

    private final AiChatSessionRepository sessions;
    private final JdbcTemplate jdbc;
    private final ChatModelFactory models;
    private final AiBackgroundTasks background;
    private final SensitiveDataFilter filter;
    private final TransactionTemplate transaction;
    private final String instructions;

    public SessionTitleService(AiChatSessionRepository sessions, JdbcTemplate jdbc, ChatModelFactory models,
            AiBackgroundTasks background, SensitiveDataFilter filter, PlatformTransactionManager transactions) throws IOException {
        this.sessions = sessions;
        this.jdbc = jdbc;
        this.models = models;
        this.background = background;
        this.filter = filter;
        this.transaction = new TransactionTemplate(transactions);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        instructions = new ClassPathResource("ai/prompts/internal/title.txt").getContentAsString(StandardCharsets.UTF_8).strip();
    }

    public void generateIfNeeded(String sessionId, Long userId) {
        if (sessionId == null || userId == null) return;
        background.submit("title", sessionId, () -> generate(sessionId, userId));
    }

    private record Excerpt(String provider, long message, String text, Long revision) {}

    private List<Excerpt> excerpts(String sessionId, Long userId) {
        return jdbc.query(EXCERPTS, (rs, n) -> new Excerpt(rs.getString(1), rs.getLong(2),
                limit(filter.filter(rs.getString(3)).strip().replaceAll("\\s+", " "), 300),
                rs.getObject(4, Long.class)), sessionId, userId);
    }

    private void generate(String sessionId, Long userId) {
        var input = excerpts(sessionId, userId);
        if (input.isEmpty()) return;
        String title = generateTitle(sessionId, input);
        if (title.isBlank()) return;
        // No database transaction spans inference. A rename or context change wins the race.
        transaction.executeWithoutResult(status -> {
            var current = sessions.findByIdForUpdate(sessionId).orElse(null);
            if (current == null || !current.isTitlePending() || !Objects.equals(current.getUserId(), userId)
                    || !input.equals(excerpts(sessionId, userId))) return;
            current.setTitle(title);
            current.setTitlePending(false);
            sessions.saveAndFlush(current);
        });
    }

    private String generateTitle(String sessionId, List<Excerpt> input) {
        var first = input.get(0);
        try {
            var transcript = String.join("\n", input.stream().map(Excerpt::text).toList());
            var prompt = new Prompt(List.of(new SystemMessage(instructions), new UserMessage(transcript)));
            String title = cleanTitle(TextOnlyModel.call(models.getChatModel(first.provider()), prompt));
            if (title != null) return filter.filter(title);
        } catch (RuntimeException failure) {
            AiBackgroundTasks.logFailure("title", sessionId, failure);
        }
        return limit(first.text(), TITLE_LIMIT);
    }

    static String cleanTitle(String value) {
        if (value == null) return null;
        String raw = value.strip();
        if (raw.isEmpty() || raw.contains("##") || raw.contains("```") || raw.contains("**")
                || raw.contains("|---") || raw.lines().count() != 1 || raw.codePointCount(0, raw.length()) > 45) return null;
        String title = raw.replaceAll("^[\"'`“”‘’#*>\\-\\s]+|[\"'`“”‘’。！!？?；;：:]+$", "")
                .replaceAll("\\s+", " ").strip();
        if (title.isEmpty() || title.contains("。")) return null;
        return limit(title, TITLE_LIMIT);
    }

    private static String limit(String value, int max) {
        if (value.codePointCount(0, value.length()) <= max) return value;
        return value.substring(0, value.offsetByCodePoints(0, max)).stripTrailing();
    }
}
