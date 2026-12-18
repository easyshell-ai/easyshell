package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSnapshotService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.config.WebMvcConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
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
    private final MockMvc mvc = api();
    private final UsernamePasswordAuthenticationToken auth =
            new UsernamePasswordAuthenticationToken(9L, null);

    private MockMvc api() {
        var converters = new java.util.ArrayList<HttpMessageConverter<?>>();
        new WebMvcConfig(null).extendMessageConverters(converters);
        return MockMvcBuilders.standaloneSetup(new AiChatController(
                        chat, mock(AiExecutionService.class), mock(PlatformOperationConfirmationManager.class), mock(AiIterationMessageRepository.class),
                        mock(AiChatSubmissionService.class), mock(AiChatSnapshotService.class)))
                .setMessageConverters(converters.toArray(HttpMessageConverter[]::new)).build();
    }

    @Test
    void generationIsBoundToTheAuthenticatedRequestRatherThanUserJson() throws Exception {
        String key = java.util.UUID.randomUUID().toString();
        mvc.perform(post("/api/v1/ai/chat/sessions/chat_1/steer").principal(auth)
                        .requestAttr(com.easyshell.server.security.JwtAuthenticationFilter.ATTR_SESSION_GENERATION, 42L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deliveryKey\":\"" + key + "\",\"expectedRunId\":\"run-A\","
                                + "\"deliveryGeneration\":333,\"message\":\"hello\"}"))
                .andExpect(status().isOk());
        verify(chat).steer(eq("chat_1"), eq(9L), org.mockito.ArgumentMatchers.argThat(body ->
                key.equals(body.getDeliveryKey()) && "run-A".equals(body.getExpectedRunId())
                        && Long.valueOf(42).equals(body.getDeliveryGeneration())), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "false", "123", "\" \"",
            "\"01234567890123456789012345678901234567890123456789012345678901234\""})
    void malformedRunExpectationCannotBecomeAnUntargetedOffer(String token) throws Exception {
        mvc.perform(post("/api/v1/ai/chat/sessions/chat_1/steer").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deliveryKey\":\"" + java.util.UUID.randomUUID() + "\","
                                + "\"expectedRunId\":" + token + ",\"message\":\"hello\"}"))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(chat);
    }

    @Test
    void runExpectationCannotBypassTheDirectRunDeliveryKeyGuard() throws Exception {
        mvc.perform(post("/api/v1/ai/chat/runs").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRunId\":\"run-A\",\"message\":\"hello\"}"))
                .andExpect(status().isBadRequest());
    }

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
