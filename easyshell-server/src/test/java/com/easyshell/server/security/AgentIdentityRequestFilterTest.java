package com.easyshell.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

class AgentIdentityRequestFilterTest {
    @Test void capsBodyBeforeParsingAndProtectsErrorResponses() throws Exception {
        var request = new MockHttpServletRequest();
        request.setSecure(true);
        request.setServletPath("/api/v1/agent/identity/bind"); request.setContent(new byte[8193]);
        var response = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(false, 18081, false).doFilter(request, response, (a, b) -> fail("Oversize request reached Jackson"));
        assertEquals(413, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
    }
    @Test void acceptedBodyRemainsReadableAndOtherEndpointsUntouched() throws Exception {
        var request = new MockHttpServletRequest(); request.setServletPath("/api/v1/agent/identity/challenge");
        request.setSecure(true);
        request.setContent("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var response = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(false, 18081, false).doFilter(request, response,
                (a, b) -> assertEquals("{}", new String(a.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)));
        var other = new MockHttpServletRequest(); other.setServletPath("/api/v1/agent/heartbeat");
        var untouched = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(false, 18081, false).doFilter(other, untouched, (a, b) -> { });
        assertNull(untouched.getHeader("Cache-Control"));
    }
    @Test void publicCleartextAndSpoofedForwardedHttpsCannotDeliverBearers() throws Exception {
        var request = new MockHttpServletRequest(); request.setServletPath("/api/v1/hosts/host/identity/enrollment");
        request.setRemoteAddr("203.0.113.9"); request.addHeader("X-Forwarded-Proto", "https");
        var response = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(false, 18081, false).doFilter(request, response, (a, b) -> fail("Cleartext bootstrap admitted"));
        assertEquals(403, response.getStatus()); assertEquals("no-store", response.getHeader("Cache-Control"));
        request.setSecure(true);
        new AgentIdentityRequestFilter(false, 18081, false).doFilter(request, new MockHttpServletResponse(), (a, b) -> { });
    }
    @Test void loopbackNginxBridgeNeverGetsTheCleartextException() throws Exception {
        var request = new MockHttpServletRequest(); request.setServletPath("/api/v1/agent/identity/bind");
        request.setRemoteAddr("127.0.0.1"); request.setLocalAddr("127.0.0.1"); request.setLocalPort(18888);
        request.addHeader("X-Forwarded-Proto", "https"); request.addHeader("Forwarded", "proto=https;for=127.0.0.1");
        for (boolean enabled : new boolean[]{false, true}) {
            var response = new MockHttpServletResponse();
            new AgentIdentityRequestFilter(enabled, 18081, false).doFilter(request, response, (a, b) -> fail("Public bridge trusted"));
            assertEquals(403, response.getStatus());
        }
    }
    @Test void dedicatedConnectorNeedsExplicitOptInLocalPortAddressAndPeer() throws Exception {
        var request = new MockHttpServletRequest(); request.setServletPath("/api/v1/agent/identity/challenge");
        request.setRemoteAddr("127.0.0.1"); request.setLocalAddr("127.0.0.1"); request.setLocalPort(18081);
        var denied = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(false, 18081, false).doFilter(request, denied, (a, b) -> fail("Disabled listener allowed"));
        assertEquals(403, denied.getStatus());
        new AgentIdentityRequestFilter(true, 18081, false).doFilter(request, new MockHttpServletResponse(), (a, b) -> { });
        request.setRemoteAddr("203.0.113.9");
        var badPeer = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(true, 18081, false).doFilter(request, badPeer, (a, b) -> fail("Remote peer admitted"));
        assertEquals(403, badPeer.getStatus());
        request.setRemoteAddr("127.0.0.1"); request.setLocalAddr("0.0.0.0");
        var badAddress = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(true, 18081, false).doFilter(request, badAddress, (a, b) -> fail("Public listener admitted"));
        assertEquals(403, badAddress.getStatus());
    }
    @Test void dedicatedConnectorDoesNotExposeLoginOrOtherBusinessEndpoints() throws Exception {
        var request = new MockHttpServletRequest(); request.setServletPath("/api/v1/auth/login");
        request.setRemoteAddr("127.0.0.1"); request.setLocalAddr("127.0.0.1"); request.setLocalPort(18081);
        var response = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(true, 18081, false).doFilter(request, response, (a, b) -> fail("Other API exposed"));
        assertEquals(403, response.getStatus());
    }
    @Test void publicHttpBoundIdentityIsAllowedOnlyWhenPolicyAllowsIt() throws Exception {
        var request = new MockHttpServletRequest(); request.setServletPath("/api/v1/agent/identity/challenge");
        request.setRemoteAddr("203.0.113.9"); request.setLocalAddr("10.0.0.5");
        var denied = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(false, 18081, false).doFilter(request, denied, (a, b) -> fail("Policy-disabled HTTP admitted"));
        assertEquals(403, denied.getStatus());
        var allowed = new MockHttpServletResponse();
        new AgentIdentityRequestFilter(false, 18081, true).doFilter(request, allowed, (a, b) -> { });
        assertEquals(200, allowed.getStatus());
        assertEquals("no-store", allowed.getHeader("Cache-Control"));
        var other = new MockHttpServletRequest(); other.setServletPath("/api/v1/agent/heartbeat");
        new AgentIdentityRequestFilter(false, 18081, true).doFilter(other, new MockHttpServletResponse(), (a, b) -> { });
    }
}
