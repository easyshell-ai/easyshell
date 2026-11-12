package com.easyshell.server.config;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.easyshell.server.service.SetupService;

class HostAclStartupFilterTest {
    @Test
    void rejectsRequestsAndWebSocketUpgradesUntilOpened() throws Exception {
        HostAclStartupBarrier barrier = new HostAclStartupBarrier();
        HostAclStartupFilter filter = new HostAclStartupFilter(barrier, mock(SetupService.class));
        for (String path : new String[]{"/api/v1/agents", "/ws/terminal/host"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
            request.addHeader("Upgrade", "websocket");
            MockHttpServletResponse response = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);

            filter.doFilter(request, response, chain);

            assertEquals(503, response.getStatus());
            verify(chain, never()).doFilter(request, response);
        }
    }

    @Test
    void forwardsRequestsOnlyAfterOpening() throws Exception {
        HostAclStartupBarrier barrier = new HostAclStartupBarrier();
        SetupService setup = mock(SetupService.class);
        when(setup.isInitialized()).thenReturn(true);
        HostAclStartupFilter filter = new HostAclStartupFilter(barrier, setup);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/agents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        barrier.open();
        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
    }

    @Test
    void uninitializedOrUnavailableStateRejectsAgentRegistrationBusinessAndWebSockets() throws Exception {
        for (boolean unavailable : new boolean[]{false, true}) {
            var barrier = new HostAclStartupBarrier(); barrier.open();
            var setup = mock(SetupService.class);
            if (unavailable) when(setup.isInitialized()).thenThrow(new IllegalStateException("state unavailable"));
            var filter = new HostAclStartupFilter(barrier, setup);
            for (String path : new String[]{"/api/v1/agent/register", "/api/v1/task", "/api/v1/webhook/telegram",
                    "/ws/agent/synthetic", "/ws/terminal/host", "/api/v1/setup/complete/extra", "/api/v1/setup/status/"}) {
                var request = new MockHttpServletRequest("POST", path);
                var response = new MockHttpServletResponse(); var chain = mock(FilterChain.class);
                filter.doFilter(request, response, chain);
                assertEquals(503, response.getStatus());
                assertEquals("{\"code\":503,\"message\":\"SETUP_REQUIRED\",\"data\":null}", response.getContentAsString());
                assertEquals("no-store", response.getHeader("Cache-Control"));
                verify(chain, never()).doFilter(request, response);
            }
        }
    }

    @Test
    void setupAllowlistUsesExactMethodsAndLeavesStaticFrontendAlone() throws Exception {
        var barrier = new HostAclStartupBarrier(); barrier.open();
        var filter = new HostAclStartupFilter(barrier, mock(SetupService.class));
        for (String endpoint : new String[]{"GET /api/v1/setup/status", "POST /api/v1/setup/complete",
                "GET /api/health", "GET /actuator/health", "POST /api/v1/auth/login", "POST /api/v1/auth/refresh",
                "GET /error", "GET /setup", "GET /assets/app.js"}) {
            String[] parts = endpoint.split(" ", 2);
            var request = new MockHttpServletRequest(parts[0], parts[1]);
            var response = new MockHttpServletResponse(); var chain = mock(FilterChain.class);
            filter.doFilter(request, response, chain);
            verify(chain).doFilter(request, response);
        }
        var request = new MockHttpServletRequest("GET", "/api/v1/setup/complete");
        var response = new MockHttpServletResponse(); var chain = mock(FilterChain.class);
        filter.doFilter(request, response, chain);
        assertEquals(503, response.getStatus());
        verify(chain, never()).doFilter(request, response);
    }
}
