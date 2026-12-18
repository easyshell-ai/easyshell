package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentRegisterRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.service.AgentCredentialGate;
import com.easyshell.server.service.AgentService;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.RegistrationAuthority;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentServiceImplRegistrationTest {

    private final AgentRepository agents = mock(AgentRepository.class);
    private final MetricSnapshotRepository metrics = mock(MetricSnapshotRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final AgentCredentialGenerationValidator validator = mock(AgentCredentialGenerationValidator.class);
    private final AgentCredentialGate gate = mock(AgentCredentialGate.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AgentServiceImpl service = new AgentServiceImpl(agents, metrics, identities, validator, gate, audit, mock(com.easyshell.server.service.AgentRuntimeService.class));

    private AgentRegisterRequest request() {
        var request = new AgentRegisterRequest();
        request.setAgentId("host");
        request.setHostname("host");
        request.setIp("192.0.2.10");
        return request;
    }

    @Test
    void registrationCannotActivateAnAliasOfTheStoredIdentityOrAgent() {
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("HOST", 2, true));
        var error = assertThrows(BusinessException.class,
                () -> service.register(request(), "127.0.0.1", RegistrationAuthority.registerSecret()));
        assertEquals("AGENT_IDENTITY_CHANGED", error.getErrorCode());
        verifyNoInteractions(validator, agents);

        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 2, true));
        when(validator.permitsLegacyLocked("host")).thenReturn(true);
        Agent alias = new Agent();
        alias.setId("HOST");
        when(agents.findById("host")).thenReturn(Optional.of(alias));
        var mismatch = assertThrows(BusinessException.class,
                () -> service.register(request(), "127.0.0.1", RegistrationAuthority.registerSecret()));
        assertEquals("AGENT_IDENTITY_CHANGED", mismatch.getErrorCode());
        verify(identities, never()).activate(any());
        verify(agents, never()).save(any());
        verifyNoInteractions(audit);
    }

    @Test
    void retiredHostCannotRegisterWithSharedSecret() {
        var identity = new HostIdentityService.Identity("host", 1, false);
        when(identities.lock("host")).thenReturn(identity);
        when(identities.retired(identity)).thenReturn(true);
        when(validator.permitsLegacyLocked("host")).thenReturn(true);

        var error = assertThrows(BusinessException.class,
                () -> service.register(request(), "127.0.0.1", RegistrationAuthority.registerSecret()));

        assertEquals(409, error.getCode());
        verify(identities, never()).activate(any());
        verify(agents, never()).save(any());
        verifyNoInteractions(audit);
    }

    @Test
    void retiredHostCannotRegisterWithLegacyAgentToken() {
        var identity = new HostIdentityService.Identity("host", 1, false);
        when(identities.lock("host")).thenReturn(identity);
        when(identities.retired(identity)).thenReturn(true);
        when(validator.permitsLegacyLocked("host")).thenReturn(true);

        var error = assertThrows(BusinessException.class,
                () -> service.register(request(), "127.0.0.1", RegistrationAuthority.legacyToken()));

        assertEquals(409, error.getCode());
        verify(identities, never()).activate(any());
        verifyNoInteractions(audit);
    }

    @Test
    void retiredHostNeedsAnExplicitUserReactivateAndIsAudited() {
        var identity = new HostIdentityService.Identity("host", 1, false);
        when(identities.lock("host")).thenReturn(identity);
        when(identities.retired(identity)).thenReturn(true);
        when(validator.permitsLegacyLocked("host")).thenReturn(true);
        when(identities.activate(identity)).thenReturn(new HostIdentityService.Identity("host", 2, true));
        when(agents.findById("host")).thenReturn(Optional.empty());
        when(agents.save(any())).thenAnswer(call -> call.getArgument(0));

        var withoutConfirm = request();
        var error = assertThrows(BusinessException.class, () -> service.register(withoutConfirm, "127.0.0.1",
                RegistrationAuthority.user(7L, "alice")));
        assertEquals(409, error.getCode());
        verify(identities, never()).activate(any());

        var confirmed = request();
        confirmed.setReactivate(true);
        AgentService.Registration registration = service.register(confirmed, "127.0.0.1",
                RegistrationAuthority.user(7L, "alice"));

        assertEquals(2, registration.generation());
        verify(audit).logSync(eq(7L), eq("alice"), eq("AGENT_REACTIVATE"), eq("agent"), eq("host"),
                anyString(), isNull(), eq("success"));
    }

    @Test
    void brandNewIdentityRegistersWithSharedSecretAtGenerationOne() {
        var identity = new HostIdentityService.Identity("host", 0, false);
        when(identities.lock("host")).thenReturn(identity);
        when(identities.retired(identity)).thenReturn(false);
        when(validator.permitsLegacyLocked("host")).thenReturn(true);
        when(identities.activate(identity)).thenReturn(new HostIdentityService.Identity("host", 1, true));
        when(agents.findById("host")).thenReturn(Optional.empty());
        when(agents.save(any())).thenAnswer(call -> call.getArgument(0));

        AgentService.Registration registration = service.register(request(), "127.0.0.1",
                RegistrationAuthority.registerSecret());

        assertEquals(1, registration.generation());
        verifyNoInteractions(audit);
    }

    @Test
    void agentCredentialsCannotSendTheReactivateFlag() {
        var request = request();
        request.setReactivate(true);

        var error = assertThrows(BusinessException.class,
                () -> service.register(request, "127.0.0.1", RegistrationAuthority.legacyToken()));

        assertEquals(400, error.getCode());
        verifyNoInteractions(identities, agents, audit);
    }
}
