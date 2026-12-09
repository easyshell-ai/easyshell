package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.orchestrator.PlanConfirmationManager;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.AuditLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AiChatPlatformOperationControllerTest {
    private static AiChatController controller(PlatformOperationConfirmationManager operations, AiChatService chat) {
        return new AiChatController(chat, mock(AiExecutionService.class), mock(PlanConfirmationManager.class),
                operations, mock(AiIterationMessageRepository.class), mock(AiChatSubmissionService.class));
    }

    private static Authentication actor(long id) {
        Authentication auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(id);
        return auth;
    }

    private static HttpServletRequest request() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        return request;
    }

    @Test
    void confirmBindsSessionActorAndOperationAndIsSingleUse() {
        AiChatService chat = mock(AiChatService.class);
        var operations = new PlatformOperationConfirmationManager(mock(AuditLogService.class));
        var pending = operations.register("session", 1L, Map.of("action", "ADD_CLUSTER_MEMBERS"));
        var controller = controller(operations, chat);

        assertThat(controller.confirmPlatformOperation("session", pending.id(), actor(1L), request()).getCode()).isEqualTo(200);
        assertThatThrownBy(() -> controller.confirmPlatformOperation("session", pending.id(), actor(1L), request()))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("PLATFORM_OPERATION_NOT_PENDING"));
        verify(chat, times(2)).requireSessionRunnable("session", 1L);
        verifyNoMoreInteractions(chat);
    }

    @Test
    void rejectCannotBePerformedByAnotherActor() {
        AiChatService chat = mock(AiChatService.class);
        var operations = new PlatformOperationConfirmationManager(mock(AuditLogService.class));
        var pending = operations.register("session", 1L, Map.of("action", "DELETE_CLUSTER"));
        var controller = controller(operations, chat);

        assertThatThrownBy(() -> controller.rejectPlatformOperation("session", pending.id(), actor(2L), request()))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("PLATFORM_OPERATION_NOT_PENDING"));
        assertThat(controller.rejectPlatformOperation("session", pending.id(), actor(1L), request()).getCode()).isEqualTo(200);
    }
}
