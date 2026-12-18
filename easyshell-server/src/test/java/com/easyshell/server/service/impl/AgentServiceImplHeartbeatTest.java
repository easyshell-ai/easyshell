package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentHeartbeatRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.security.AgentCredentialContext;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.service.AgentCredentialGate;
import com.easyshell.server.service.AgentRuntimeService;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AgentServiceImplHeartbeatTest {
    @Test void heartbeatRejectsAliasesBeforeRecordingRuntimeOrMetrics() {
        var agents = mock(AgentRepository.class);
        var metrics = mock(MetricSnapshotRepository.class);
        var runtime = mock(AgentRuntimeService.class);
        var identities = mock(HostIdentityService.class);
        var validator = mock(AgentCredentialGenerationValidator.class);
        var gate = new AgentCredentialGate(identities, validator, null);
        var service = new AgentServiceImpl(agents, metrics, identities, validator, gate, mock(AuditLogService.class), runtime);
        var credential = new AgentCredentialContext("host", AgentCredentialContext.Kind.BOUND, 3L,
                Instant.now().plusSeconds(120));
        var request = new AgentHeartbeatRequest();
        request.setAgentId("host");
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("HOST", 3, true),
                new HostIdentityService.Identity("host", 3, true));
        var denied = assertThrows(BusinessException.class, () -> service.heartbeat(request, "127.0.0.1", credential));
        assertEquals(401, denied.getCode());
        verifyNoInteractions(agents);

        Agent alias = new Agent();
        alias.setId("HOST");
        when(agents.findById("host")).thenReturn(Optional.of(alias));
        var mismatch = assertThrows(BusinessException.class, () -> service.heartbeat(request, "127.0.0.1", credential));
        assertEquals("AGENT_IDENTITY_CHANGED", mismatch.getErrorCode());
        verify(agents, never()).save(any());
        verifyNoInteractions(runtime, metrics);
    }

    @Test void twoHeartbeatsWithinAMinuteWriteOneSnapshot() {
        var agents = mock(AgentRepository.class);
        var metrics = mock(MetricSnapshotRepository.class);
        var service = new AgentServiceImpl(agents, metrics, mock(com.easyshell.server.service.HostIdentityService.class),
                mock(com.easyshell.server.security.AgentCredentialGenerationValidator.class),
                mock(com.easyshell.server.service.AgentCredentialGate.class),
                mock(com.easyshell.server.service.AuditLogService.class),
                mock(com.easyshell.server.service.AgentRuntimeService.class));
        Agent agent = new Agent();
        agent.setId("host");
        when(agents.findById("host")).thenReturn(Optional.of(agent));
        var credential = mock(AgentCredentialContext.class);
        when(credential.agentId()).thenReturn("host");
        var request = new AgentHeartbeatRequest();
        request.setAgentId("host");

        service.heartbeat(request, "127.0.0.1", credential);
        service.heartbeat(request, "127.0.0.1", credential);

        verify(metrics, times(1)).save(any());
    }

    @Test void snapshotIsWrittenAgainAfterSixtySeconds() {
        var agents = mock(AgentRepository.class);
        var metrics = mock(MetricSnapshotRepository.class);
        var service = new AgentServiceImpl(agents, metrics, mock(com.easyshell.server.service.HostIdentityService.class),
                mock(com.easyshell.server.security.AgentCredentialGenerationValidator.class),
                mock(com.easyshell.server.service.AgentCredentialGate.class),
                mock(com.easyshell.server.service.AuditLogService.class),
                mock(com.easyshell.server.service.AgentRuntimeService.class));
        Agent agent = new Agent();
        agent.setId("host");
        when(agents.findById("host")).thenReturn(Optional.of(agent));
        var credential = mock(AgentCredentialContext.class);
        when(credential.agentId()).thenReturn("host");
        var request = new AgentHeartbeatRequest();
        request.setAgentId("host");
        @SuppressWarnings("unchecked")
        var snapshots = (java.util.Map<String, LocalDateTime>) ReflectionTestUtils.getField(service, "lastSnapshot");
        snapshots.put("host", LocalDateTime.now().minusSeconds(61));

        service.heartbeat(request, "127.0.0.1", credential);

        verify(metrics, times(1)).save(any());
    }
}
