package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class HostUninstallServiceTest {
    private final AgentRepository agents = mock(AgentRepository.class);
    private final HostProvisionAttempts attempts = mock(HostProvisionAttempts.class);
    private final HostLifecycleService lifecycle = mock(HostLifecycleService.class);
    private final HostUninstallService service = new HostUninstallService(agents, attempts, lifecycle);

    HostUninstallServiceTest() {
        Agent agent = new Agent();
        agent.setId("ag-1");
        when(agents.findById("ag-1")).thenReturn(Optional.of(agent));
    }

    @Test void managedInfoAndBlockingUninstallRetireAfterRemoteSuccess() {
        when(attempts.managedCredentialForAgent("ag-1")).thenReturn(4L);
        var confirmation = new HostProvisionAttempts.Confirmation("c", "UNINSTALL", "i", 1, 1, "", Instant.now());
        when(attempts.prepareConfirmation(4L, "UNINSTALL")).thenReturn(confirmation);
        when(attempts.consumeConfirmation(4L, "c")).thenReturn("attempt-1");
        when(attempts.awaitTerminal("attempt-1", 240_000)).thenReturn("UNINSTALLED");

        assertThat(service.info("ag-1")).isEqualTo(new HostUninstallService.Info(true, null));
        service.uninstallAndDelete("ag-1", 7L, "operator", false);

        verify(attempts).prepareConfirmation(4L, "UNINSTALL");
        verify(attempts).consumeConfirmation(4L, "c");
        verify(lifecycle).removeHost("ag-1", 7L, "operator", false);
    }

    @Test void manualInfoProvidesOnlyACommand() {
        when(attempts.managedCredentialForAgent("ag-1")).thenReturn(null);
        var info = service.info("ag-1");
        assertThat(info.managed()).isFalse();
        assertThat(info.command()).contains("ag-1", "/opt/easyshell");
    }

    @Test void unmanagedAndFailedRemoteUninstallNeverDeleteTheHost() {
        when(attempts.managedCredentialForAgent("ag-1")).thenReturn(null);
        assertThatThrownBy(() -> service.uninstallAndDelete("ag-1", 7L, "operator", false))
                .hasMessage("UNINSTALL_NOT_MANAGED");
        verifyNoInteractions(lifecycle);

        when(attempts.managedCredentialForAgent("ag-1")).thenReturn(4L);
        var confirmation = new HostProvisionAttempts.Confirmation("c", "UNINSTALL", "i", 1, 1, "", Instant.now());
        when(attempts.prepareConfirmation(4L, "UNINSTALL")).thenReturn(confirmation);
        when(attempts.consumeConfirmation(4L, "c")).thenReturn("attempt-2");
        when(attempts.awaitTerminal("attempt-2", 240_000)).thenReturn("FAILED");
        assertThatThrownBy(() -> service.uninstallAndDelete("ag-1", 7L, "operator", false))
                .hasMessage("UNINSTALL_FAILED");
        verify(lifecycle, never()).removeHost(any(), anyLong(), any(), anyBoolean());
    }
}
