package com.easyshell.server.ai.team.controller;

import com.easyshell.server.ai.team.service.TeamService;
import com.easyshell.server.config.*;
import com.easyshell.server.security.*;
import com.easyshell.server.service.SetupService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Production team-scoped authentication entry point, through the real security filter chain. */
@WebMvcTest(controllers = TeamController.class, properties = {
        "easyshell.ai.team.enabled=false", "easyshell.ai.team.model.enabled=false"})
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, TeamApiErrors.class})
class TeamApiSecurityWiringTest {
    @Autowired MockMvc mvc;
    @MockBean TeamService teams;
    @MockBean JwtUtils jwt;
    @MockBean UserSessionAccess sessions;
    @MockBean AgentCredentialGenerationValidator agents;
    @MockBean HostAclStartupBarrier startup;
    @MockBean SetupService setup;

    @BeforeEach void ready() {
        when(startup.isOpen()).thenReturn(true); when(setup.isInitialized()).thenReturn(true);
    }

    @Test void anonymousGetsTyped401BeforeMvc() throws Exception {
        mvc.perform(get("/api/v1/ai/team/sessions/s"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.data.error.reason").value("AUTH_REQUIRED"))
                .andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(teams);
    }

    @Test void invalidBearerGetsTyped401BeforeMvc() throws Exception {
        when(jwt.validateToken("synthetic-invalid")).thenReturn(false);
        mvc.perform(get("/api/v1/ai/team/sessions/s").header("Authorization", "Bearer synthetic-invalid"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.data.error.reason").value("AUTH_REQUIRED"))
                .andExpect(header().string("Cache-Control", "no-store"));
        verify(jwt).validateToken("synthetic-invalid"); verifyNoInteractions(teams, sessions);
    }

    @Test void rejectedUserSessionGetsTyped401BeforeMvc() throws Exception {
        when(jwt.validateToken("synthetic-stale")).thenReturn(true);
        when(jwt.getTokenType("synthetic-stale")).thenReturn(JwtUtils.TOKEN_TYPE_ACCESS);
        when(jwt.getUserIdFromToken("synthetic-stale")).thenReturn(2L);
        when(jwt.getSessionGeneration("synthetic-stale")).thenReturn(1L);
        when(sessions.requireCurrent(2L, 1L)).thenThrow(new IllegalStateException("synthetic rejected session"));
        mvc.perform(get("/api/v1/ai/team/sessions/s").header("Authorization", "Bearer synthetic-stale"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.data.error.reason").value("AUTH_REQUIRED"))
                .andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(teams);
    }

    @Test void authenticatedAgentRemainsForbiddenBeforeMvc() throws Exception {
        mvc.perform(get("/api/v1/ai/team/sessions/s").with(
                org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                        .user("synthetic-agent").roles("AGENT")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(teams);
    }
}
