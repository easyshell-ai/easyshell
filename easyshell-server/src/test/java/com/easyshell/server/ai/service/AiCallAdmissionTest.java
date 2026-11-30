package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiCallAdmissionTest {
    @Test void retainedModelChecksEveryCallAndEverySubscriptionButDoesNotCancelAdmittedStream() {
        var enabled = new AtomicBoolean(true);
        var repository = repository(enabled);
        var delegate = mock(ChatModel.class);
        var response = new ChatResponse(List.of());
        var sink = Sinks.many().unicast().<ChatResponse>onBackpressureBuffer();
        when(delegate.stream(any(Prompt.class))).thenReturn(sink.asFlux());
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        var guarded = new AiCallAdmission(repository).guard(delegate);
        Prompt prompt = new Prompt("synthetic prompt");
        assertSame(response, guarded.call(prompt));
        var delayed = guarded.stream(prompt);
        enabled.set(false);
        assertThrows(BusinessException.class, () -> guarded.call(prompt));
        assertThrows(BusinessException.class, delayed::blockLast);
        verify(delegate, never()).stream(any(Prompt.class));
        enabled.set(true);
        var received = new java.util.ArrayList<ChatResponse>();
        delayed.subscribe(received::add);
        enabled.set(false);
        sink.tryEmitNext(response); sink.tryEmitComplete();
        assertEquals(List.of(response), received);
        assertThrows(BusinessException.class, delayed::blockLast);
        verify(delegate, times(1)).stream(prompt);
        verify(delegate, times(1)).call(prompt);
    }

    @Test void retainedEmbeddingCannotBypassSwitchThroughDocumentOrRequest() {
        var enabled = new AtomicBoolean(true);
        var delegate = mock(EmbeddingModel.class);
        var guarded = new AiCallAdmission(repository(enabled)).guard(delegate);
        var document = new Document("synthetic document");
        guarded.embed(document);
        enabled.set(false);
        assertThrows(BusinessException.class, () -> guarded.embed(document));
        assertThrows(BusinessException.class, () -> guarded.call(new EmbeddingRequest(List.of("synthetic"), null)));
        assertThrows(BusinessException.class, () -> guarded.embed("synthetic"));
        verify(delegate, times(1)).embed(document);
        verify(delegate, never()).call(any());
    }

    @Test void missingSwitchRowUsesTheEnabledDefault() {
        var repository = mock(SystemConfigRepository.class);
        when(repository.findByConfigKey("ai.enabled")).thenReturn(Optional.empty());
        var delegate = mock(ChatModel.class);
        var response = new ChatResponse(List.of());
        when(delegate.call(any(Prompt.class))).thenReturn(response);
        var guarded = new AiCallAdmission(repository).guard(delegate);
        assertSame(response, guarded.call(new Prompt("synthetic prompt")));
    }

    static SystemConfigRepository repository(AtomicBoolean enabled) {
        var repository = mock(SystemConfigRepository.class);
        when(repository.findByConfigKey("ai.enabled")).thenAnswer(ignored -> {
            var row = new SystemConfig(); row.setConfigValue(Boolean.toString(enabled.get())); return Optional.of(row);
        });
        return repository;
    }
}
