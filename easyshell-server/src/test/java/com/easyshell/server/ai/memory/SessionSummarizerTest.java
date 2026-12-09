package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.learning.SopExtractor;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.service.ChatModelFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("SessionSummarizer — session summary generation")
class SessionSummarizerTest {

    @Mock private AiChatMessageRepository messageRepository;
    @Mock private AiSessionSummaryRepository summaryRepository;
    @Mock private AiChatSessionRepository sessionRepository;
    @Mock private ChatModelFactory chatModelFactory;
    @Mock private AgenticConfigService configService;
    @Mock private SopExtractor sopExtractor;
    @Mock private AiBackgroundTasks backgroundTasks;

    private SessionSummarizer summarizer;

    @BeforeEach
    void setUp() {
        summarizer = new SessionSummarizer(
                messageRepository, summaryRepository, sessionRepository,
                chatModelFactory, configService, sopExtractor,
                new com.easyshell.server.ai.security.AiSessionAccess(sessionRepository,
                        mock(com.easyshell.server.security.LiteUserAccess.class)),
                 new com.easyshell.server.ai.security.AiLegacySessionWriter(sessionRepository, messageRepository),
                 backgroundTasks);
        lenient().when(backgroundTasks.submit(anyString(), anyString(), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(2).run();
            return true;
        });
        AiChatSession source = new AiChatSession();
        source.setUserId(1L);
        lenient().when(sessionRepository.findById("session-1")).thenReturn(java.util.Optional.of(source));
    }

