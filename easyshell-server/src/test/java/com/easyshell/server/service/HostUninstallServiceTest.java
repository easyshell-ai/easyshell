package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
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
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final HostUninstallService service = new HostUninstallService(agents, attempts, lifecycle, jdbc);

    HostUninstallServiceTest() {
        Agent agent = new Agent();
        agent.setId("ag-1");
        when(agents.findById("ag-1")).thenReturn(Optional.of(agent));
    }

    @Test void managedInfoQueuesWithoutWaitingForTheRemoteAttempt() {
        when(attempts.managedCredentialForAgent("ag-1")).thenReturn(4L);
        var confirmation = new HostProvisionAttempts.Confirmation("c", "UNINSTALL", "i", 1, 1, "", Instant.now());
        when(attempts.prepareConfirmation(4L, "UNINSTALL")).thenReturn(confirmation);
        when(attempts.consumeConfirmation(4L, "c")).thenReturn("attempt-1");

        assertThat(service.info("ag-1")).isEqualTo(new HostUninstallService.Info(true, null));
        var ticket = service.requestUninstall("ag-1", 7L, "operator", false);

        assertThat(ticket).isEqualTo(new HostUninstallService.UninstallTicket("attempt-1", 4L));
        verify(attempts).prepareConfirmation(4L, "UNINSTALL");
        verify(attempts).consumeConfirmation(4L, "c");
        verify(attempts, never()).awaitTerminal(anyString(), anyLong());
        verify(lifecycle).activeJobs("ag-1");
        verify(lifecycle, never()).removeHost(any(), anyLong(), any(), anyBoolean());
    }

    @Test void terminalUninstallIsFinalizedWhenTheOriginalRequestDisappeared() {
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(Map.of(
                "id", "attempt-1", "initiated_by", 7L, "actor_name", "operator", "agent_id", "ag-1")));
        when(jdbc.update(startsWith("UPDATE host_provision_attempt SET finalize_state=?,finalize_started_at"),
                 eq("PROCESSING"), any(java.sql.Timestamp.class), any(java.sql.Timestamp.class),
                 eq("attempt-1"), eq("PENDING"), eq("FAILED"))).thenReturn(1);

        service.finalizeCompletedUninstalls();

        verify(lifecycle).finalizeManagedUninstall(eq("attempt-1"), eq("ag-1"), any(java.sql.Timestamp.class));
        verify(lifecycle, never()).removeHost(any(), anyLong(), any(), anyBoolean());
    }

    @Test void finalizerDoesNotRetireWhenAnotherFinalizerClaimedTheAttempt() {
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(Map.of(
                "id", "attempt-1", "initiated_by", 7L, "actor_name", "operator", "agent_id", "ag-1")));
        when(jdbc.update(startsWith("UPDATE host_provision_attempt SET finalize_state=?,finalize_started_at"),
                 eq("PROCESSING"), any(java.sql.Timestamp.class), any(java.sql.Timestamp.class),
                 eq("attempt-1"), eq("PENDING"), eq("FAILED"))).thenReturn(0);

        service.finalizeCompletedUninstalls();

        verifyNoInteractions(lifecycle);
    }

    @Test void manualInfoProvidesOnlyACommand() {
        when(attempts.managedCredentialForAgent("ag-1")).thenReturn(null);
        var info = service.info("ag-1");
        assertThat(info.managed()).isFalse();
        assertThat(info.command()).contains("ag-1", "/opt/easyshell");
    }

    @Test void unmanagedUninstallNeverQueuesOrDeletesTheHost() {
        when(attempts.managedCredentialForAgent("ag-1")).thenReturn(null);
        assertThatThrownBy(() -> service.requestUninstall("ag-1", 7L, "operator", false))
                .hasMessage("UNINSTALL_NOT_MANAGED");
        verifyNoInteractions(lifecycle);
        verify(attempts, never()).consumeConfirmation(anyLong(), anyString());
    }
}
