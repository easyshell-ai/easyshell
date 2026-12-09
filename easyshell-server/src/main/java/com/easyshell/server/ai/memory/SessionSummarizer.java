package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.learning.SopExtractor;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class SessionSummarizer {

    private final AiChatMessageRepository messageRepository;
    private final AiSessionSummaryRepository summaryRepository;
    private final AiChatSessionRepository sessionRepository;
    private final ChatModelFactory chatModelFactory;
    private final AgenticConfigService configService;
    private final SopExtractor sopExtractor;
    private final com.easyshell.server.ai.security.AiSessionAccess sessionAccess;
    private final com.easyshell.server.ai.security.AiLegacySessionWriter legacyWriter;
    private final AiBackgroundTasks backgroundTasks;

    @Autowired(required = false)
    @Lazy
    private VectorStore vectorStore;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    // The persisted existence check alone does not protect overlapping async triggers.
    private final Set<String> summarizingSessions = ConcurrentHashMap.newKeySet();
    private static final Pattern JSON_BLOCK_PATTERN =
            Pattern.compile("```(?:json)?\\s*\\n?(.*?)\\n?\\s*```", Pattern.DOTALL);

    private static final String SUMMARIZE_PROMPT = """
            Analyze the following AI chat session and produce a structured JSON summary.
            Focus on WHAT was done, WHERE (which hosts/services), and the OUTCOME.
            
            Return ONLY a JSON object with these fields:
            {
              "summary": "2-3 sentence natural language summary of the session",
              "key_operations": ["operation1", "operation2"],
              "hosts_involved": ["hostname1", "hostname2"],
              "services_involved": ["nginx", "mysql"],
              "outcome": "SUCCESS|PARTIAL|FAILED",
              "tags": ["deployment", "troubleshooting", "monitoring"]
            }
            
            If a field has no data, use an empty array [] or "UNKNOWN" for outcome.
            Return ONLY the JSON, no other text.
            """;

    public void summarizeSession(String sessionId, Long userId) {
        backgroundTasks.submit("summary", sessionId, () -> summarizeInBackground(sessionId, userId));
    }

    public boolean rebuildIndex(Long userId) {
        if (!configService.getBoolean("ai.memory.enabled", true) || vectorStore == null) {
            throw new BusinessException(409, "MEMORY_INDEX_UNAVAILABLE");
        }
        return backgroundTasks.submit("summary-reindex", userId.toString(), () -> {
            long after = 0;
            while (configService.getBoolean("ai.memory.enabled", true)) {
                var rows = summaryRepository.findByUserIdAndIdGreaterThanOrderByIdAsc(
                        userId, after, PageRequest.of(0, 32));
                if (rows.isEmpty()) return;
                List<Document> documents = new ArrayList<>();
                for (AiSessionSummary row : rows) {
                    if (row.getEmbeddingId() == null || row.getEmbeddingId().isBlank()) {
                        String id = "experience-" + row.getId();
                        if (summaryRepository.assignMissingEmbeddingId(userId, row.getId(), id) == 0) continue;
                        row.setEmbeddingId(id);
                    }
                    Document document = embeddingDocument(row);
                    if (document != null) documents.add(document);
                }
                if (!documents.isEmpty()) vectorStore.add(documents);
                after = rows.get(rows.size() - 1).getId();
            }
        });
    }

    enum Outcome { SAVED, SKIPPED, FAILED }

    Outcome summarizeInBackground(String sessionId, Long userId) {
        if (sessionId == null || !summarizingSessions.add(sessionId)) {
            log.debug("[Memory] Summarization already in progress for session {}", sessionId);
            return Outcome.SKIPPED;
        }
        log.info("[Memory] Starting summarization for session {} (user={})", sessionId, userId);
        try {
            if (!configService.getBoolean("ai.memory.enabled", true)) {
                log.info("[Memory] Memory feature disabled, skipping session {}", sessionId);
                return Outcome.SKIPPED;
            }

            AiChatSession sourceSession = sessionAccess.requireBackgroundRunnable(sessionId);
            if (sourceSession.getUserId() == null || sourceSession.getUserId() <= 0
                    || !sourceSession.getUserId().equals(userId)) {
                return Outcome.SKIPPED;
            }

            if (Boolean.TRUE.equals(sourceSession.getSummaryGenerated()) || summaryRepository.existsBySessionId(sessionId)) {
                log.info("[Memory] Session {} already summarized, skipping", sessionId);
                return Outcome.SKIPPED;
            }

            List<AiChatMessage> messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
            int minMessages = configService.getInt("ai.memory.min-messages-for-summary", 3);
            if (messages.size() < minMessages) {
                log.info("[Memory] Session {} has only {} messages, need {} — skipping",
                        sessionId, messages.size(), minMessages);
                return Outcome.SKIPPED;
            }

            StringBuilder conversationText = new StringBuilder();
            for (AiChatMessage msg : messages) {
                if ("system".equals(msg.getRole())) continue;
                conversationText.append("[").append(msg.getRole().toUpperCase()).append("] ")
                        .append(msg.getContent() != null ? msg.getContent() : "")
                        .append("\n\n");
            }

            int maxChars = configService.getInt("ai.memory.summary-input-max-chars", 8000);
            String input = conversationText.toString();
            if (input.length() > maxChars) {
                input = input.substring(0, maxChars) + "\n...[truncated]";
            }

            log.info("[Memory] Calling AI to summarize session {} ({} chars input)", sessionId, input.length());
            ChatModel chatModel = chatModelFactory.getChatModel(null);
            List<org.springframework.ai.chat.messages.Message> promptMessages = List.of(
                    new SystemMessage(SUMMARIZE_PROMPT),
                    new UserMessage("Session conversation:\n\n" + input)
            );
            ChatResponse response = chatModel.call(new Prompt(promptMessages));
            String responseText = response.getResult().getOutput().getText();

            if (responseText == null || responseText.isBlank()) {
                log.warn("Empty summary response for session {}", sessionId);
                return Outcome.FAILED;
            }

            String json = extractJson(responseText);
            JsonNode node = MAPPER.readTree(json);

            AiSessionSummary summary = new AiSessionSummary();
            summary.setSessionId(sessionId);
            summary.setUserId(userId);
            summary.setSummary(getTextOrNull(node, "summary"));
            if (summary.getSummary() == null || summary.getSummary().isBlank()) return Outcome.FAILED;
            summary.setKeyOperations(getArrayAsString(node, "key_operations"));
            summary.setHostsInvolved(getArrayAsCsv(node, "hosts_involved"));
            summary.setServicesInvolved(getArrayAsCsv(node, "services_involved"));
            summary.setOutcome(getTextOrDefault(node, "outcome", "UNKNOWN"));
            summary.setTags(getArrayAsCsv(node, "tags"));

            String embeddingId = UUID.randomUUID().toString();
            summary.setEmbeddingId(embeddingId);

            boolean stored = legacyWriter.commitBackground(sessionId, current -> {
                if (!userId.equals(current.getUserId()) || Boolean.TRUE.equals(current.getSummaryGenerated())) return false;
                summaryRepository.save(summary);
                current.setSummaryGenerated(true);
                sessionRepository.save(current);
                return true;
            });
            if (!stored) return Outcome.SKIPPED;
            // External vector writes are not atomic with the committed database summary.
            if (vectorStore != null) {
                try {
                    sessionAccess.requireBackgroundRunnable(sessionId);
                    Document doc = embeddingDocument(summary);
                    if (doc != null) {
                        vectorStore.add(List.of(doc));
                        log.info("[Memory] Stored embedding for session {}", sessionId);
                    }
                } catch (Exception vecEx) {
                    AiBackgroundTasks.logFailure("embedding-add", sessionId, vecEx);
                }
            } else {
                log.warn("[Memory] VectorStore not available, saving summary without embedding for session {}", sessionId);
            }

            log.info("Generated summary for session {} (embedding: {})", sessionId, embeddingId);

            // A successful summary is retained as Experience. Legacy SOP extraction is
            // deliberately no longer automatic: generated procedures require review before
            // they can become a Skill or reusable knowledge.
            return Outcome.SAVED;

        } catch (com.easyshell.server.ai.security.ChatAdmissionRejection ineligible) {
            return Outcome.SKIPPED;
        } catch (Exception e) {
            AiBackgroundTasks.logFailure("summary", sessionId, e);
            return Outcome.FAILED;
        } finally {
            summarizingSessions.remove(sessionId);
        }
    }

    private Document embeddingDocument(AiSessionSummary summary) {
        String text = buildEmbeddingText(summary);
        if (text.isBlank()) return null;
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("sessionId", summary.getSessionId());
        metadata.put("userId", summary.getUserId().toString());
        metadata.put("outcome", summary.getOutcome() == null ? "UNKNOWN" : summary.getOutcome());
        if (summary.getTags() != null) metadata.put("tags", summary.getTags());
        return new Document(summary.getEmbeddingId(), text, metadata);
    }

    private String extractJson(String text) {
        Matcher matcher = JSON_BLOCK_PATTERN.matcher(text);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            return trimmed;
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return trimmed.substring(start, end + 1);
        }
        return trimmed;
    }

    private String buildEmbeddingText(AiSessionSummary summary) {
        StringBuilder sb = new StringBuilder();
        if (summary.getSummary() != null) {
            sb.append(summary.getSummary()).append(" ");
        }
        if (summary.getKeyOperations() != null) {
            sb.append("Operations: ").append(summary.getKeyOperations()).append(" ");
        }
        if (summary.getHostsInvolved() != null) {
            sb.append("Hosts: ").append(summary.getHostsInvolved()).append(" ");
        }
        if (summary.getServicesInvolved() != null) {
            sb.append("Services: ").append(summary.getServicesInvolved()).append(" ");
        }
        if (summary.getTags() != null) {
            sb.append("Tags: ").append(summary.getTags());
        }
        return sb.toString().trim();
    }

    private String getTextOrNull(JsonNode node, String field) {
        JsonNode f = node.get(field);
        return (f != null && !f.isNull() && f.isTextual()) ? f.asText() : null;
    }

    private String getTextOrDefault(JsonNode node, String field, String defaultValue) {
        String val = getTextOrNull(node, field);
        return val != null ? val : defaultValue;
    }

    private String getArrayAsString(JsonNode node, String field) {
        JsonNode arr = node.get(field);
        if (arr == null || !arr.isArray()) return null;
        return arr.toString();
    }

    private String getArrayAsCsv(JsonNode node, String field) {
        JsonNode arr = node.get(field);
        if (arr == null || !arr.isArray() || arr.isEmpty()) return null;
        List<String> items = new ArrayList<>();
        for (JsonNode item : arr) {
            items.add(item.asText());
        }
        return String.join(",", items);
    }
}
