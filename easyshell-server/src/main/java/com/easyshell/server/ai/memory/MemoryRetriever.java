package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryRetriever {

    private final AiSessionSummaryRepository summaryRepository;
    private final AgenticConfigService configService;
    private final SessionLessonStore lessons;

    @Autowired(required = false)
    @Lazy
    private VectorStore vectorStore;

    /** Owner-only material. Shared conversations use the experience knowledge source instead. */
    public String retrieveRelevantMemory(Long userId, String userMessage) {
        if (!configService.getBoolean("ai.memory.enabled", true)) {
            return null;
        }

        if (userId == null || userId <= 0 || userMessage == null || userMessage.isBlank()) {
            return null;
        }

        try {
            // similaritySearch embeds the query even when this account has no memories.
            if (!summaryRepository.existsByUserId(userId)) {
                return null;
            }
            int topK = Math.min(100, Math.max(1, configService.getInt("ai.memory.retrieval-top-k", 5)));
            var matches = new LinkedHashMap<String, String>();
            var terms = java.util.Arrays.stream(userMessage.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}./:_-]+"))
                    .filter(term -> term.length() >= 2).distinct().limit(16).toList();
            long after = 0;
            while (!terms.isEmpty() && matches.size() < topK) {
                var page = summaryRepository.findByUserIdAndIdGreaterThanOrderByIdAsc(
                        userId, after, PageRequest.of(0, 32));
                if (page.isEmpty()) break;
                var candidates = lessons.textCandidates(userId, page, terms);
                for (var summary : page) {
                    if (!candidates.contains(summary.getId())) continue;
                    for (var block : lessons.ownerBlocks(summary)) {
                        if (SessionLessonStore.matchesText(block, terms)) {
                            matches.putIfAbsent(summary.getSessionId(), block);
                            break;
                        }
                    }
                    if (matches.size() == topK) break;
                }
                after = page.get(page.size() - 1).getId();
            }
            if (matches.isEmpty() && vectorStore != null) {
                for (var row : semanticMatches(userId, userMessage, topK)) {
                    var blocks = lessons.ownerBlocks(row);
                    if (!blocks.isEmpty()) matches.putIfAbsent(row.getSessionId(), blocks.get(0));
                }
            }
            int maxChars = (int) (16000 * configService.getDouble("ai.memory.token-budget-ratio", 0.15));
            StringBuilder context = new StringBuilder();
            for (var entry : matches.entrySet()) {
                String text = "- **Session**: " + entry.getKey() + "\n" + entry.getValue() + "\n";
                if (context.length() >= maxChars) break;
                context.append(text, 0, Math.min(text.length(), maxChars - context.length()));
            }
            return context.isEmpty() ? null : context.toString().trim();

        } catch (Exception e) {
            AiBackgroundTasks.logFailure("memory-embedding-search", null, e);
            return null;
        }
    }

    private List<AiSessionSummary> semanticMatches(Long userId, String query, int topK) {
        var request = SearchRequest.builder().query(query).topK(topK)
                .similarityThreshold(configService.getDouble("ai.memory.similarity-threshold", 0.7))
                .filterExpression("userId == '" + userId + "'").build();
        List<Document> results = vectorStore.similaritySearch(request);
        if (results == null || results.isEmpty()) return List.of();
        List<String> ids = results.stream().map(Document::getId).toList();
        Map<String, AiSessionSummary> summaries = summaryRepository.findByUserIdAndEmbeddingIdIn(userId, ids)
                .stream().collect(Collectors.toMap(AiSessionSummary::getEmbeddingId, s -> s, (first, ignored) -> first));
        var matches = new ArrayList<AiSessionSummary>();
        for (var id : ids) {
            if (summaries.containsKey(id)) matches.add(summaries.get(id));
        }
        return matches;
    }
}
