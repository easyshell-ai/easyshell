package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AgentBootstrapService;
import com.easyshell.server.service.AgentConfigService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.ManagedHostLifecycleService;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.PostMapping;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class HostAgentLifecycleControllerTest {
    private final AgentBootstrapService bootstrap = mock(AgentBootstrapService.class);
    private final HostAclService acl = mock(HostAclService.class);
    private final ManagedHostLifecycleService lifecycle = mock(ManagedHostLifecycleService.class);
    private final HostProvisionAttempts attempts = mock(HostProvisionAttempts.class);
    private final HostAgentLifecycleController controller = new HostAgentLifecycleController(
            bootstrap, mock(AgentConfigService.class), acl, lifecycle, attempts);
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final ActiveUser actor = new ActiveUser(7L, "owner");

    @BeforeEach void authorize() {
        when(acl.canAccess(7L, "agent")).thenReturn(true);
    }

    @Test void newRouteRequiresExplicitConfirmationAndQueuesManagedReinstall() throws NoSuchMethodException {
        var method = HostAgentLifecycleController.class.getMethod("queueReinstall", String.class,
                HostAgentLifecycleController.ReinstallRequest.class, ActiveUser.class, jakarta.servlet.http.HttpServletResponse.class);
        assertThat(method.getAnnotation(PostMapping.class).value())
                .containsExactly("/{agentId}/reinstall-attempt");
        assertThatThrownBy(() -> controller.queueReinstall("agent", null, actor, response))
                .isInstanceOf(BusinessException.class).hasMessage("EXPLICIT_CONFIRMATION_REQUIRED");
        verifyNoInteractions(bootstrap, lifecycle, attempts);

        when(attempts.reinstallCredentialForAgent("agent")).thenReturn(2L);
        when(attempts.prepareConfirmation(2L, "REINSTALL")).thenReturn(new HostProvisionAttempts.Confirmation(
                "confirmation", "REINSTALL", "installation", 1, 1, "digest", Instant.now()));
        when(attempts.consumeConfirmation(2L, "confirmation")).thenReturn("attempt");
        var result = controller.queueReinstall("agent", new HostAgentLifecycleController.ReinstallRequest(true), actor, response).getData();
        assertThat(result.ticket()).isEqualTo(new HostAgentLifecycleController.ReinstallTicket("attempt", 2L));
        assertThat(result.session()).isNull();
        verifyNoInteractions(bootstrap, lifecycle);
    }

    @Test void compatibilityRouteReturnsACommandDirectlyAndNeverQueues() throws Exception {
        var method = HostAgentLifecycleController.class.getMethod("reinstall", String.class,
                HostAgentLifecycleController.ReinstallRequest.class, ActiveUser.class, jakarta.servlet.http.HttpServletResponse.class);
        assertThat(method.getAnnotation(PostMapping.class).value()).containsExactly("/{agentId}/reinstall");
        assertThatThrownBy(() -> controller.reinstall("agent", null, actor, response))
                .hasMessage("EXPLICIT_CONFIRMATION_REQUIRED");
        verifyNoInteractions(bootstrap, lifecycle, attempts);

        var session = new AgentBootstrapService.Created("session", "token", "agent", "legacy", "REINSTALL",
                "legacy", 1L, "https://server.example.test", "host", "command", List.of());
        when(bootstrap.createReinstall("agent", 7L, "owner")).thenReturn(session)
                .thenThrow(new BusinessException(409, "MANAGED_REINSTALL_CONFIRMATION_REQUIRED"));
        var confirmed = new HostAgentLifecycleController.ReinstallRequest(true);
        assertThat(controller.reinstall("agent", confirmed, actor, response).getData()).isEqualTo(session);
        assertThatThrownBy(() -> controller.reinstall("agent", confirmed, actor, response))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(409));
        verifyNoInteractions(lifecycle, attempts);
    }

    @Test void manualCommandRequiresNoManagedInstall() {
        when(attempts.reinstallCredentialForAgent("agent"))
                .thenThrow(new BusinessException(409, "PROVEN_MANAGED_INSTALL_REQUIRED"));
        var confirmed = new HostAgentLifecycleController.ReinstallRequest(true);
        assertThatThrownBy(() -> controller.queueReinstall("agent", confirmed, actor, response))
                .hasMessage("PROVEN_MANAGED_INSTALL_REQUIRED");
        verifyNoInteractions(bootstrap, lifecycle);

        doReturn(null).when(attempts).reinstallCredentialForAgent("agent");
        var session = new AgentBootstrapService.Created("session", "token", "agent", "legacy", "REINSTALL",
                "legacy", 1L, "https://server.example.test", "host", "command", List.of());
        when(bootstrap.createReinstall("agent", 7L, "owner")).thenReturn(session);
        var result = controller.queueReinstall("agent", confirmed, actor, response).getData();
        assertThat(result.session()).isEqualTo(session);
        assertThat(result.ticket()).isNull();
    }
}
