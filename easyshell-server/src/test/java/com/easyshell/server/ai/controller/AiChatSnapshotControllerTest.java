package com.easyshell.server.ai.controller;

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
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AiChatSnapshotControllerTest {
    private final AiChatService chat = mock(AiChatService.class);
    private final AiChatSnapshotService snapshots = mock(AiChatSnapshotService.class);
    private final AiChatController controller = new AiChatController(chat, mock(AiExecutionService.class),
            new PlatformOperationConfirmationManager(null),
            mock(AiIterationMessageRepository.class), mock(AiChatSubmissionService.class), snapshots);

    @Test
    void aggregatesOnlyAfterSessionReadAccess() {
        var auth = new UsernamePasswordAuthenticationToken(7L, null, List.of());
        var expected = new AiChatSnapshotService.Snapshot(List.of(), List.of(), List.of(), List.of(), true, null, false);
        when(snapshots.snapshot("chat_1", 7L)).thenReturn(expected);

        var response = controller.getSessionSnapshot("chat_1", auth);

        assertThat(response.getCode()).isEqualTo(200);
        assertThat(response.getData()).isSameAs(expected);
        verify(chat).requireSessionOwner("chat_1", 7L);
        verify(snapshots).snapshot("chat_1", 7L);
    }

    @Test
    void defaultIncludesWorkAndOptOutOmitsTheFieldRatherThanClearingIt() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var auth = new UsernamePasswordAuthenticationToken(7L, null, List.of());
        var path = "/api/v1/ai/chat/sessions/chat_1/snapshot";
        when(snapshots.snapshot("chat_1", 7L)).thenReturn(
                new AiChatSnapshotService.Snapshot(List.of(), List.of(), List.of(), List.of(), false,
                        com.easyshell.server.ai.model.vo.AiChatSessionVO.OpsSession.INCIDENT, false));
        when(snapshots.snapshot("chat_1", 7L, false)).thenReturn(
                new AiChatSnapshotService.Snapshot(List.of(), List.of(), List.of(), null, true, null, false));

        mvc.perform(get(path).principal(auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.opsSession").value("INCIDENT"))
                .andExpect(jsonPath("$.data.workStates").isArray());
        mvc.perform(get(path).principal(auth).param("includeWork", "false")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workStates").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.securityInvestigation").value(true));
        verify(chat, times(2)).requireSessionOwner("chat_1", 7L);
    }

    @Test
    void ownerFailurePreventsTheProjection() {
        var auth = new UsernamePasswordAuthenticationToken(9L, null, List.of());
        doThrow(new BusinessException(403, "denied")).when(chat).requireSessionOwner("chat_1", 9L);

        assertThatThrownBy(() -> controller.getSessionSnapshot("chat_1", auth))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(403));
        assertThatThrownBy(() -> controller.getSessionSnapshot("chat_1", false, auth))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(snapshots);
    }

    @Test
    void endpointRequiresAnAuthenticatedUser() throws Exception {
        var annotation = AiChatController.class
                .getMethod("getSessionSnapshot", String.class, boolean.class, Authentication.class)
                .getAnnotation(PreAuthorize.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.value()).isEqualTo("hasRole('USER')");
    }
}
