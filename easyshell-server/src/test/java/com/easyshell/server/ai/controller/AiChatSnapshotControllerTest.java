package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.orchestrator.PlanConfirmationManager;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSnapshotService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AiChatSnapshotControllerTest {
    private final AiChatService chat = mock(AiChatService.class);
    private final AiChatSnapshotService snapshots = mock(AiChatSnapshotService.class);
    private final AiChatController controller = new AiChatController(chat, mock(AiExecutionService.class),
            mock(PlanConfirmationManager.class), new PlatformOperationConfirmationManager(null),
            mock(AiIterationMessageRepository.class), mock(AiChatSubmissionService.class), snapshots);

    @Test
    void aggregatesOnlyAfterSessionReadAccess() {
        var auth = new UsernamePasswordAuthenticationToken(7L, null, List.of());
        var expected = new AiChatSnapshotService.Snapshot(List.of(), List.of(), List.of(), List.of(), true);
        when(snapshots.snapshot("chat_1", 7L)).thenReturn(expected);

        var response = controller.getSessionSnapshot("chat_1", auth);

        assertThat(response.getCode()).isEqualTo(200);
        assertThat(response.getData()).isSameAs(expected);
        verify(chat).requireSessionOwner("chat_1", 7L);
        verify(snapshots).snapshot("chat_1", 7L);
    }

    @Test
    void ownerFailurePreventsTheProjection() {
        var auth = new UsernamePasswordAuthenticationToken(9L, null, List.of());
        doThrow(new BusinessException(403, "denied")).when(chat).requireSessionOwner("chat_1", 9L);

        assertThatThrownBy(() -> controller.getSessionSnapshot("chat_1", auth))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(403));
        verifyNoInteractions(snapshots);
    }

    @Test
    void endpointRequiresAnAuthenticatedUser() throws Exception {
        var annotation = AiChatController.class
                .getMethod("getSessionSnapshot", String.class, org.springframework.security.core.Authentication.class)
                .getAnnotation(PreAuthorize.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.value()).isEqualTo("hasRole('USER')");
    }
}
