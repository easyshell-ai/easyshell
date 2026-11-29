package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.orchestrator.PlanConfirmationManager;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSnapshotService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.AiExecutionService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AiChatControllerSteerTest {
    private final AiChatService chat = mock(AiChatService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AiChatController(
            chat, mock(AiExecutionService.class), mock(PlanConfirmationManager.class),
            mock(PlatformOperationConfirmationManager.class), mock(AiIterationMessageRepository.class),
            mock(AiChatSubmissionService.class), mock(AiChatSnapshotService.class))).build();
    private final UsernamePasswordAuthenticationToken auth =
            new UsernamePasswordAuthenticationToken(9L, null);

    @Test
    void oldMessageOnlyBodyStillParsesAndReturnsTheActualDelivery() throws Exception {
        when(chat.steer(eq("chat_1"), eq(9L), any(AiChatRequest.class), any()))
                .thenReturn(new AiChatQueueItemVO(12L, "chat_1", "hello", "PENDING", "queue", 0, null, null));

        mvc.perform(post("/api/v1/ai/chat/sessions/chat_1/steer")
                        .principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hello\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(12))
                .andExpect(jsonPath("$.data.delivery").value("queue"));

        verify(chat).steer(eq("chat_1"), eq(9L), any(AiChatRequest.class), any());
    }
}
