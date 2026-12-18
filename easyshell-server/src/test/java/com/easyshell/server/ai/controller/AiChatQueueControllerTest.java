package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.dto.AiChatRequest.CancelQuestion;
import com.easyshell.server.ai.model.vo.AiChatQueueSendNowResult;
import com.easyshell.server.ai.service.AiChatQueueService;
import com.easyshell.server.config.WebMvcConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AiChatQueueControllerTest {
    private final AiChatQueueService queue = mock(AiChatQueueService.class);
    private final MockMvc mvc = api();
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(9L, null);

    private MockMvc api() {
        var converters = new java.util.ArrayList<HttpMessageConverter<?>>();
        new WebMvcConfig(null).extendMessageConverters(converters);
        return MockMvcBuilders.standaloneSetup(new AiChatQueueController(queue))
                .setMessageConverters(converters.toArray(HttpMessageConverter[]::new)).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "1234", "\"invalid\"", "\"1-1-1-1-1\"", "null"})
    void deliveryKeyRequiresAUuidString(String token) throws Exception {
        mvc.perform(post("/api/v1/ai/chat/queue").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"deliveryKey\":" + token + "}"))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(queue);
    }

    @Test
    void busySendNowReturns202AndKeepsTheQueuedActionResult() throws Exception {
        when(queue.sendNow(12L, 9L)).thenReturn(AiChatQueueSendNowResult.queuedAfterRun(12L, "chat", "当前回答结束后发送"));

        mvc.perform(post("/api/v1/ai/chat/queue/12/send-now").principal(auth))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(202))
                .andExpect(jsonPath("$.data.id").value(12))
                .andExpect(jsonPath("$.data.delivery").value("queue"))
                .andExpect(jsonPath("$.data.action").value("QUEUED_AFTER_RUN"));
    }

    @Test
    void dispatchedSendNowReturns200WithRunId() throws Exception {
        when(queue.sendNow(13L, 9L, new CancelQuestion("q", 2)))
                .thenReturn(AiChatQueueSendNowResult.dispatched(13L, "run-9", "chat"));

        mvc.perform(post("/api/v1/ai/chat/queue/13/send-now").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"id\":\"q\",\"version\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("DISPATCHED"))
                .andExpect(jsonPath("$.data.runId").value("run-9"))
                .andExpect(jsonPath("$.data.sessionId").value("chat"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "{}", "{\"id\":\"q\"}", "{\"id\":2,\"version\":1}",
            "{\"id\":\"q\",\"version\":\"1\"}", "{\"id\":\"q\",\"version\":1.1}",
            "{\"id\":\"q\",\"version\":0}", "{\"id\":\"q\",\"version\":1,\"version\":2}",
            "{\"cancelQuestion\":{\"id\":\"q\",\"version\":1}}"})
    void sendNowRequiresAnExactQuestionDecision(String body) throws Exception {
        mvc.perform(post("/api/v1/ai/chat/queue/13/send-now").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(queue);
    }

    @Test
    void acceptedSteerReturns200WithActualDelivery() throws Exception {
        when(queue.sendNow(15L, 9L)).thenReturn(AiChatQueueSendNowResult.steer(15L, "chat"));

        mvc.perform(post("/api/v1/ai/chat/queue/15/send-now").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("STEER"))
                .andExpect(jsonPath("$.data.delivery").value("steer"));
    }

    @Test
    void rejectedSendNowReturns409WithReason() throws Exception {
        when(queue.sendNow(14L, 9L)).thenReturn(AiChatQueueSendNowResult.rejected(14L, "只有待发送的消息可以立即发送"));

        mvc.perform(post("/api/v1/ai/chat/queue/14/send-now").principal(auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.data.action").value("REJECTED"))
                .andExpect(jsonPath("$.data.reason").value("只有待发送的消息可以立即发送"));
    }
}
