package com.easyshell.server.controller;

import com.easyshell.server.model.dto.AgentIdentityRequests;
import com.easyshell.server.model.vo.AgentRegisterVO;
import com.easyshell.server.service.AgentIdentityEnrollmentService;
import com.easyshell.server.service.AgentIdentityRateLimit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AgentIdentityControllerTest {
    @Test void forwardsProofToTheServiceThatOwnsAuthentication() {
        var identities = mock(AgentIdentityEnrollmentService.class);
        var limits = mock(AgentIdentityRateLimit.class);
        var controller = new AgentIdentityController(identities, limits);
        var request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        var response = mock(HttpServletResponse.class);
        var proof = new AgentIdentityRequests.Proof();
        proof.agentId = "ag-managed";
        proof.metadata = new AgentIdentityRequests.Metadata();
        proof.metadata.installationProof = "a".repeat(64);
        var expected = new AgentRegisterVO(null, "token");
        when(identities.authenticate(proof, "127.0.0.1")).thenReturn(expected);

        assertThat(controller.authenticate(proof, request, response).getData()).isSameAs(expected);
        verify(limits).acquire("ag-managed", "127.0.0.1");
        verify(response).setHeader("Cache-Control", "no-store");
    }
}
