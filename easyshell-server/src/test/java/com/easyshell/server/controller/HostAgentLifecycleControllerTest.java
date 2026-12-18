package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AgentBootstrapService;
import com.easyshell.server.service.AgentConfigService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.ManagedHostLifecycleService;
import com.easyshell.server.service.ReviewedHost;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class HostAgentLifecycleControllerTest {
    private final AgentBootstrapService bootstrap = mock(AgentBootstrapService.class);
    private final AgentConfigService config = mock(AgentConfigService.class);
    private final HostAclService acl = mock(HostAclService.class);
    private final ManagedHostLifecycleService lifecycle = mock(ManagedHostLifecycleService.class);
    private final HostProvisionAttempts attempts = mock(HostProvisionAttempts.class);
    private final HostAgentLifecycleController controller = new HostAgentLifecycleController(
            bootstrap, config, acl, lifecycle, attempts);
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final ActiveUser actor = new ActiveUser(7L, "owner");

    @BeforeEach void authorize() {
        when(acl.canAccess(7L, "agent")).thenReturn(true);
    }

    @Test void generationAndSwitchMethodAreMandatoryBeforeRouting() throws Exception {
        for (Long generation : new Long[]{null, -1L, 0L}) {
            var mode = new HostAgentLifecycleController.ModeSwitchRequest("bound", true, false, generation);
            var migration = new HostAgentLifecycleController.ConnectionMigrationRequest("https://next.example", true, generation);
            assertMissingGeneration(() -> controller.modeSwitch("agent", mode, actor, response));
            assertMissingGeneration(() -> controller.migrateConnection("agent", migration, actor, response));
            assertMissingGeneration(() -> controller.updateAgentConfig("agent", generation, Map.of("logLevel", "info"), actor));
        }
        var fractional = new ObjectMapper().readValue("""
                {"targetMode":"bound","confirm":true,"expectedAutomatic":true,"expectedGeneration":2.5}
                """, HostAgentLifecycleController.ModeSwitchRequest.class);
        assertMissingGeneration(() -> controller.modeSwitch("agent", fractional, actor, response));
        var noMethod = new HostAgentLifecycleController.ModeSwitchRequest("bound", true, null, 2L);
        assertThatThrownBy(() -> controller.modeSwitch("agent", noMethod, actor, response))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo("MODE_SWITCH_METHOD_REQUIRED"));
        verifyNoInteractions(bootstrap, lifecycle, config);
    }

    private static void assertMissingGeneration(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getCode()).isEqualTo(400);
            assertThat(e.getErrorCode()).isEqualTo("HOST_GENERATION_REQUIRED");
        });
    }

    @Test void reviewedGenerationTravelsWithTheManualFallbackAndStaysOutsideConfigEdits() throws Exception {
        var host = new ReviewedHost("agent", 9L);
        var migration = new ObjectMapper().readValue("""
                {"targetUrl":"https://next.example","confirm":true,"expectedGeneration":9}
                """, HostAgentLifecycleController.ConnectionMigrationRequest.class);
        controller.migrateConnection("agent", migration, actor, response);
        verify(lifecycle).migrate(host, "https://next.example", true, 7L, "owner");
        verify(bootstrap).createConnectionMigration(host, "https://next.example", true, 7L, "owner");

        var method = HostAgentLifecycleController.class.getMethod("updateAgentConfig", String.class,
                Long.class, Map.class, ActiveUser.class);
        assertThat(method.getParameters()[1].getAnnotation(RequestHeader.class).value()).isEqualTo("X-Host-Generation");
        var edits = Map.<String, Object>of("logLevel", "warn");
        controller.updateAgentConfig("agent", 9L, edits, actor);
        verify(config).updateHostConfig(host, edits, 7L, "owner");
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
