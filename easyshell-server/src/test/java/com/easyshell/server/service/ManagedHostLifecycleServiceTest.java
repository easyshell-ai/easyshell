package com.easyshell.server.service;

import com.easyshell.server.service.provision.HostProvisionSettings;
import com.easyshell.server.service.provision.JschHostProvisionTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ManagedHostLifecycleServiceTest {

    private JdbcTemplate jdbc;
    private JschHostProvisionTransport transport;
    private AgentBootstrapService bootstrap;
    private ManagedHostLifecycleService service;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:managed_lifecycle_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE host_credential(id BIGINT PRIMARY KEY,ip VARCHAR(64),ssh_port INT,"
                + "ssh_username VARCHAR(64),auth_type VARCHAR(16),ssh_password_encrypted VARCHAR(512),"
                + "ssh_private_key_encrypted TEXT,target_revision BIGINT,archived_at TIMESTAMP(6))");
        jdbc.execute("CREATE TABLE host_managed_install(id VARCHAR(36) PRIMARY KEY,agent_id VARCHAR(64),"
                + "credential_id BIGINT,revision BIGINT,lifecycle VARCHAR(24),target_revision BIGINT,"
                + "config_sha256 VARCHAR(64),unit_sha256 VARCHAR(64),created_at TIMESTAMP(6),"
                + "updated_at TIMESTAMP(6))");
        jdbc.update("INSERT INTO host_credential VALUES(2,'192.0.2.10',22,'root','password','encrypted',NULL,1,NULL)");
        jdbc.update("INSERT INTO host_managed_install VALUES('install-1','agent-1',2,3,'INSTALLED',1,"
                + "NULL,NULL,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))");
        var settings = mock(HostProvisionSettings.class);
        when(settings.freeze()).thenReturn(new HostProvisionSettings.Snapshot(
                "https://shell.example.com", "secret", "/tmp/known-hosts", "/tmp/artifacts",
                "", "", "", "1.2.2-lite-rc.1", "go1.26.0",
                new byte[]{1}));
        transport = mock(JschHostProvisionTransport.class);
        when(transport.runShell(any(), anyString(), anyInt())).thenAnswer(invocation -> {
            String command = invocation.getArgument(1);
            if (command.contains("sha256sum")) {
                return "a".repeat(64) + "  /opt/easyshell/configs/agent.yaml\n"
                        + "b".repeat(64) + "  /etc/systemd/system/easyshell-agent.service\n";
            }
            return "ok";
        });
        bootstrap = mock(AgentBootstrapService.class);
        when(bootstrap.createReinstall("agent-1", 7L, "tester")).thenReturn(new AgentBootstrapService.Created(
                "session-1", "token", "agent-1", "bound", "REINSTALL", "bound", 2L,
                "https://shell.example.com", "host-1", "curl command", java.util.List.of()));
        service = new ManagedHostLifecycleService(jdbc, settings, transport, bootstrap);
    }

    @Test
    void managedReinstallExecutesOverSshUpdatesProofAndMarksAuto() throws Exception {
        var created = service.reinstall("agent-1", 7L, "tester");

        assertThat(created).isNotNull();
        assertThat(created.autoExecuted()).isTrue();
        assertThat(created.executionStatus()).isEqualTo("COMPLETED");
        verify(transport, org.mockito.Mockito.times(2)).runShell(any(), anyString(), anyInt());
        assertThat(jdbc.queryForObject("SELECT revision FROM host_managed_install WHERE id='install-1'", Long.class))
                .isEqualTo(4L);
        assertThat(jdbc.queryForObject("SELECT config_sha256 FROM host_managed_install WHERE id='install-1'", String.class))
                .isEqualTo("a".repeat(64));
        assertThat(jdbc.queryForObject("SELECT unit_sha256 FROM host_managed_install WHERE id='install-1'", String.class))
                .isEqualTo("b".repeat(64));
    }

    @Test
    void unmanagedAgentReturnsNullSoControllerCanKeepTheCommandFallback() throws Exception {
        assertThat(service.reinstall("unknown", 7L, "tester")).isNull();
    }
}
