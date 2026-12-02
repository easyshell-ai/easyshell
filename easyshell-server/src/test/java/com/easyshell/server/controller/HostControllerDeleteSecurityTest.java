package com.easyshell.server.controller;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.prepost.PreAuthorize;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class HostControllerDeleteSecurityTest {
    @Mock UserRepository users;
    @Mock AgentRepository agents;
    @Mock AgentTagRepository tags;
    @Mock MetricSnapshotRepository metrics;
    @Mock HostCredentialRepository credentials;
    @Mock HostProvisionService provision;
    @Mock HostIdentityService identities;
    @Mock HostLifecycleService lifecycle;
    @Mock HostUninstallService uninstall;
    @Mock AgentRuntimeService runtimeService;
    @Mock AuditLogService audit;
    @InjectMocks HostController controller;
    @org.junit.jupiter.api.BeforeEach void injectAudit() {
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"audit",audit);
    }

    private final ActiveUser actor = new ActiveUser(7L, "operator");

    @Test
    void bothEndpointsRequireMethodRoleAndResolvedUser() throws Exception {
        for (var method : List.of(HostController.class.getMethod("deleteHost", String.class, boolean.class, boolean.class, ActiveUser.class),
                HostController.class.getMethod("deleteCredential", Long.class, ActiveUser.class))) {
            assertEquals("hasRole('USER')", method.getAnnotation(PreAuthorize.class).value());
            assertTrue(java.util.Arrays.stream(method.getParameters())
                    .anyMatch(parameter -> parameter.isAnnotationPresent(
                            com.easyshell.server.security.CurrentUser.class)));
        }
    }

    @Test
    void controllerNeverReloadsOrChecksTheAccountItself() {
        controller.deleteHost("a", false, false, actor);
        controller.deleteCredential(2L, actor);
        verifyNoInteractions(users);
        verify(lifecycle).removeHost("a", 7L, "operator", false);
        verifyNoInteractions(credentials, identities, agents);
        verify(provision).deleteById(2L);
    }

    @Test
    void activeAccountRetiresIdentityAndKeepsCredentials() {
        Agent agent = new Agent();
        agent.setId("a");
        when(lifecycle.removeHost("a", 7L, "operator", false)).thenReturn(agent);
        controller.deleteHost("a", false, false, actor);
        controller.deleteCredential(2L, actor);
        verify(lifecycle).removeHost("a", 7L, "operator", false);
        verifyNoInteractions(credentials, identities, agents);
        verify(provision).deleteById(2L);
    }

    @Test
    void disabledAndAnonymousAccountsAreRejectedBeforeTheController() {
        User disabled = new User();
        disabled.setId(7L);
        disabled.setStatus(0);
        when(users.findById(7L)).thenReturn(java.util.Optional.of(disabled));
        var access = new com.easyshell.server.security.LiteUserAccess(users);
        assertEquals(403, assertThrows(com.easyshell.server.common.exception.BusinessException.class,
                () -> access.requireActive(7L)).getCode());
        assertEquals(401, assertThrows(com.easyshell.server.common.exception.BusinessException.class,
                () -> access.requireActive((Long) null)).getCode());
        verifyNoInteractions(lifecycle, provision);
    }
}
