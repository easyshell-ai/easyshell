package com.easyshell.server.controller;

import com.easyshell.server.config.HostAclStartupBarrier;
import com.easyshell.server.config.HostAclStartupFilter;
import com.easyshell.server.config.SecurityConfig;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.HostPermissionQueryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(HostPermissionQueryController.class)
@Import({HostPermissionNoStoreFilter.class, HostAclStartupFilter.class, SecurityConfig.class, JwtAuthenticationFilter.class})
class HostPermissionFilterChainTest {
    @Autowired MockMvc mvc;
    @MockitoBean HostAclStartupBarrier barrier;
    @MockitoBean HostPermissionQueryService service;
    @MockitoBean JwtUtils jwtUtils;
    @MockitoBean UserRepository userRepository;
    @MockitoBean AgentCredentialGenerationValidator generationValidator;
    @MockitoBean com.easyshell.server.security.UserSessionAccess userSessions;
    @MockitoBean com.easyshell.server.service.SetupService setup;
    @MockitoBean com.easyshell.server.security.CurrentUserArgumentResolver currentUserArgumentResolver;

    @Test
    void barrierAndSecurityRejectionsBothCarryNoStore() throws Exception {
        when(setup.isInitialized()).thenReturn(true);
        for (String path : new String[]{"query", "execute-targets"}) {
            var request = path.equals("query") ? post("/api/v1/host-permissions/me/" + path)
                    : get("/api/v1/host-permissions/me/" + path);
            when(barrier.isOpen()).thenReturn(false);
            mvc.perform(request).andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Cache-Control", "no-store"));
            when(barrier.isOpen()).thenReturn(true);
            mvc.perform(request).andExpect(status().is4xxClientError())
                    .andExpect(header().string("Cache-Control", "no-store"));
        }
    }
}
