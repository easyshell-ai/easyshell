package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.service.EmbeddingModelFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MemoryVectorStoreConfigTest {
    @TempDir Path directory;

    @Test
    void initializedStoreSurvivesContextRestart() {
        Path index = directory.resolve("memory/index.json");
        var model = mock(EmbeddingModelFactory.class);
        when(model.getEmbeddingModel()).thenReturn(new EmbeddingModel() {
            @Override public float[] embed(Document document) { return new float[]{1, 0}; }
            @Override public EmbeddingResponse call(EmbeddingRequest request) {
                return new EmbeddingResponse(IntStream.range(0, request.getInstructions().size())
                        .mapToObj(i -> new Embedding(new float[]{1, 0}, i)).toList());
            }
        });
        try (var context = context(index, model)) {
            context.getBean(VectorStore.class).add(List.of(new Document("reviewed summary")));
        }
        assertThat(index).exists();
        try (var context = context(index, model)) {
            assertThat(context.getBean(VectorStore.class).similaritySearch("reviewed summary"))
                    .extracting(Document::getText).containsExactly("reviewed summary");
        }
    }

    @Test
    void closingAnUnusedContextDoesNotResolveEmbeddings() {
        Path index = directory.resolve("unused.json");
        var model = mock(EmbeddingModelFactory.class);
        context(index, model).close();
        assertThat(index).doesNotExist();
        verifyNoInteractions(model);
    }

    private AnnotationConfigApplicationContext context(Path index, EmbeddingModelFactory model) {
        var config = mock(AgenticConfigService.class);
        when(config.get("ai.memory.vector-store-path", "data/memory-vectors.json")).thenReturn(index.toString());
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(AgenticConfigService.class, () -> config);
        context.registerBean(EmbeddingModelFactory.class, () -> model);
        context.register(MemoryVectorStoreConfig.class);
        context.refresh();
        return context;
    }
}
