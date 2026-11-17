package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.orchestrator.PlanConfirmationManager;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiChatPlanDecisionTest {
    private final AiChatService chat = mock(AiChatService.class);
    private final PlanConfirmationManager manager = new PlanConfirmationManager();
    private final AiChatController controller = new AiChatController(chat, mock(AiExecutionService.class), manager,
            mock(AiIterationMessageRepository.class), mock(com.easyshell.server.ai.service.AiChatSubmissionService.class));
    private final Authentication auth = mock(Authentication.class);

    @Test
    void missingAndStaleIdsFailClosedAndOwnerIsChecked() {
        when(auth.getPrincipal()).thenReturn(1L);
        var old = manager.waitForConfirmation("s", 1L,10);
        old.future().cancel(false);
        var current = manager.waitForConfirmation("s", 1L,10);
        assertThatThrownBy(() -> controller.confirmPlan("s", null, auth))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThatThrownBy(() -> controller.confirmPlan("s", new AiChatController.PlanDecisionRequest(old.planId()), auth))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(current.future()).isNotDone();
        verify(chat, times(2)).requireSessionRunnable("s", 1L);
        controller.rejectPlan("s", new AiChatController.PlanDecisionRequest(current.planId()), auth);
        assertThat(current.future().join()).isFalse();
    }

    @Test
    void ownerFailurePreventsDecision() {
        when(auth.getPrincipal()).thenReturn(2L);
        doThrow(new BusinessException(403, "denied")).when(chat).requireSessionRunnable("s", 2L);
        var plan = manager.waitForConfirmation("s", 1L,10);
        assertThatThrownBy(() -> controller.confirmPlan("s", new AiChatController.PlanDecisionRequest(plan.planId()), auth))
                .isInstanceOf(BusinessException.class);
        assertThat(plan.future()).isNotDone();
        plan.future().cancel(false);
    }

    @Test
    void boundGuardPreventsEveryPlanAndCheckpointDecision() {
        when(auth.getPrincipal()).thenReturn(1L);
        doThrow(new BusinessException(409, "Bound session disabled")).when(chat).requireSessionRunnable("s", 1L);
        var plan = manager.waitForConfirmation("s", 1L, 10);
        var checkpoint = manager.waitForStepCheckpoint("s", 0, 1L, 10);
        try {
            var body = new AiChatController.PlanDecisionRequest(plan.planId());
            assertThatThrownBy(() -> controller.confirmPlan("s", body, auth)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> controller.rejectPlan("s", body, auth)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> controller.approveCheckpoint("s", 0, auth)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> controller.rejectCheckpoint("s", 0, auth)).isInstanceOf(BusinessException.class);
            assertThat(plan.future()).isNotDone();
            assertThat(checkpoint).isNotDone();
        } finally {
            plan.future().cancel(false);
            checkpoint.cancel(false);
        }
    }

    @Test
    void traceUsesHistoricalAccessWithoutRunnableGuard() {
        when(auth.getPrincipal()).thenReturn(2L);
        controller.getSessionTrace("s", auth);
        verify(chat).requireSessionOwner("s", 2L);
        verify(chat, never()).requireSessionRunnable(anyString(), anyLong());
    }
}
