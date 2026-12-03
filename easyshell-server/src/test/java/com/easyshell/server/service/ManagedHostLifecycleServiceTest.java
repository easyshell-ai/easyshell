package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.provision.HostProvisionSettings;
import com.easyshell.server.service.provision.JschHostProvisionTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ManagedHostLifecycleServiceTest {

    private JdbcTemplate jdbc;
    private JschHostProvisionTransport transport;
    private AgentBootstrapService bootstrap;
    private AgentRepository agents;
    private ManagedHostLifecycleService service;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:managed_lifecycle_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        // Keep this deliberately minimal fixture alive between JdbcTemplate calls.
        jdbc.execute("SET DB_CLOSE_DELAY -1");
        jdbc.execute("CREATE TABLE host_credential(id BIGINT PRIMARY KEY,ip VARCHAR(64),ssh_port INT,"
                + "ssh_username VARCHAR(64),auth_type VARCHAR(16),ssh_password_encrypted VARCHAR(512),"
                + "ssh_private_key_encrypted TEXT,target_revision BIGINT,archived_at TIMESTAMP(6),"
                + "host_key_sha256 VARCHAR(64))");
        jdbc.execute("CREATE TABLE agent(id VARCHAR(64) PRIMARY KEY,ip VARCHAR(64),reported_ip VARCHAR(64),"
                + "connection_ip VARCHAR(64))");
        jdbc.execute("CREATE TABLE host_managed_install(id VARCHAR(36) PRIMARY KEY,agent_id VARCHAR(64),"
                + "credential_id BIGINT,revision BIGINT,lifecycle VARCHAR(24),target_revision BIGINT,"
                + "binary_sha256 VARCHAR(64),config_sha256 VARCHAR(64),unit_sha256 VARCHAR(64),created_at TIMESTAMP(6),"
                + "updated_at TIMESTAMP(6),install_nonce VARCHAR(64),host_key_sha256 VARCHAR(64))");
        jdbc.update("INSERT INTO host_credential VALUES(2,'192.0.2.10',22,'root','password','encrypted',NULL,1,NULL,?)",
                "a".repeat(64));
        jdbc.update("INSERT INTO agent VALUES('agent-1','192.0.2.10','192.0.2.10',NULL)");
        jdbc.update("INSERT INTO host_managed_install VALUES('install-1','agent-1',2,3,'INSTALLED',1,"
                + "NULL,NULL,NULL,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),?,?)", "c".repeat(64), "a".repeat(64));
        var settings = mock(HostProvisionSettings.class);
        when(settings.freeze()).thenReturn(new HostProvisionSettings.Snapshot(
                "https://shell.example.com", "secret", "/tmp/known-hosts", "/tmp/artifacts",
                "", "", "", "2.0.0", "go1.26.0",
                new byte[]{1}));
        transport = mock(JschHostProvisionTransport.class);
        when(transport.runShell(any(), anyString(), anyInt(), anyString())).thenReturn("ok");
        bootstrap = mock(AgentBootstrapService.class);
        when(bootstrap.isBoundAgent("agent-1")).thenReturn(true);
        when(bootstrap.isBoundAgent("agent-2")).thenReturn(false);
        when(bootstrap.createReinstall("agent-1", 7L, "tester")).thenReturn(new AgentBootstrapService.Created(
                "session-1", "token", "agent-1", "bound", "REINSTALL", "bound", 2L,
                "https://shell.example.com", "host-1", "curl command", java.util.List.of()));
        when(bootstrap.createModeSwitch("agent-2", "bound", true, 7L, "tester"))
                .thenReturn(new AgentBootstrapService.Created("session-2", "token", "agent-2", "bound",
                        "SWITCH_MODE", "legacy", 2L, "https://shell.example.com", "host-2",
                        "curl command", java.util.List.of()));
        agents = mock(AgentRepository.class);
        when(agents.findById("agent-1")).thenReturn(java.util.Optional.of(agent("agent-1", "192.0.2.10")));
        when(agents.findById("agent-2")).thenReturn(java.util.Optional.of(agent("agent-2", "192.0.2.20")));
        when(agents.findById("agent-3")).thenReturn(java.util.Optional.of(agent("agent-3", "192.0.2.30")));
        service = new ManagedHostLifecycleService(jdbc, settings, transport, bootstrap);
        when(bootstrap.status(eq("agent-1"), anyString())).thenReturn(new AgentBootstrapService.SessionView(
                "id", "agent-1", "bound", "MIGRATE_URL", "bound", "WAITING", null, null, null, null, null, 2L));
        jdbc.update("UPDATE host_managed_install SET unit_sha256=?", "b".repeat(64));
    }

    private static AgentBootstrapService.ManagedTarget target() {
        return new AgentBootstrapService.ManagedTarget("install-1", 3L, 2L);
    }

    @Test
    void boundMigrationUsesTheSamePreflightAndInstaller() throws Exception {
        when(bootstrap.createManagedConnectionMigration("agent-1", "https://new.example.com", true, 7L, "tester", target()))
                .thenReturn(new AgentBootstrapService.Created("migration", "token", "agent-1", "bound",
                        "MIGRATE_URL", "bound", 2L, "https://new.example.com", "host-1", "curl command", java.util.List.of()));
        assertThat(service.migrate("agent-1", "https://new.example.com", true, 7L, "tester").mode()).isEqualTo("bound");
        var order = inOrder(transport, bootstrap);
        order.verify(transport).runShell(any(), contains("/api/health"), eq(20_000), anyString());
        order.verify(bootstrap).createManagedConnectionMigration("agent-1", "https://new.example.com", true, 7L, "tester", target());
        order.verify(transport).runShell(any(), contains("curl command"), eq(120_000), anyString());
    }

    @Test
    void changedModeSwitchRouteRequiresExplicitReconfirmation() throws Exception {
        assertThat(service.canSwitchModeAutomatically("agent-1")).isTrue();
        assertThat(service.canSwitchModeAutomatically("agent-2")).isFalse();
        assertThatThrownBy(() -> service.switchMode("agent-1", "legacy", true, 7L, "tester", false))
                .isInstanceOf(BusinessException.class).hasMessage("MODE_SWITCH_METHOD_CHANGED");
        assertThatThrownBy(() -> service.switchMode("agent-2", "bound", true, 7L, "tester", true))
                .isInstanceOf(BusinessException.class).hasMessage("MODE_SWITCH_METHOD_CHANGED");
        assertThat(service.switchMode("agent-2", "bound", true, 7L, "tester", false)).isNull();
        verify(bootstrap, never()).createModeSwitch(anyString(), anyString(), anyBoolean(), anyLong(), anyString());
        verifyNoSsh();
    }

    @Test
    void confirmedManagedSwitchExecutesTheExistingSshPath() throws Exception {
        when(bootstrap.createManagedModeSwitch("agent-1", "legacy", true, 7L, "tester", target()))
                .thenReturn(new AgentBootstrapService.Created("switch", "token", "agent-1", "legacy",
                        "SWITCH_MODE", "bound", 2L, "https://shell.example.com", "host-1", "curl command", java.util.List.of()));
        var result = service.switchMode("agent-1", "legacy", true, 7L, "tester", true);
        assertThat(result.autoExecuted()).isTrue();
        assertThat(result.executionStatus()).isEqualTo("WAITING");
        assertThat(result.command()).isNull();
        verify(transport).runShell(any(), contains("bash -o pipefail"), eq(120_000), eq("a".repeat(64)));
    }

    @Test
    void failedHealthCheckDoesNotCreateAMigrationSession() throws Exception {
        when(bootstrap.isBoundAgent("agent-1")).thenReturn(false);
        when(transport.runShell(any(), contains("https://new.example.com/api/health"), eq(20_000), anyString()))
                .thenThrow(new IllegalStateException("unreachable"));
        assertThatThrownBy(() -> service.migrate("agent-1", "https://new.example.com", true, 7L, "tester"))
                .isInstanceOf(BusinessException.class).hasMessage("AGENT_MIGRATION_TARGET_UNVERIFIED");
        verify(bootstrap, never()).createConnectionMigration(anyString(), anyString(), anyBoolean(), anyLong(), anyString());
        verify(transport, never()).runShell(any(), anyString(), eq(120_000), anyString());
    }

    @Test
    void sshFailureLeavesTheOperationOpenForAuthenticatedReconciliation() throws Exception {
        when(bootstrap.isBoundAgent("agent-1")).thenReturn(false);
        when(bootstrap.createManagedConnectionMigration("agent-1", "https://new.example.com", true, 7L, "tester", target()))
                .thenReturn(new AgentBootstrapService.Created("migration", "token", "agent-1", "legacy",
                        "MIGRATE_URL", "legacy", 2L, "https://new.example.com", "host-1", "curl command", java.util.List.of()));
        when(transport.runShell(any(), contains("curl command"), eq(120_000), anyString()))
                .thenThrow(new IllegalStateException("installer failed"));
        var result = service.migrate("agent-1", "https://new.example.com", true, 7L, "tester");
        assertThat(result.id()).isEqualTo("migration");
        assertThat(result.executionStatus()).isEqualTo("UNKNOWN");
        assertThat(result.command()).isNull();
        var order = inOrder(transport, bootstrap);
        order.verify(transport).runShell(any(), contains("/api/health"), eq(20_000), anyString());
        order.verify(bootstrap).createManagedConnectionMigration("agent-1", "https://new.example.com", true, 7L, "tester", target());
        order.verify(transport).runShell(any(), contains("curl command"), eq(120_000), anyString());
        order.verify(bootstrap).status("agent-1", "migration");
    }

    @Test
    void savedPinnedCredentialDoesNotGrantLifecycleAccessByIp() throws Exception {
        jdbc.update("INSERT INTO host_credential VALUES(3,'192.0.2.20',22,'root','password','encrypted',NULL,1,NULL,?)",
                "b".repeat(64));
        assertThat(service.switchMode("agent-2", "bound", true, 7L, "tester")).isNull();
        verifyNoSsh();
    }

    private void verifyNoSsh() throws Exception {
        verify(transport, never()).runShell(any(), anyString(), anyInt());
        verify(transport, never()).runShell(any(), anyString(), anyInt(), anyString());
    }

    private static Agent agent(String id, String ip) {
        Agent agent = new Agent();
        agent.setId(id);
        agent.setIp(ip);
        return agent;
    }
}
