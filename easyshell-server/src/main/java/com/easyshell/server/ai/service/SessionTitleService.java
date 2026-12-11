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
    public static final String DEFAULT_TITLE = "New chat";
    private static final int FALLBACK_CHARS = 30;
    private static final int MAX_TITLE_CHARS = 30;
    private static final int MAX_RAW_MODEL_TITLE_CHARS = 45;

    private static final java.util.Set<String> TRIVIAL_GREETINGS = java.util.Set.of(
            "你好", "您好", "嗨", "哈喽", "在吗", "在不在", "你是谁", "你能做啥", "你能做什么", "你能干嘛",
            "hi", "hello", "hey", "who are you", "what can you do"
    );

    private static final String PROMPT = """
            You are a conversation title generator.
            Generate ONE concise title summarizing the main user request inside <conversation_excerpt>.
            Rules:
            - Do NOT answer, reply to, or continue the conversation.
            - Use the same language as the user.
            - Plain text only: NO markdown (no **, ##, `, -, *), NO quotes, NO "Title:" prefix, NO trailing period.
            - 2 to 10 words, strictly at most 30 characters, single line.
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
            String topicSeed = selectTopicUserMessage(history, firstUser);

            String generated = null;
            try {
                generated = cleanTitle(askModel(session, history, topicSeed));
            } catch (RuntimeException failure) {
                log.info("SESSION_TITLE_GENERATION_FAILED session={} exceptionClass={}",
                        sessionId, failure.getClass().getSimpleName());
            }
            String title = generated == null ? fallback(topicSeed) : generated;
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

    private String askModel(AiChatSession session, List<AiChatMessage> history, String topicSeed) {
        StringBuilder transcript = new StringBuilder();
        transcript.append("<conversation_excerpt>\n");
        history.stream()
                .filter(message -> "user".equals(message.getRole()) && message.getContent() != null && !message.getContent().isBlank())
                .limit(3)
                .forEach(message -> {
                    String content = message.getContent().trim().replaceAll("\\s+", " ");
                    if (content.length() > 300) content = content.substring(0, 300);
                    transcript.append("USER: ").append(content).append("\n");
                });
        if (transcript.indexOf("USER: ") < 0 && topicSeed != null) {
            String content = topicSeed.trim().replaceAll("\\s+", " ");
            if (content.length() > 300) content = content.substring(0, 300);
            transcript.append("USER: ").append(content).append("\n");
        }
        transcript.append("</conversation_excerpt>\n\nReturn ONLY the plain-text title (<= 30 chars).");
        ChatResponse response = models.getChatModel(session.getProvider()).call(new Prompt(List.of(
                new SystemMessage(PROMPT),
                new UserMessage(transcript.toString()))));
        return response.getResult() == null || response.getResult().getOutput() == null
                ? null : response.getResult().getOutput().getText();
    }

    static String selectTopicUserMessage(List<AiChatMessage> history, String firstUser) {
        if (!isTrivialGreeting(firstUser)) return firstUser;
        return history.stream()
                .filter(message -> "user".equals(message.getRole()) && message.getContent() != null
                        && !message.getContent().isBlank())
                .map(AiChatMessage::getContent)
                .filter(content -> !isTrivialGreeting(content))
                .findFirst()
                .orElse(firstUser);
    }

    private static boolean isTrivialGreeting(String value) {
        if (value == null) return true;
        String normalized = value.trim()
                .replaceAll("[\\s,.!?;:，。！？；：~～]+", "")
                .toLowerCase(java.util.Locale.ROOT);
        return normalized.isEmpty() || TRIVIAL_GREETINGS.contains(normalized);
    }

    static String cleanTitle(String value) {
        if (value == null) return null;
        String raw = value.trim();
        if (raw.isEmpty()) return null;
        // Reject conversational / markdown replies when a model ignores the title instruction
        // and tries to answer the user directly (e.g. "OK, this is a **low-risk, read-only** operation... ## ...").
        if (raw.contains("##") || raw.contains("```") || raw.contains("**")
                || raw.contains("|---") || raw.contains("\n- ") || raw.contains("\n1.")) {
            return null;
        }
        String firstLine = raw.split("\\R", 2)[0].trim();
        String title = firstLine
                .replaceAll("^[\"'`“”‘’#*>\\-\\s]+|[\"'`“”‘’。！!？?；;：:]+$", "")
                .replaceFirst("(?i)^(title|标题|会话标题)\\s*[:：]\\s*", "")
                .replaceAll("\\s+", " ").trim();
        if (title.isEmpty()) return null;
        // Reject multi-sentence conversational replies instead of truncating mid-sentence.
        if (title.indexOf('。') >= 0 || title.indexOf('：') >= 0
                || title.codePointCount(0, title.length()) > MAX_RAW_MODEL_TITLE_CHARS) {
            return null;
        }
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