    @Test
    void rebuildIndexesExistingSummariesForTheRequestingUserWithoutCallingChat() {
        var store = mock(VectorStore.class);
        ReflectionTestUtils.setField(summarizer, "vectorStore", store);
        when(configService.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        var existing = new AiSessionSummary();
        existing.setId(27L);
        existing.setUserId(1L);
        existing.setSessionId("existing-session");
        existing.setSummary("Already saved experience");
        when(summaryRepository.findByUserIdAndIdGreaterThanOrderByIdAsc(eq(1L), eq(0L), any()))
                .thenReturn(List.of(existing));
        when(summaryRepository.assignMissingEmbeddingId(1L, 27L, "experience-27")).thenReturn(1);

        assertThat(summarizer.rebuildIndex(1L)).isTrue();

        verify(store).add(argThat(documents -> documents.size() == 1
                && "experience-27".equals(documents.get(0).getId())
                && "1".equals(documents.get(0).getMetadata().get("userId"))
                && "Already saved experience".equals(documents.get(0).getText())));
        verifyNoInteractions(chatModelFactory);
    }

    @Test
    void overlappingTriggersForSameSession_doNotRepeatBackgroundWork() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        when(summaryRepository.existsBySessionId("session-1")).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timed out");
            return true;
        });

        CompletableFuture<Void> first = CompletableFuture.runAsync(() ->
                summarizer.summarizeSession("session-1", 1L));
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            summarizer.summarizeSession("session-1", 1L);
            verify(summaryRepository, times(1)).existsBySessionId("session-1");
        } finally {
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
        }
        verifyNoInteractions(chatModelFactory);
    }

    @Test
    void failedTrigger_releasesSessionForLaterAttempt() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        when(summaryRepository.existsBySessionId("session-1"))
                .thenThrow(new IllegalStateException("repository unavailable"))
                .thenReturn(true);

        summarizer.summarizeSession("session-1", 1L);
        summarizer.summarizeSession("session-1", 1L);

        verify(summaryRepository, times(2)).existsBySessionId("session-1");
    }

    @Test
    void summaryIsSavedEvenWhenEmbeddingFails() {
        when(configService.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(configService.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(1);
        when(configService.getInt("ai.memory.summary-input-max-chars", 8000)).thenReturn(8000);
        var message = new AiChatMessage();
        message.setRole("user");
        message.setContent("Verify the baseline");
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc("session-1")).thenReturn(List.of(message));

        var session = new AiChatSession();
        session.setUserId(1L);
        when(sessionRepository.findByIdForUpdate("session-1")).thenReturn(java.util.Optional.of(session));
        var model = mock(org.springframework.ai.chat.model.ChatModel.class);
        var response = mock(org.springframework.ai.chat.model.ChatResponse.class, RETURNS_DEEP_STUBS);
        when(chatModelFactory.getChatModel(null)).thenReturn(model);
        when(model.call(any(org.springframework.ai.chat.prompt.Prompt.class))).thenReturn(response);
        when(response.getResult().getOutput().getText()).thenReturn("{\"summary\":\"Saved experience\"}");

        var store = mock(VectorStore.class);
        ReflectionTestUtils.setField(summarizer, "vectorStore", store);
        doThrow(new IllegalStateException("Embedding unavailable")).when(store).add(anyList());
        summarizer.summarizeSession("session-1", 1L);

        var writes = inOrder(summaryRepository, store);
        writes.verify(summaryRepository).save(argThat(summary -> "Saved experience".equals(summary.getSummary())));
        writes.verify(store).add(anyList());
        assertThat(session.getSummaryGenerated()).isTrue();
    }

    @Test
    void disabledMemory_skips() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(false);
        summarizer.summarizeSession("session-1", 1L);
        verify(messageRepository, never()).findBySessionIdOrderByCreatedAtAsc(any());
    }

    @Test
    void alreadySummarized_skips() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        when(summaryRepository.existsBySessionId("session-1")).thenReturn(true);
        summarizer.summarizeSession("session-1", 1L);
        verify(messageRepository, never()).findBySessionIdOrderByCreatedAtAsc(any());
    }

    @Test
    void tooFewMessages_skips() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        when(summaryRepository.existsBySessionId("session-1")).thenReturn(false);
        when(configService.getInt(eq("ai.memory.min-messages-for-summary"), anyInt())).thenReturn(3);

        AiChatMessage msg1 = new AiChatMessage();
        msg1.setRole("user");
        msg1.setContent("hello");
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc("session-1")).thenReturn(List.of(msg1));

        summarizer.summarizeSession("session-1", 1L);
        verify(chatModelFactory, never()).getChatModel(any());
    }

    @Test
    void exceptionInSummarization_doesNotPropagate() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        when(summaryRepository.existsBySessionId("session-1")).thenReturn(false);
        when(configService.getInt(eq("ai.memory.min-messages-for-summary"), anyInt())).thenReturn(1);

        AiChatMessage msg1 = new AiChatMessage();
        msg1.setRole("user");
        msg1.setContent("test message");
        AiChatMessage msg2 = new AiChatMessage();
        msg2.setRole("assistant");
        msg2.setContent("response");
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc("session-1")).thenReturn(List.of(msg1, msg2));

        when(configService.getInt(eq("ai.memory.summary-input-max-chars"), anyInt())).thenReturn(8000);
        when(chatModelFactory.getChatModel(any())).thenThrow(new RuntimeException("LLM unavailable"));

        summarizer.summarizeSession("session-1", 1L);
        verify(summaryRepository, never()).save(any(AiSessionSummary.class));
    }

    @Test
    void boundSessionCannotReadMessagesOrGenerateMemory() {
        AiChatSession bound = new AiChatSession();
        bound.setResourceAgentId("resource-1");
        when(sessionRepository.findById("session-1")).thenReturn(java.util.Optional.of(bound));
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        summarizer.summarizeSession("session-1", 1L);
        verifyNoInteractions(messageRepository, summaryRepository, chatModelFactory, sopExtractor);
        verify(sessionRepository, never()).save(any());
    }

    @Test
    void archivedSessionCannotGenerateMemory() {
        AiChatSession archived = new AiChatSession();
        archived.setArchivedAt(java.time.LocalDateTime.now());
        when(sessionRepository.findById("session-1")).thenReturn(java.util.Optional.of(
                archived));
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        summarizer.summarizeSession("session-1", 1L);
        verifyNoInteractions(messageRepository, summaryRepository, chatModelFactory, sopExtractor);
    }

    @Test void sessionArchivedDuringModelCallCannotCommitSummary() {
        when(configService.getBoolean(eq("ai.memory.enabled"), anyBoolean())).thenReturn(true);
        when(configService.getInt(eq("ai.memory.min-messages-for-summary"), anyInt())).thenReturn(1);
        when(configService.getInt(eq("ai.memory.summary-input-max-chars"), anyInt())).thenReturn(8000);
        AiChatMessage message = new AiChatMessage(); message.setRole("user"); message.setContent("hello");
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc("session-1")).thenReturn(List.of(message));
        var model = mock(org.springframework.ai.chat.model.ChatModel.class);
        when(chatModelFactory.getChatModel(null)).thenReturn(model);
        var response = mock(org.springframework.ai.chat.model.ChatResponse.class, RETURNS_DEEP_STUBS);
        when(response.getResult().getOutput().getText()).thenReturn("{\"summary\":\"test\",\"outcome\":\"SUCCESS\"}");
        when(model.call(any(org.springframework.ai.chat.prompt.Prompt.class))).thenAnswer(call -> {
            AiChatSession archived = new AiChatSession();
            archived.setArchivedAt(java.time.LocalDateTime.now());
            when(sessionRepository.findByIdForUpdate("session-1")).thenReturn(java.util.Optional.of(
                    archived));
            return response;
        });
        summarizer.summarizeSession("session-1", 1L);
        verify(summaryRepository, never()).save(any());
        verify(sessionRepository, never()).save(any());
        verifyNoInteractions(sopExtractor);
    }
}
