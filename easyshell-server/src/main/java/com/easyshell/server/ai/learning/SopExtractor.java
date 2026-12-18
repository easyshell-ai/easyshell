package com.easyshell.server.ai.learning;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiIterationMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.model.entity.AiSopTemplate;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.repository.AiSopTemplateRepository;
import com.easyshell.server.ai.service.ChatModelFactory;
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
import com.easyshell.server.ai.memory.AiBackgroundTasks;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class SopExtractor {

    private final AiIterationMessageRepository iterationMessageRepository;
    private final AiChatSessionRepository chatSessionRepository;
    private final AiSessionSummaryRepository sessionSummaryRepository;
    private final AiSopTemplateRepository sopTemplateRepository;
    private final ChatModelFactory chatModelFactory;
    private final AgenticConfigService configService;
    private final com.easyshell.server.ai.security.AiSessionAccess sessionAccess;
    private final com.easyshell.server.ai.security.AiLegacySessionWriter legacyWriter;
    private final AiBackgroundTasks backgroundTasks;

    @Autowired(required = false)
    @Lazy
    private VectorStore vectorStore;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern JSON_BLOCK_PATTERN =
            Pattern.compile("```(?:json)?\\s*\\n?(.*?)\\n?\\s*```", Pattern.DOTALL);

    private static final String EXTRACT_SOP_PROMPT = """
            Analyze the following AI operations session trace and determine if it contains a repeatable SOP (Standard Operating Procedure).
            
            A valid SOP must:
            1. Have clear sequential steps that could be reused for similar requests
            2. Involve tool calls that succeeded
            3. Be generalizable (not specific to one-time unique situations)
            
            If a valid SOP is found, return a JSON object:
            {
              "found": true,
              "title": "Short descriptive title",
              "description": "What this SOP accomplishes",
              "category": "deployment|troubleshooting|monitoring|maintenance|query|other",
              "trigger_pattern": "Natural language pattern that would trigger this SOP",
              "steps": [
                {"index": 1, "description": "Step description", "agent": "execute", "tools": ["toolName"]}
              ],
              "estimated_risk": "LOW|MEDIUM|HIGH"
            }
            
            If no valid SOP is found, return:
            {"found": false}
            
            Return ONLY JSON, no other text.
            """;

    public void tryExtractFromSession(String sessionId) {
        // Kept as a compatibility no-op while legacy SOP rows remain available for review.
    }

    private void extractInBackground(String sessionId) {
        // Legacy SOP extraction is retained as a no-op for compatibility.
    }

    @Scheduled(cron = "#{@agenticConfigService.get('ai.sop.extraction-cron', '0 0 3 * * ?')}",
            zone = "${EASYSHELL_MAINTENANCE_ZONE:UTC}")
    public void extractSopPatterns() {
        // Legacy SOP generation created enabled procedures that could be injected directly
        // into Build plans. New experience curation is an explicit review/promotion flow.
        log.info("Legacy SOP extraction is disabled; review existing procedures in Knowledge");
    }

    private String extractJson(String text) {
        Matcher matcher = JSON_BLOCK_PATTERN.matcher(text);
        if (matcher.find()) return matcher.group(1).trim();
        String trimmed = text.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) return trimmed;
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) return trimmed.substring(start, end + 1);
        return trimmed;
    }

    private String buildEmbeddingText(AiSopTemplate sop) {
        StringBuilder sb = new StringBuilder();
        if (sop.getTitle() != null) sb.append(sop.getTitle()).append(". ");
        if (sop.getDescription() != null) sb.append(sop.getDescription()).append(" ");
        if (sop.getTriggerPattern() != null) sb.append("Trigger: ").append(sop.getTriggerPattern()).append(" ");
        if (sop.getCategory() != null) sb.append("Category: ").append(sop.getCategory());
        return sb.toString().trim();
    }
}
