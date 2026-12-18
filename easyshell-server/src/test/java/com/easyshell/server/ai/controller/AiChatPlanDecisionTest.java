package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AiChatPlanDecisionTest {
    @Test void traceUsesHistoricalAccessWithoutRunnableGuard() {
        var chat = mock(AiChatService.class);
        var iterations = mock(AiIterationMessageRepository.class);
        var controller = new AiChatController(chat, null, null, iterations, null);
        var auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(2L);
        controller.getSessionTrace("s", auth);
        var order = inOrder(chat, iterations);
        order.verify(chat).requireSessionOwner("s", 2L);
        order.verify(iterations).findBySessionIdOrderByCreatedAtAsc("s");
        verify(chat, never()).requireSessionRunnable(anyString(), anyLong());
    }

    @Test void historicalControlsCheckActorAndNeverResumeThePlan() {
        var chat = mock(AiChatService.class);
        var controller = new AiChatController(chat, null, null, null);
        var auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(7L);
        assertThatThrownBy(() -> controller.retiredPlanDecision("s", auth))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        org.assertj.core.api.Assertions.assertThat(error.getCode()).isEqualTo(409));
        verify(chat).requireSessionRunnable("s", 7L);
        verifyNoMoreInteractions(chat);
    }
}
