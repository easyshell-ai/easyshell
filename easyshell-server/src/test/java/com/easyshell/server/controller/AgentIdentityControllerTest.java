package com.easyshell.server.controller;

import com.easyshell.server.model.dto.AgentIdentityRequests.*;
import com.easyshell.server.service.AgentIdentityEnrollmentService;
import com.easyshell.server.service.AgentIdentityRateLimit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentIdentityControllerTest {
    @Test void noStoreAndRateStorageFailureCannotReachAnyBootstrapPrimitive() {
        var identities = mock(AgentIdentityEnrollmentService.class);
        var limits = mock(AgentIdentityRateLimit.class);
        var controller = new AgentIdentityController(identities, limits);
        var request = new MockHttpServletRequest(); request.setRemoteAddr("127.0.0.1");
        var response = new MockHttpServletResponse();
        doThrow(new IllegalStateException("database down")).when(limits).acquire("host", "127.0.0.1");
        Bind bind = new Bind(); bind.agentId = "host";
        Target target = new Target(); target.agentId = "host";
        Proof proof = new Proof(); proof.agentId = "host";
        Recovery recovery = new Recovery(); recovery.confirm = true;
        assertThrows(IllegalStateException.class, () -> controller.bind(bind, request, response));
        assertThrows(IllegalStateException.class, () -> controller.challenge(target, request, response));
        assertThrows(IllegalStateException.class, () -> controller.authenticate(proof, request, response));
        assertThrows(IllegalStateException.class, () -> controller.recover("host", recovery, null, request, response));
        assertEquals("no-store", response.getHeader("Cache-Control"));
        verifyNoInteractions(identities);
    }
}
