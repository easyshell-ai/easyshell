package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.common.exception.BusinessException;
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

    private AiChatContinuationService.Row row() {
        return new AiChatContinuationService.Row("c1", "chat_1", 1L, "run-1", "MAIN", "QUESTION",
                "q1", "call-1", "askUser", "RESUMING", 2L, 1, "{}", "fp", "{}", null,
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(5));
    }

    @Test void onlyTheClaimedRecordStartsARun() {
        when(continuations.suspendEnabled()).thenReturn(true);
        when(continuations.claimReady("c1")).thenReturn(row());
        when(chat.resumeChatRun("c1")).thenReturn("run-2");

        assertThat(resumer.tryResume("c1")).isEqualTo("run-2");
        verify(continuations).markResumed("c1");

        when(continuations.claimReady("c1")).thenReturn(null);
        assertThat(resumer.tryResume("c1")).isNull();
        verify(chat, times(1)).resumeChatRun("c1");
    }

    @Test void admissionFailureReturnsTheAnswerToReadyForRetry() {
        when(continuations.suspendEnabled()).thenReturn(true);
        when(continuations.claimReady("c1")).thenReturn(row());
        when(chat.resumeChatRun("c1")).thenThrow(new BusinessException(429, "Chat run capacity reached"));

        assertThat(resumer.tryResume("c1")).isNull();
        verify(continuations).revertToReady("c1");
        verify(continuations, never()).markResumed("c1");
    }

    @Test void staleRevalidationNeverMarksTheRecordResumed() {
        when(continuations.suspendEnabled()).thenReturn(true);
        when(continuations.claimReady("c1")).thenReturn(row());
        when(chat.resumeChatRun("c1")).thenReturn(null);

        assertThat(resumer.tryResume("c1")).isNull();
        verify(continuations, never()).markResumed("c1");
        verify(continuations, never()).revertToReady(anyString());
    }

    @Test void disabledFeatureDoesNothing() {
        when(continuations.suspendEnabled()).thenReturn(false);
        assertThat(resumer.tryResume("c1")).isNull();
        verifyNoInteractions(chat);
    }
}
