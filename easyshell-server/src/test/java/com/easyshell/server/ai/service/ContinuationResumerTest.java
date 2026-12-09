package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ContinuationResumerTest {
    private final AiChatContinuationService continuations = mock(AiChatContinuationService.class);
    private final AiChatService chat = mock(AiChatService.class);
    private final ContinuationResumer resumer = new ContinuationResumer(continuations, chat);

    @BeforeEach void startup() {
        resumer.onStartup();
    }

    private AiChatContinuationService.Row row() {
        return new AiChatContinuationService.Row("c1", "chat_1", 1L, "run-1", "MAIN", "QUESTION",
                "q1", "call-1", "askUser", "RESUMING", 2L, 1, "{}", "fp", "{}", null,
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(5));
    }

    @Test void onlyTheClaimedRecordStartsARun() {
        var claim = row();
        when(continuations.claimReady("c1")).thenReturn(claim);
        when(chat.resumeChatRun(claim)).thenReturn("run-2");

        assertThat(resumer.tryResume("c1")).isEqualTo("run-2");

        when(continuations.claimReady("c1")).thenReturn(null);
        assertThat(resumer.tryResume("c1")).isNull();
        verify(chat, times(1)).resumeChatRun(claim);
        verify(continuations, never()).revertToReady(any());
    }

    @Test void admissionFailureReturnsTheAnswerToReadyForRetry() {
        var claim = row();
        when(continuations.claimReady("c1")).thenReturn(claim);
        when(chat.resumeChatRun(claim)).thenThrow(new BusinessException(429, "Chat run capacity reached"));
        when(continuations.revertToReady(claim)).thenReturn(true);

        assertThat(resumer.tryResume("c1")).isNull();
        verify(continuations).revertToReady(claim);
    }

    @Test void staleRevalidationDoesNotRequeueTheClaim() {
        var claim = row();
        when(continuations.claimReady("c1")).thenReturn(claim);
        when(chat.resumeChatRun(claim)).thenReturn(null);

        assertThat(resumer.tryResume("c1")).isNull();
        verify(continuations, never()).revertToReady(any());
    }


}
