package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import reactor.core.publisher.Flux;

/** Checks new invocations, not model acquisition. Already admitted work is not cancelled. */
public final class AiCallAdmission {
    private final SystemConfigRepository repository;

    public AiCallAdmission(SystemConfigRepository repository) { this.repository = repository; }

    public void requireEnabled() {
        // Missing rows mean the enabled default, not an implicit opt-out. Only an
        // explicit false disables new calls.
        if (repository.findByConfigKey("ai.enabled").map(SystemConfig::getConfigValue)
                .filter("false"::equalsIgnoreCase).isPresent()) {
            throw new BusinessException(503, "AI is disabled (ai.enabled)");
        }
    }

    public ChatModel guard(ChatModel delegate) {
        return new ChatModel() {
            @Override public ChatResponse call(Prompt prompt) {
                requireEnabled();
                return delegate.call(prompt);
            }
            @Override public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.defer(() -> {
                    requireEnabled();
                    return delegate.stream(prompt);
                });
            }
            @Override public ChatOptions getDefaultOptions() { return delegate.getDefaultOptions(); }
        };
    }

    public EmbeddingModel guard(EmbeddingModel delegate) {
        return new EmbeddingModel() {
            @Override public EmbeddingResponse call(EmbeddingRequest request) {
                requireEnabled();
                return delegate.call(request);
            }
            @Override public float[] embed(Document document) {
                requireEnabled();
                return delegate.embed(document);
            }
            @Override public int dimensions() {
                requireEnabled();
                return delegate.dimensions();
            }
        };
    }
}
