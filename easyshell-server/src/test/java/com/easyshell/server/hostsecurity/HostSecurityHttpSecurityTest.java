package com.easyshell.server.hostsecurity;

import com.easyshell.server.config.HostAclStartupBarrier;
import com.easyshell.server.config.HostAclStartupFilter;
import com.easyshell.server.config.SecurityConfig;
import com.easyshell.server.hostsecurity.controller.HostSecurityController;
import com.easyshell.server.hostsecurity.report.HostSecurityReportService;
import com.easyshell.server.hostsecurity.service.HostSecurityAccess;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.hostsecurity.service.HostSecurityScriptService;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.security.CurrentUserArgumentResolver;
import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.UserSessionAccess;
import com.easyshell.server.service.SetupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** HTTP layer: SecurityConfig returns 403 before the controller resolver for missing/agent identity. */
@WebMvcTest(HostSecurityController.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, HostAclStartupFilter.class})
@DisplayName("H-1 security HTTP login boundary")
class HostSecurityHttpSecurityTest {

    @Autowired MockMvc mvc;

    @MockitoBean HostSecurityScanService scanService;
    @MockitoBean HostSecurityFindingService findingService;
    @MockitoBean HostSecurityQueryService queryService;
    @MockitoBean HostSecurityAccess access;
    @MockitoBean HostSecurityScriptService scriptService;
    @MockitoBean HostSecurityReportService reportService;
    @MockitoBean com.easyshell.server.hostsecurity.service.HostSecurityEditHistory editHistory;
    @MockitoBean CurrentUserArgumentResolver currentUserArgumentResolver;

    @MockitoBean HostAclStartupBarrier barrier;
    @MockitoBean SetupService setup;
    @MockitoBean JwtUtils jwtUtils;
    @MockitoBean UserSessionAccess userSessions;
    @MockitoBean AgentCredentialGenerationValidator generationValidator;

    @BeforeEach
    void startupComplete() {
        when(barrier.isOpen()).thenReturn(true);
        when(setup.isInitialized()).thenReturn(true);
    }

    @Test
    void unauthenticatedAndAgentIdentitiesCannotReadSecurityData() throws Exception {
        mvc.perform(get("/api/v1/security/overview")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/security/overview").with(user("agent-host").roles("AGENT")))
                .andExpect(status().isForbidden());
    }

    @Test
    void userAccountPassesTheLoginGate() throws Exception {
        mvc.perform(get("/api/v1/security/overview").with(user("alice").roles("USER")))
                .andExpect(status().isOk());
    }

    @Test
    void reportGenerationAndDownloadRejectAnonymousAndAgentIdentities() throws Exception {
        mvc.perform(post("/api/v1/security/scans/1/reports"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/security/scans/1/reports").with(user("agent-host").roles("AGENT")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/security/reports/1/download"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/security/reports/1/download").with(user("agent-host").roles("AGENT")))
                .andExpect(status().isForbidden());
    }

    @Test
    void scanStartAndStopRejectAnonymousAndAgentIdentitiesAtHttpLayer() throws Exception {
        mvc.perform(post("/api/v1/security/scans/1/start"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/security/scans/1/start").with(user("agent-host").roles("AGENT")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/security/scans/1/stop"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/security/scans/1/stop").with(user("agent-host").roles("AGENT")))
                .andExpect(status().isForbidden());
    }
}
