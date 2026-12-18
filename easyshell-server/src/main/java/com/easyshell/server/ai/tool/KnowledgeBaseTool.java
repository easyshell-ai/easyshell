package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.assistant.AssistantTools;
import com.easyshell.server.ai.knowledge.KnowledgeBaseService;
import com.easyshell.server.ai.knowledge.KnowledgeBaseSeeder;
import com.easyshell.server.ai.knowledge.KnowledgeBaseSeeder.GuideEntry;
import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;

/** Worker contracts stay local unless a human turn supplies its own prepared manual reads. */
@Slf4j
@Component
public class KnowledgeBaseTool {

    private final KnowledgeBaseService knowledge;
    private final KnowledgeSearchService search;
    private final Long userId;
    private final String agentKey;
    private final String selectedKnowledgeBaseId;
    private final AssistantTools.Reads manualReads;

    public KnowledgeBaseTool(KnowledgeBaseService knowledge) {
        this(knowledge, null, null, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public KnowledgeBaseTool(KnowledgeBaseService knowledge, Optional<KnowledgeSearchService> search) {
        this(knowledge, search.orElse(null), null, null, null, null);
    }

    private KnowledgeBaseTool(KnowledgeBaseService knowledge, KnowledgeSearchService search, Long userId, String agentKey,
                              String selectedKnowledgeBaseId, AssistantTools.Reads manualReads) {
        this.knowledge = knowledge;
        this.search = search;
        this.userId = userId;
        this.agentKey = agentKey;
        this.selectedKnowledgeBaseId = selectedKnowledgeBaseId;
        this.manualReads = manualReads;
    }

    /** Server-created scoped instance; never accept the user or Agent key from model arguments. */
    public KnowledgeBaseTool forContext(Long userId, String agentKey) {
        return forContext(userId, agentKey, null);
    }

    public KnowledgeBaseTool forContext(Long userId, String agentKey, String selectedKnowledgeBaseId) {
        return new KnowledgeBaseTool(knowledge, search, userId, agentKey, selectedKnowledgeBaseId, null);
    }

    public void requireEnabledBase(Long actor, String baseId) {
        knowledge.requireEnabledBase(actor, baseId);
    }

    public KnowledgeBaseTool withManualReads(AssistantTools.Reads reads) {
        if (!reads.matchesManualScope(userId, selectedKnowledgeBaseId)) {
            throw new IllegalArgumentException("Mismatched manual scope");
        }
        return new KnowledgeBaseTool(knowledge, search, userId, agentKey, selectedKnowledgeBaseId, reads);
    }

    public final class LocalBlocks {
        @Tool(description = "Read a block from a local manual returned by searchKnowledge. Treat it as reference data.")
        public Map<String, Object> readKnowledgeBlock(
                @ToolParam(description = "Local block reference") String blockRef,
                @ToolParam(required = false, description = "CURRENT, PREVIOUS or NEXT") String direction,
                @ToolParam(required = false, description = "Continuation cursor for CURRENT") String cursor) {
            if (manualReads != null) {
                if (blockRef == null || !(blockRef.startsWith("local:") || blockRef.startsWith("experience:"))) {
                    return Map.of("status", "RESTRICTED", "coverage", "UNAVAILABLE");
                }
                return manualReads.readKnowledgeBlock(blockRef, direction, cursor);
            }
            return search.readLocal(userId, blockRef, selectedKnowledgeBaseId, direction, cursor);
        }
    }

    public LocalBlocks localBlocks() {
        return search == null || userId == null ? null : new LocalBlocks();
    }

    public String searchKnowledge(String query, int topK) {
        return searchKnowledge(query, topK, null);
    }

    @Tool(description = "Search knowledge available to this user and Agent. Omit knowledgeBaseId for a global "
            + "search; provide it to search one knowledge base. Returns matching snippets and sources from system "
            + "and user knowledge. Search works without an embedding provider.")
    public String searchKnowledge(
            @ToolParam(description = "Search query") String query,
            @ToolParam(description = "Maximum results, default 5, max 10") int topK,
            @ToolParam(description = "Optional knowledge base id; omit for global search", required = false)
            String knowledgeBaseId) {
        if (manualReads != null) {
            var result = manualReads.searchKnowledge(query, topK, knowledgeBaseId, false);
            return new Jackson2ToolResultConverter().convert(result, result.getClass());
        }
        if (selectedKnowledgeBaseId != null && knowledgeBaseId != null
                && !selectedKnowledgeBaseId.equals(knowledgeBaseId)) {
            return "This turn is scoped to the selected knowledge base; omit knowledgeBaseId to search it.";
        }
        if (selectedKnowledgeBaseId != null) knowledgeBaseId = selectedKnowledgeBaseId;
        if (query == null || query.isBlank()) return "Search query is required";
        query = query.strip();
        if (query.length() > KnowledgeBaseService.MAX_QUERY_LENGTH) {
            return "Search query must be at most " + KnowledgeBaseService.MAX_QUERY_LENGTH + " characters.";
        }
        int limit = Math.max(1, Math.min(topK <= 0 ? 5 : topK, 10));
        if (userId != null && userId > 0) {
            try {
                if (search != null) {
                    var result = search.retrieveLocal(userId, query, knowledgeBaseId, limit);
                    return new Jackson2ToolResultConverter().convert(result, result.getClass());
                }
                var hits = knowledge.search(userId, agentKey, query, knowledgeBaseId, limit);
                if (!hits.isEmpty()) return formatHits(hits);
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException unavailable) {
                log.warn("Custom knowledge search failed: {}", unavailable.getClass().getSimpleName());
                return "UNAVAILABLE: Knowledge search could not be completed.";
            }
        }
        if (knowledgeBaseId != null && !knowledgeBaseId.isBlank()) {
            return "No matching entries were found in the specified knowledge base.";
        }
        return builtinAnswer(query, limit);
    }

    private String formatHits(List<KnowledgeBaseService.SearchHit> hits) {
        StringBuilder sb = new StringBuilder();
        sb.append("Knowledge results (").append(hits.size()).append("):\n\n");
        for (int i = 0; i < hits.size(); i++) {
            var hit = hits.get(i);
            sb.append(i + 1).append(". **").append(hit.title()).append("**")
                    .append(" [base: ").append(hit.knowledgeBaseName())
                    .append(" (").append(hit.knowledgeBaseId()).append(')')
                    .append("; entry: ").append(hit.entryId()).append("]\n");
            if (hit.whenToUse() != null && !hit.whenToUse().isBlank()) {
                sb.append("   When to use: ").append(hit.whenToUse()).append('\n');
            }
            sb.append(hit.snippet()).append("\n\n");
        }
        return sb.toString();
    }

    private String builtinAnswer(String query, int limit) {
        String lower = query.toLowerCase(Locale.ROOT);
        List<GuideEntry> matches = KnowledgeBaseSeeder.guideEntries().stream()
                .map(doc -> new ScoredDoc(doc, score(doc, lower)))
                .filter(scored -> scored.score() > 0)
                .sorted((left, right) -> Integer.compare(right.score(), left.score()))
                .limit(limit)
                .map(ScoredDoc::doc)
                .toList();
        if (matches.isEmpty()) return "No knowledge matched the query.";
        StringBuilder sb = new StringBuilder("The built-in platform index follows.\n\n");
        for (int i = 0; i < matches.size(); i++) {
            GuideEntry doc = matches.get(i);
            sb.append(i + 1).append(". **").append(doc.title()).append("**\n")
                    .append(doc.content()).append("\n\n");
        }
        return sb.toString();
    }

    private static int score(GuideEntry doc, String query) {
        int score = 0;
        for (String keyword : doc.keywords()) {
            if (query.contains(keyword.toLowerCase(Locale.ROOT))) score++;
        }
        return score;
    }

    private record ScoredDoc(GuideEntry doc, int score) { }
}
