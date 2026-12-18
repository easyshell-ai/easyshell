package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.knowledge.KnowledgeBaseService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("Knowledge base search and built-in English fallback")
class KnowledgeBaseToolTest {

    @Test
    void selectedLibraryIsUsedWithoutAParameterAndCannotBeOverridden() {
        var service = mock(KnowledgeBaseService.class);
        var tool = new KnowledgeBaseTool(service).forContext(7L, "operations", "kb_team");
        assertThat(tool.searchKnowledge("hosts", 5, "kb_other")).contains("selected knowledge base");
        verifyNoInteractions(service);
        assertThat(tool.searchKnowledge("hosts", 5)).contains("specified knowledge base");
        org.mockito.Mockito.verify(service).search(7L, "operations", "hosts", "kb_team", 5);
    }

    @Test
    void answersPlatformQuestionsWithoutEmbeddingConfiguration() {
        var tool = new KnowledgeBaseTool(mock(KnowledgeBaseService.class));

        assertThat(tool.searchKnowledge("workflow publish", 5))
                .contains("built-in platform index")
                .contains("Workflow authoring and runs")
                .contains("validate");

        assertThat(tool.searchKnowledge("security scan pdf", 5))
                .contains("Security investigations")
                .contains("terminal status");
    }

    @Test
    void emptyKnowledgeResultsReturnBuiltinEnglishIndex() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.search(eq(7L), eq("operations"), eq("model default provider"), isNull(), anyInt()))
                .thenReturn(List.of());
        var tool = new KnowledgeBaseTool(service).forContext(7L, "operations");

        assertThat(tool.searchKnowledge("model default provider", 3))
                .contains("built-in platform index")
                .contains("Newly discovered models are enabled by default");
    }

    @Test
    void scopedToolSearchesAccessibleCustomKnowledgeBeforeFallback() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.search(eq(7L), eq("operations"), eq("hosts"), isNull(), anyInt()))
                .thenReturn(List.of(new KnowledgeBaseService.SearchHit(
                        "kb_team", "Team runbook", "kbe_1", "Host onboarding",
                        "When adding a new host", "Use addHost with an uploaded key.", 12)));

        var tool = new KnowledgeBaseTool(service)
                .forContext(7L, "operations");

        assertThat(tool.searchKnowledge("hosts", 5))
                .contains("Team runbook")
                .contains("kb_team", "kbe_1")
                .contains("Host onboarding")
                .contains("Use addHost");
    }

    @Test
    void knowledgeMissNeverQueriesTheConfiguredMemoryVectorStore() {
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                new Document("stale", "Deleted session summary", Map.of("userId", "7"))));
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(VectorStore.class, () -> vectorStore);
            context.registerBean(KnowledgeBaseService.class, () -> service);
            context.register(KnowledgeBaseTool.class);
            context.refresh();
            var tool = context.getBean(KnowledgeBaseTool.class).forContext(7L, "operations");
            assertThat(tool.searchKnowledge("summary", 5)).isEqualTo("No knowledge matched the query.");
            assertThat(tool.searchKnowledge("workflow publish", 5, "kb_restricted"))
                    .isEqualTo("No matching entries were found in the specified knowledge base.");
            verifyNoInteractions(vectorStore);
        }
    }

    @Test
    void failedLegacyLookupDoesNotClaimAMissOrSubstituteTheBuiltinGuide() {
        var service = mock(KnowledgeBaseService.class);
        when(service.search(7L, "operations", "workflow", "chosen", 5))
                .thenThrow(new IllegalStateException("private database detail"));
        var tool = new KnowledgeBaseTool(service).forContext(7L, "operations", "chosen");
        assertThat(tool.searchKnowledge("workflow", 5)).contains("UNAVAILABLE")
                .doesNotContain("No matching", "built-in", "private database detail");
    }

    @Test
    void blankQueryIsRejectedBeforeAnyLookup() {
        var service = mock(KnowledgeBaseService.class);
        var tool = new KnowledgeBaseTool(service).forContext(7L, "expert");
        assertThat(tool.searchKnowledge("  ", 5)).contains("Search query is required");
        assertThat(tool.searchKnowledge("x".repeat(257), 5)).contains("256 characters");
        verifyNoInteractions(service);
    }
}
