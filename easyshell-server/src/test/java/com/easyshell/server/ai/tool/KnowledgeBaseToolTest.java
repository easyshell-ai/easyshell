package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.knowledge.KnowledgeBaseService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import org.mockito.ArgumentCaptor;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("Knowledge base search and built-in English fallback")
class KnowledgeBaseToolTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<VectorStore> noVectorStore() {
        ObjectProvider<VectorStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    @Test
    void answersPlatformQuestionsWithoutEmbeddingConfiguration() {
        var tool = new KnowledgeBaseTool(noVectorStore(), mock(KnowledgeBaseService.class));

        assertThat(tool.searchKnowledge("workflow publish", 5))
                .contains("built-in platform index")
                .contains("Workflows, tasks and approvals")
                .contains("validate");

        assertThat(tool.searchKnowledge("security scan pdf", 5))
                .contains("Security investigations")
                .contains("terminal scan status");
    }

    @Test
    void emptyVectorResultsAlsoReturnBuiltinEnglishIndex() {
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        @SuppressWarnings("unchecked")
        ObjectProvider<VectorStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(vectorStore);

        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.search(eq(7L), eq("operations"), eq("model default provider"), isNull(), anyInt()))
                .thenReturn(List.of());
        var tool = new KnowledgeBaseTool(provider, service).forContext(7L, "operations");

        assertThat(tool.searchKnowledge("model default provider", 3))
                .contains("built-in platform index")
                .contains("Model discovery enables new models by default");
    }

    @Test
    void scopedToolSearchesAccessibleCustomKnowledgeBeforeFallback() {
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.search(eq(7L), eq("operations"), eq("hosts"), isNull(), anyInt()))
                .thenReturn(List.of(new KnowledgeBaseService.SearchHit(
                        "kb_team", "Team runbook", "kbe_1", "Host onboarding",
                        "When adding a new host", "Use addHost with an uploaded key.", 12)));

        var tool = new KnowledgeBaseTool(noVectorStore(), service)
                .forContext(7L, "operations");

        assertThat(tool.searchKnowledge("hosts", 5))
                .contains("Team runbook")
                .contains("Host onboarding")
                .contains("Use addHost");
    }

    @Test
    void vectorFallbackIsFilteredAndPostCheckedByOwner() {
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                new Document("other", "other user private summary", Map.of("userId", "8")),
                new Document("mine", "my summary", Map.of("userId", "7"))));
        @SuppressWarnings("unchecked")
        ObjectProvider<VectorStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(vectorStore);
        KnowledgeBaseService service = mock(KnowledgeBaseService.class);
        when(service.search(eq(7L), eq("operations"), eq("summary"), isNull(), anyInt()))
                .thenReturn(List.of());

        String result = new KnowledgeBaseTool(provider, service)
                .forContext(7L, "operations")
                .searchKnowledge("summary", 5);

        assertThat(result).contains("my summary").doesNotContain("other user private summary");
        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        org.mockito.Mockito.verify(vectorStore).similaritySearch(request.capture());
        assertThat(request.getValue().hasFilterExpression()).isTrue();
        assertThat(request.getValue().getFilterExpression().toString()).contains("userId").contains("7");
    }

    @Test
    void blankQueryIsRejectedBeforeAnyLookup() {
        var tool = new KnowledgeBaseTool(noVectorStore(), mock(KnowledgeBaseService.class));
        assertThat(tool.searchKnowledge("  ", 5)).contains("Search query is required");
    }
}
