package com.easyshell.server.ai.team.controller;

import com.easyshell.server.ai.team.service.*;
import com.easyshell.server.ai.team.entity.TeamTypes.OperationType;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Synthetic MVC fixture only: no application boot, scheduler, model or credentials. */
class TeamControllerTest {
    TeamService teams;
    MockMvc mvc;
    Authentication actor = new UsernamePasswordAuthenticationToken(2L, null, List.of());
    @BeforeEach void setup() {
        teams = mock(TeamService.class);
        mvc = MockMvcBuilders.standaloneSetup(new TeamController(teams)).setControllerAdvice(new TeamApiErrors(),
                new com.easyshell.server.common.exception.GlobalExceptionHandler()).build();
    }

    @Test void lookupPathsUseStrictBodiesAndNeverEchoKeys() throws Exception {
        mvc.perform(post("/api/v1/ai/team/sessions/s/reception-operations/by-idempotency-key").principal(actor)
                .contentType("application/json").content("{\"operationType\":\"SEND_MESSAGE\",\"idempotencyKey\":\"synthetic-key\"}"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("synthetic-key"))));
        verify(teams).receptionByKey("s", OperationType.SEND_MESSAGE, "synthetic-key", actor);
        mvc.perform(post("/api/v1/ai/team/reception-operations/by-idempotency-key").principal(actor)
                .contentType("application/json").content("{\"idempotencyKey\":\"creation-key\"}"))
                .andExpect(status().isOk());
        verify(teams).creationByKey("creation-key", actor);
    }

    @Test void writePassesActualAuthenticationAndHeaderAndRejectsForgedFields() throws Exception {
        mvc.perform(post("/api/v1/ai/team/sessions/s/messages").principal(actor).header("Idempotency-Key", "synthetic")
                .with(request -> { request.setRemoteAddr("192.0.2.8"); return request; })
                .header("X-Forwarded-For", "198.51.100.99")
                .contentType("application/json").content("{\"topicId\":\"t\",\"content\":\"hello\",\"expectedTopicRevision\":\"0\"}"))
                .andExpect(status().isOk());
        verify(teams).send(eq("s"), eq("synthetic"), any(), eq(actor), eq("192.0.2.8"));
        clearInvocations(teams);
        mvc.perform(post("/api/v1/ai/team/sessions/s/messages").principal(actor).header("Idempotency-Key", "synthetic")
                .contentType("application/json").content("{\"sender\":{\"userId\":\"1\"}}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.data.error.reason").value("INVALID_REQUEST"));
        verifyNoInteractions(teams);
    }

    @Test void anonymousRejectionAndDefaultOffAreServiceFailuresWithRealHttpStatus() throws Exception {
        when(teams.detail("s", null)).thenThrow(new BusinessException(401, "private internal detail"));
        mvc.perform(get("/api/v1/ai/team/sessions/s"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.message").value("AUTH_REQUIRED"))
                .andExpect(header().string("Cache-Control", "no-store"));
        when(teams.create(any(), eq("synthetic"), eq(actor), anyString())).thenThrow(new TeamFailure(409, "TEAM_DISABLED"));
        mvc.perform(post("/api/v1/ai/team/sessions").principal(actor).header("Idempotency-Key", "synthetic")
                .contentType("application/json").content("{\"title\":\"team\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.data.error.reason").value("TEAM_DISABLED"));
    }

    @Test void boundCreationPassesSocketAddressAndRejectsClientSuppliedIp() throws Exception {
        mvc.perform(post("/api/v1/ai/team/sessions").principal(actor).header("Idempotency-Key", "bound")
                .with(request -> { request.setRemoteAddr("192.0.2.9"); return request; })
                .header("X-Forwarded-For", "198.51.100.99")
                .contentType("application/json").content("{\"title\":\"office\",\"mode\":\"GROUP\",\"resourceAgentId\":\"binding\"}"))
                .andExpect(status().isOk());
        verify(teams).create(argThat(body -> "binding".equals(body.getResourceAgentId())), eq("bound"), eq(actor), eq("192.0.2.9"));
        clearInvocations(teams);
        mvc.perform(post("/api/v1/ai/team/sessions").principal(actor).header("Idempotency-Key", "bound")
                .contentType("application/json").content("{\"title\":\"office\",\"trustedSourceIp\":\"198.51.100.99\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(teams);
    }

    @Test void historyAndReplayForwardIndependentCursors() throws Exception {
        mvc.perform(get("/api/v1/ai/team/sessions/s/messages").principal(actor).param("topicId", "t")
                .param("cursor", "history-cursor").param("limit", "10")).andExpect(status().isOk());
        verify(teams).history("s", "t", "history-cursor", 10, actor);
        mvc.perform(get("/api/v1/ai/team/sessions/s/events").principal(actor).param("cursor", "event-cursor"))
                .andExpect(status().isOk());
        verify(teams).events("s", null, "event-cursor", 50, actor);
    }

    @Test void unsupportedMediaUsesFixed415EvenWithGlobalCatchAllAdvice() throws Exception {
        mvc.perform(post("/api/v1/ai/team/sessions").principal(actor).header("Idempotency-Key", "synthetic")
                .contentType("text/plain").content("sensitive-unparsed-body"))
                .andExpect(status().isUnsupportedMediaType()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value(415))
                .andExpect(jsonPath("$.data.error.reason").value("UNSUPPORTED_MEDIA_TYPE"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("sensitive-unparsed-body"))));
        verifyNoInteractions(teams);
    }
}
