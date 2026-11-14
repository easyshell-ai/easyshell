package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.service.ResourceSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ResourceAgentControllerTest {
    private final ResourceAgentService resources = mock(ResourceAgentService.class);
    private final ResourceSessionService sessions = mock(ResourceSessionService.class);
    private final ResourceAgentController controller = new ResourceAgentController(resources, sessions);
    private final Authentication auth = new UsernamePasswordAuthenticationToken(2L, null, List.of());
    private final MockHttpServletRequest request = new MockHttpServletRequest();

    @Test void resolveAndReadReturnPublicIdentityWithoutActorScope() throws Exception {
        request.setRemoteAddr("192.0.2.9");
        var identity = new ResourceAgentResolution("ra", ResourceType.CLUSTER, "7", 0, "cluster", "resource-cluster",
                new ResourceQualification(true, ResourceQualification.ResourceState.ACTIVE, false, false,
                        ResourceQualification.Reason.TEMPLATE_UNAVAILABLE),
                Optional.of(new ResourceScope("ra", ResourceType.CLUSTER, "7", 0, 2L, "192.0.2.9", List.of(), 1L)));
        when(resources.resolveOrCreate(ResourceType.CLUSTER, "7", auth, "192.0.2.9")).thenReturn(identity);
        when(resources.read("ra", auth, "192.0.2.9")).thenReturn(identity);
        var resolved = controller.resolve(new ResourceAgentController.ResolveRequest(ResourceType.CLUSTER, "7"), auth, request);
        var read = controller.read("ra", auth, request);
        assertThat(read.getData()).isEqualTo(resolved.getData());
        String json = new ObjectMapper().writeValueAsString(read);
        assertThat(json).contains("TEMPLATE_UNAVAILABLE").doesNotContain("userId", "sourceIp", "scope", "192.0.2.9");
    }

    @Test void sessionEndpointsForwardServerAuthenticationAndRemoteAddress() {
        request.setRemoteAddr("192.0.2.10");
        controller.createSession("ra", new ResourceAgentController.CreateSessionRequest("Topic"), auth, request);
        controller.listSessions("ra", auth, request);
        controller.sessionDetail("s", auth, request);
        verify(sessions).create("ra", "Topic", auth, "192.0.2.10");
        verify(sessions).list("ra", auth, "192.0.2.10");
        verify(sessions).detail("s", auth, "192.0.2.10");
    }
}
