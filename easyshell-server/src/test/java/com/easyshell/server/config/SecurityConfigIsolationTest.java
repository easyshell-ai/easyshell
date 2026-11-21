package com.easyshell.server.config;

import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.UserSessionAccess;
import com.easyshell.server.service.SetupService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The authentication filter's direct dependencies are explicit in MVC slices. */
@WebMvcTest(SecurityConfigIsolationTest.ProbeController.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, SecurityConfigIsolationTest.ProbeController.class})
class SecurityConfigIsolationTest {
    @Autowired MockMvc mvc;
    @MockitoBean JwtUtils jwt;
    @MockitoBean UserSessionAccess sessions;
    @MockitoBean AgentCredentialGenerationValidator agents;
    @MockitoBean HostAclStartupBarrier startup;
    @MockitoBean SetupService setup;
    @MockitoBean com.easyshell.server.security.CurrentUserArgumentResolver currentUserArgumentResolver;

    @BeforeEach
    void startupComplete() {
        when(startup.isOpen()).thenReturn(true);
        when(setup.isInitialized()).thenReturn(true);
    }

    @Test
    void agentIdentityCannotEnterBusinessOrActuatorRoutes() throws Exception {
        for (String path : new String[]{"/api/v1/authentication-probe", "/actuator/authentication-probe"}) {
            mvc.perform(get(path).with(user("7").roles("AGENT"))).andExpect(status().isForbidden());
            mvc.perform(get(path).with(user("alice").roles("USER"))).andExpect(status().isOk());
            mvc.perform(get(path)).andExpect(status().is4xxClientError());
        }
    }

    @Test
    void agentRouteStillRequiresAgentIdentity() throws Exception {
        mvc.perform(get("/api/v1/agent/authentication-probe").with(user("host").roles("AGENT")))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/agent/authentication-probe").with(user("alice").roles("USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    void onlyExactPostIdentityBootstrapPathsArePublic() throws Exception {
        for (String path : new String[]{"/api/v1/agent/identity/bind", "/api/v1/agent/identity/challenge",
                "/api/v1/agent/identity/authenticate"}) {
            mvc.perform(post(path)).andExpect(status().isOk());
            mvc.perform(get(path)).andExpect(status().is4xxClientError());
        }
        mvc.perform(post("/api/v1/agent/identity/other")).andExpect(status().is4xxClientError());
        mvc.perform(post("/api/v1/hosts/host/identity/enrollment")).andExpect(status().is4xxClientError());
        mvc.perform(post("/api/v1/hosts/host/identity/enrollment").with(user("host").roles("AGENT")))
                .andExpect(status().isForbidden());
    }

    @Test
    void invalidUserTokenCannotFallBackToAnyAuthenticatedIdentity() throws Exception {
        when(jwt.validateToken("stale")).thenReturn(true);
        when(jwt.getTokenType("stale")).thenReturn(JwtUtils.TOKEN_TYPE_ACCESS);
        when(jwt.getUserIdFromToken("stale")).thenReturn(7L);
        when(jwt.getSessionGeneration("stale")).thenReturn(3L);
        when(sessions.requireCurrent(7L, 3L)).thenThrow(new IllegalStateException("missing generation"));
        mvc.perform(get("/api/v1/authentication-probe").header("Authorization", "Bearer stale"))
                .andExpect(status().is4xxClientError());
    }

    @RestController
    static class ProbeController {
        @GetMapping({"/api/v1/authentication-probe", "/actuator/authentication-probe",
                "/api/v1/agent/authentication-probe"})
        String probe() { return "ok"; }
        @PostMapping({"/api/v1/agent/identity/bind", "/api/v1/agent/identity/challenge",
                "/api/v1/agent/identity/authenticate", "/api/v1/agent/identity/other",
                "/api/v1/hosts/host/identity/enrollment"})
        String identityProbe() { return "ok"; }
    }
}
