package com.easyshell.server.service.impl;

import com.easyshell.server.model.dto.HostProvisionRequest;
import com.easyshell.server.model.entity.HostCredential;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.HostCredentialRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AgentBootstrapService;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import com.easyshell.server.util.CryptoUtils;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HostProvisionBoundSessionTest {

    @Test
    void boundProvisionAllocatesBootstrapSessionAndLinksCredential() {
        HostCredentialRepository credentials = mock(HostCredentialRepository.class);
        AgentBootstrapService bootstrap = mock(AgentBootstrapService.class);
        HostProvisionServiceImpl service = new HostProvisionServiceImpl(credentials, mock(AgentRepository.class),
                mock(CryptoUtils.class), mock(TransactionTemplate.class), mock(SystemConfigRepository.class));
        LiteUserAccess users = mock(LiteUserAccess.class);
        User user = new User();
        user.setId(7L);
        user.setUsername("tester");
        when(users.requireActive((org.springframework.security.core.Authentication) isNull())).thenReturn(user);
        when(credentials.save(any())).thenAnswer(invocation -> {
            HostCredential credential = invocation.getArgument(0);
            assertNull(credential.getId());
            assertEquals("session-1", credential.getBootstrapSessionId());
            credential.setId(11L);
            return credential;
        });
        when(bootstrap.createInstallSession(eq("bound"), eq("edge-bound"), eq("INSTALL"), eq(7L), eq("tester")))
                .thenReturn(new AgentBootstrapService.Created("session-1", "token", "ag_bound", "bound",
                        "INSTALL", null, 1L, "https://example.test", "edge-bound",
                        "curl command", List.of()));
        ReflectionTestUtils.setField(service, "users", users);
        HostProvisionAttempts attempts = mock(HostProvisionAttempts.class);
        when(attempts.metadata(11L)).thenReturn(java.util.Map.of());
        ReflectionTestUtils.setField(service, "attempts", attempts);
        ReflectionTestUtils.setField(service, "audit", mock(AuditLogService.class));
        ReflectionTestUtils.setField(service, "bootstrap", bootstrap);

        HostProvisionRequest request = new HostProvisionRequest();
        request.setIp("192.0.2.20");
        request.setSshUsername("root");
        request.setSshPassword("synthetic");
        request.setHostName("edge-bound");
        request.setAuthMode("bound");
        var result = service.provision(request);

        assertEquals("session-1", result.getBootstrapSessionId());
        var creation = inOrder(bootstrap, credentials);
        creation.verify(bootstrap).createInstallSession("bound", "edge-bound", "INSTALL", 7L, "tester");
        creation.verify(credentials).save(any(HostCredential.class));
    }
}
