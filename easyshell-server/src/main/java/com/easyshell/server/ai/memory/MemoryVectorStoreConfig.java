package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.service.EmbeddingModelFactory;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

@Slf4j
@Configuration
public class MemoryVectorStoreConfig {

    private record OpenStore(SimpleVectorStore store, Path path) { }

    private volatile OpenStore openStore;

    @Bean
    @Lazy
    @ConditionalOnProperty(name = "ai.memory.enabled", havingValue = "true", matchIfMissing = true)
    public VectorStore memoryVectorStore(EmbeddingModelFactory embeddingModelFactory,
                                         AgenticConfigService configService) {
        try {
            EmbeddingModel embeddingModel = embeddingModelFactory.getEmbeddingModel();
            String storePath = configService.get("ai.memory.vector-store-path", "data/memory-vectors.json");
            Path path = Path.of(storePath).toAbsolutePath();

            SimpleVectorStore vectorStore = SimpleVectorStore.builder(embeddingModel).build();

            if (Files.exists(path)) {
                try {
                    vectorStore.load(path.toFile());
                    log.info("Loaded memory vector store from: {}", storePath);
                } catch (Exception e) {
                    log.warn("Failed to load vector store from {}, starting fresh: {}", storePath, e.getMessage());
                }
            } else {
                log.info("No existing vector store file at {}, starting empty", storePath);
            }

            openStore = new OpenStore(vectorStore, path);
            return vectorStore;
        } catch (Exception e) {
            log.error("Failed to initialize the semantic memory index: {}", e.getMessage());
            throw e;
        }
    }

    @PreDestroy
    void save() {
        // Closing an unused context must not initialize an optional Embedding model.
        OpenStore initialized = openStore;
        if (initialized == null) return;
        Path path = initialized.path();
        try {
            Files.createDirectories(path.getParent());
            Path temporary = Files.createTempFile(path.getParent(), "memory-vectors-", ".json");
            try {
                initialized.store().save(temporary.toFile());
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                }
                log.info("Saved memory vector store to: {}", path);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (Exception e) {
            log.error("Failed to save vector store to {}: {}", path, e.getMessage());
        }
    }
}
