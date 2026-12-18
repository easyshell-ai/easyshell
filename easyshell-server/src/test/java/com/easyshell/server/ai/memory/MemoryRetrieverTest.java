package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("MemoryRetriever — long-term memory retrieval")
class MemoryRetrieverTest {

    @Mock
    private VectorStore vectorStore;
    @Mock
    private AiSessionSummaryRepository summaryRepository;
    @Mock
    private AgenticConfigService configService;
    @Mock
    private SessionLessonStore lessons;

    private MemoryRetriever retriever;

    @BeforeEach
    void setUp() {
        retriever = new MemoryRetriever(summaryRepository, configService, lessons);
        ReflectionTestUtils.setField(retriever, "vectorStore", vectorStore);
    }

    private void enableMemory() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        lenient().when(summaryRepository.existsByUserId(anyLong())).thenReturn(true);
        lenient().when(summaryRepository.findByUserIdAndEmbeddingIdIn(anyLong(), anyCollection()))
                .thenReturn(List.of());
        lenient().when(configService.getInt(eq("ai.memory.retrieval-top-k"), anyInt())).thenReturn(5);
        lenient().when(configService.getDouble(eq("ai.memory.similarity-threshold"), anyDouble())).thenReturn(0.7);
        lenient().when(configService.getDouble(eq("ai.memory.token-budget-ratio"), anyDouble())).thenReturn(0.15);
    }

    @Test
    void disabledMemory_returnsNull() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(false);
        assertThat(retriever.retrieveRelevantMemory(1L, "test")).isNull();
    }

    @Test
    void nullMessage_returnsNull() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        assertThat(retriever.retrieveRelevantMemory(1L, null)).isNull();
    }

    @Test
    void blankMessage_returnsNull() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        assertThat(retriever.retrieveRelevantMemory(1L, "   ")).isNull();
    }

    @Test
    void emptyMemoryStore_doesNotRequestQueryEmbedding() {
        enableMemory();
        when(summaryRepository.existsByUserId(1L)).thenReturn(false);

        assertThat(retriever.retrieveRelevantMemory(1L, "restart nginx")).isNull();
        verifyNoInteractions(vectorStore);
    }

    @Test
    void noResults_returnsNull() {
        enableMemory();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        assertThat(retriever.retrieveRelevantMemory(1L, "restart nginx")).isNull();
    }

    @Test
    void withdrawnAndNoLongerMatchingCandidatesDoNotConsumeTheResultLimit() {
        enableMemory();
        when(configService.getInt("ai.memory.retrieval-top-k", 5)).thenReturn(1);
        var withdrawn = summary(null, "first", "needle");
        var revised = summary(null, "second", "needle");
        var valid = summary(null, "third", "summary");
        var page = List.of(withdrawn, revised, valid);
        for (int i = 0; i < page.size(); i++) {
            page.get(i).setId(i + 1L);
            page.get(i).setUserId(1L);
        }
        when(summaryRepository.findByUserIdAndIdGreaterThanOrderByIdAsc(eq(1L), eq(0L), any())).thenReturn(page);
        when(lessons.textCandidates(1L, page, List.of("needle"))).thenReturn(Set.of(1L, 2L, 3L));
        when(lessons.ownerBlocks(withdrawn)).thenReturn(List.of());
        when(lessons.ownerBlocks(revised)).thenReturn(List.of("revised content"));
        when(lessons.ownerBlocks(valid)).thenReturn(List.of("unrelated", "current NEEDLE"));

        assertThat(retriever.retrieveRelevantMemory(1L, "Needle")).contains("third", "current NEEDLE")
                .doesNotContain("first", "second", "revised content", "unrelated");
        verifyNoInteractions(vectorStore);
    }

    @Test
    void memoriesFromAnotherUserAreNotVisible() {
        enableMemory();

        Document ownDoc = new Document("emb-1", "own session about nginx", Map.of("userId", "1"));
        Document otherDoc = new Document("emb-2", "other account secret about mysql", Map.of("userId", "2"));
        AiSessionSummary own = summary("emb-1", "own-session", "restarted nginx on host-a");
        when(lessons.ownerBlocks(own)).thenReturn(List.of(own.getSummary()));

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(ownDoc, otherDoc));
        when(summaryRepository.findByUserIdAndEmbeddingIdIn(eq(1L), anyCollection()))
                .thenReturn(List.of(own));

        String result = retriever.retrieveRelevantMemory(1L, "nginx issue");

        assertThat(result).contains("own-session").contains("restarted nginx")
                .doesNotContain("other-session", "other account secret");
        verify(summaryRepository).findByUserIdAndEmbeddingIdIn(eq(1L), anyCollection());
    }

    @Test
    void vectorSearchIsFilteredToTheRequestingUser() {
        enableMemory();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        assertThat(retriever.retrieveRelevantMemory(7L, "restart nginx")).isNull();

        org.mockito.ArgumentCaptor<SearchRequest> request = org.mockito.ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(request.capture());
        assertThat(request.getValue().getFilterExpression().toString()).contains("userId", "7");
    }

    private static AiSessionSummary summary(String embeddingId, String sessionId, String text) {
        AiSessionSummary summary = new AiSessionSummary();
        summary.setEmbeddingId(embeddingId);
        summary.setSessionId(sessionId);
        summary.setSummary(text);
        return summary;
    }

    @Test
    void batchesSummaryLookupForAllVectorHits() {
        enableMemory();

        List<Document> docs = List.of(
                new Document("emb-1", "one", Map.of()),
                new Document("emb-2", "two", Map.of()),
                new Document("emb-3", "three", Map.of()),
                new Document("emb-4", "four", Map.of()),
                new Document("emb-5", "five", Map.of()));
        AiSessionSummary summary = summary("emb-3", "session-3", "restarted nginx on host-a");
        when(lessons.ownerBlocks(summary)).thenReturn(List.of(summary.getSummary()));
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(docs);
        when(summaryRepository.findByUserIdAndEmbeddingIdIn(anyLong(), anyCollection()))
                .thenReturn(List.of(summary));

        String result = retriever.retrieveRelevantMemory(1L, "nginx issue");

        verify(summaryRepository, times(1)).findByUserIdAndEmbeddingIdIn(anyLong(), anyCollection());
        assertThat(result).contains("session-3").contains("restarted nginx on host-a").doesNotContain("one");
    }
}
