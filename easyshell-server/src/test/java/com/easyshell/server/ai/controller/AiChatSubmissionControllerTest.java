package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AiChatSubmissionControllerTest {
    @ParameterizedTest @ValueSource(strings = {"other", "duplicate", "missing-session", "unauthenticated"})
    void relayHeaderAndJsonAloneCannotAdmitAnAccountRelay(String scenario) throws Exception {
        var submissions = mock(AiChatSubmissionService.class);
        var mvc = MockMvcBuilders.standaloneSetup(controller(mock(AiChatService.class), submissions)).build();
        var auth = "unauthenticated".equals(scenario) ? UsernamePasswordAuthenticationToken.unauthenticated(12L, null)
                : UsernamePasswordAuthenticationToken.authenticated(12L, null, java.util.List.of());
        var request = post("/api/v1/ai/chat/runs").principal(auth).header("Idempotency-Key", "submission-key-0001")
                .header("X-EasyShell-Relay", "other".equals(scenario) ? "other" : "mcp")
                .header(JwtAuthenticationFilter.ATTR_SESSION_GENERATION, "0")
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"message":"hello","relayChat":true,"interactiveChat":true,"queuedChat":true}
                        """);
        if ("duplicate".equals(scenario)) request.header("X-EasyShell-Relay", "other");
        if (!"missing-session".equals(scenario)) request.requestAttr(JwtAuthenticationFilter.ATTR_SESSION_GENERATION, 0L);
        mvc.perform(request).andExpect(status().isOk());
        verify(submissions).submit(argThat((AiChatRequest body) -> !body.isRelayChat() && !body.isSiteSubmission()),
                eq(12L), eq("submission-key-0001"), anyString());
    }

    @Test void headerIsMandatoryAndMissingHeaderDoesNotDispatch() throws Exception {
        var chat = mock(AiChatService.class);
        var repository = mock(AiChatSubmissionRepository.class);
        var submissions = new AiChatSubmissionService(repository, chat, mock(LiteUserAccess.class), new ObjectMapper());
        var mvc = MockMvcBuilders.standaloneSetup(controller(chat, submissions))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        var auth = new UsernamePasswordAuthenticationToken(12L, null);
        mvc.perform(post("/api/v1/ai/chat/runs").principal(auth).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hello\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        mvc.perform(get("/api/v1/ai/chat/runs/submission").principal(auth))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/ai/chat/runs/submission/abandon").principal(auth))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/ai/chat/runs/submission/retire").principal(auth))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(chat, repository);
    }

    @Test void submitAndSessionIndependentLookupUseAuthenticatedUserAndHeader() throws Exception {
        var chat = mock(AiChatService.class);
        var submissions = mock(AiChatSubmissionService.class);
        var result = new AiChatSubmissionService.Result("UNKNOWN", false, null, null, null);
        when(submissions.submit(any(), eq(12L), eq("submission-key-0001"), anyString())).thenReturn(result);
        when(submissions.lookup(12L, "submission-key-0001")).thenReturn(result);
        when(submissions.abandon(12L, "submission-key-0001"))
                .thenReturn(new AiChatSubmissionService.Result("ABANDONED", false, null, null, null));
        when(submissions.retire(12L, "submission-key-0001"))
                .thenReturn(new AiChatSubmissionService.Result("RETIRED", false, null, null, null));
        var mvc = MockMvcBuilders.standaloneSetup(controller(chat, submissions)).build();
        var auth = new UsernamePasswordAuthenticationToken(12L, null);
        mvc.perform(post("/api/v1/ai/chat/runs").principal(auth).header("Idempotency-Key", "submission-key-0001")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"hello\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.retryable").value(false));
        mvc.perform(get("/api/v1/ai/chat/runs/submission").principal(auth)
                        .header("Idempotency-Key", "submission-key-0001"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("UNKNOWN"));
        verify(submissions).lookup(12L, "submission-key-0001");
        mvc.perform(post("/api/v1/ai/chat/runs/submission/abandon").principal(auth)
                        .header("Idempotency-Key", "submission-key-0001"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ABANDONED"));
        verify(submissions).abandon(12L, "submission-key-0001");
        mvc.perform(post("/api/v1/ai/chat/runs/submission/retire").principal(auth)
                        .header("Idempotency-Key", "submission-key-0001"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("RETIRED"));
        verify(submissions).retire(12L, "submission-key-0001");
        verifyNoInteractions(chat);
    }

    private AiChatController controller(AiChatService chat, AiChatSubmissionService submissions) {
        return new AiChatController(chat, mock(AiExecutionService.class), mock(AiIterationMessageRepository.class), submissions);
    }
}
