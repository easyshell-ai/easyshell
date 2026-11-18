package com.easyshell.server.ai.service;

import com.easyshell.server.ai.memory.AiBackgroundTasks;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;

/** AI-generated conversation titles with a deterministic first-message fallback. */
@Slf4j
@Service
public class SessionTitleService {
    public static final String DEFAULT_TITLE = "新会话";
    private static final int FALLBACK_CHARS = 30;
    private static final int MAX_TITLE_CHARS = 60;

    private static final String PROMPT = """
            Create a concise title for this conversation. Use the same language as the user.
            Return only the title, with no quotes, markdown or "Title:" prefix.
            Use 2 to 8 words and at most 50 characters.
            """;

    private final AiChatSessionRepository sessions;
    private final AiChatMessageRepository messages;
    private final ChatModelFactory models;
    private final AiBackgroundTasks background;
    private final SensitiveDataFilter filter;
    private final TransactionTemplate transaction;

    public SessionTitleService(AiChatSessionRepository sessions, AiChatMessageRepository messages,
            ChatModelFactory models, AiBackgroundTasks background, SensitiveDataFilter filter,
            PlatformTransactionManager transactions) {
        this.sessions = sessions;
        this.messages = messages;
        this.models = models;
        this.background = background;
        this.filter = filter;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void generateIfNeeded(String sessionId, Long userId) {
        if (sessionId == null || userId == null) return;
        background.submit("title", sessionId, () -> generate(sessionId, userId));
    }

    private void generate(String sessionId, Long userId) {
        try {
            AiChatSession session = sessions.findById(sessionId).orElse(null);
            if (!eligible(session, userId)) return;
            List<AiChatMessage> history = messages.findBySessionIdOrderByCreatedAtAsc(sessionId);
            String firstUser = history.stream()
                    .filter(message -> "user".equals(message.getRole()) && message.getContent() != null
                            && !message.getContent().isBlank())
                    .map(AiChatMessage::getContent).findFirst().orElse(null);
            if (firstUser == null || !isAutoTitle(session.getTitle(), firstUser)) return;

            String generated = null;
            try {
                generated = cleanTitle(askModel(session, history));
            } catch (RuntimeException failure) {
                log.info("SESSION_TITLE_GENERATION_FAILED session={} exceptionClass={}",
                        sessionId, failure.getClass().getSimpleName());
            }
            String title = generated == null ? fallback(firstUser) : generated;
            if (title == null || title.isBlank()) return;
            String finalTitle = filter.filter(title);
            transaction.executeWithoutResult(status -> {
                AiChatSession current = sessions.findByIdForUpdate(sessionId).orElse(null);
                if (!eligible(current, userId) || !isAutoTitle(current.getTitle(), firstUser)) return;
                if (!Objects.equals(current.getTitle(), finalTitle)) {
                    current.setTitle(finalTitle);
                    sessions.saveAndFlush(current);
                }
            });
        } catch (RuntimeException failure) {
            AiBackgroundTasks.logFailure("title", sessionId, failure);
        }
    }

    private static boolean eligible(AiChatSession session, Long userId) {
        return session != null && Objects.equals(session.getUserId(), userId)
                && session.getArchivedAt() == null && session.getParentSessionId() == null;
    }

    private String askModel(AiChatSession session, List<AiChatMessage> history) {
        StringBuilder transcript = new StringBuilder();
        history.stream().filter(message -> "user".equals(message.getRole()) || "assistant".equals(message.getRole()))
                .limit(6).forEach(message -> {
                    String content = message.getContent() == null ? "" : message.getContent().trim();
                    if (content.isEmpty()) return;
                    if (content.length() > 1200) content = content.substring(0, 1200);
                    transcript.append(message.getRole().toUpperCase()).append(":\n")
                            .append(content).append("\n\n");
                });
        ChatResponse response = models.getChatModel(session.getProvider()).call(new Prompt(List.of(
                new SystemMessage(PROMPT),
                new UserMessage("Conversation excerpt:\n\n" + transcript))));
        return response.getResult() == null || response.getResult().getOutput() == null
                ? null : response.getResult().getOutput().getText();
    }

    private static String cleanTitle(String value) {
        if (value == null) return null;
        String title = value.trim()
                .replaceAll("^[\"'`“”‘’]+|[\"'`“”‘’]+$", "")
                .replaceFirst("(?i)^(title|标题)\\s*[:：]\\s*", "")
                .replaceAll("\\s+", " ").trim();
        if (title.isEmpty()) return null;
        if (title.codePointCount(0, title.length()) > MAX_TITLE_CHARS) {
            int end = title.offsetByCodePoints(0, MAX_TITLE_CHARS);
            title = title.substring(0, end).trim();
        }
        return title.isBlank() ? null : title;
    }

    private static String fallback(String firstUser) {
        String text = firstUser.replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) return null;
        if (text.codePointCount(0, text.length()) <= FALLBACK_CHARS) return text;
        int end = text.offsetByCodePoints(0, FALLBACK_CHARS);
        return text.substring(0, end) + "…";
    }

    private static boolean isAutoTitle(String title, String firstUser) {
        if (title == null || title.isBlank()) return true;
        if (DEFAULT_TITLE.equals(title)) return true;
        String raw = firstUser.trim();
        String compact = raw.replaceAll("\\s+", " ");
        String legacy = raw.length() > 50 ? raw.substring(0, 50) + "..." : raw;
        String legacyCompact = compact.length() > 50 ? compact.substring(0, 50) + "..." : compact;
        String fallback = fallback(firstUser);
        return title.equals(raw) || title.equals(compact) || title.equals(legacy)
                || title.equals(legacyCompact) || title.equals(fallback);
    }
}
