package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.provision.HostProvisionSettings;
import com.easyshell.server.service.provision.JschHostProvisionTransport;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ManagedHostLifecycleServiceTest {

    private static final ReviewedHost MANAGED = new ReviewedHost("agent-1", 2L);
    private static final ReviewedHost MANUAL = new ReviewedHost("agent-2", 2L);
    private JdbcTemplate jdbc;
    private JschHostProvisionTransport transport;
    private AgentBootstrapService bootstrap;
    private ManagedHostLifecycleService service;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO agent(id,hostname,ip,status,registered_at) VALUES"
                + "('agent-1','one','192.0.2.10',1,CURRENT_TIMESTAMP),('agent-2','two','192.0.2.20',1,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('agent-1',2,1),('agent-2',2,1)");
        credential(2L, "192.0.2.10");
        jdbc.update("INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,arch,"
                        + "host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,revision,created_at,updated_at) "
                        + "VALUES('install-1',2,'attempt',?,1,'agent-1','amd64',?,?,?,?, '/etc/systemd/system/easyshell-agent.service',"
                        + "'{}','INSTALLED',3,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
                "c".repeat(64), "a".repeat(64), "b".repeat(64), "d".repeat(64), "e".repeat(64));
        var settings = mock(HostProvisionSettings.class);
        when(settings.freeze()).thenReturn(new HostProvisionSettings.Snapshot(
                "https://shell.example.com", "secret", "/tmp/known-hosts", "/tmp/artifacts",
                "", "", "", "2.0.0", "go1.26.0",
                new byte[]{1}));
        transport = mock(JschHostProvisionTransport.class);
        when(transport.runShell(any(), anyString(), anyInt(), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return "ok";
        });
        bootstrap = mock(AgentBootstrapService.class);
        when(bootstrap.createModeSwitch(MANUAL, "bound", true, 7L, "tester", null))
                .thenReturn(new AgentBootstrapService.Created("session-2", "token", "agent-2", "bound",
                        "SWITCH_MODE", "legacy", 2L, "https://shell.example.com", "host-2",
                        "curl command", java.util.List.of()));
        service = new ManagedHostLifecycleService(jdbc, settings, transport, bootstrap,
                new DataSourceTransactionManager(dataSource));
        when(bootstrap.status(eq("agent-1"), anyString())).thenReturn(new AgentBootstrapService.SessionView(
                "id", "agent-1", "bound", "MIGRATE_URL", "bound", "WAITING", null, null, null, null, null, 2L));
    }

    private void credential(long id, String ip) {
        jdbc.update("INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,ssh_password_encrypted,"
                + "provision_status,target_revision,host_key_sha256) VALUES(?,?,22,'root','password','encrypted','SAVED',1,?)",
                id, ip, "a".repeat(64));
    }

    private static AgentBootstrapService.ManagedTarget target() {
        return new AgentBootstrapService.ManagedTarget("install-1", 3L, 2L);
    }

    @Test
    void boundMigrationUsesTheSamePreflightAndInstaller() throws Exception {
        when(bootstrap.createManagedConnectionMigration(MANAGED, "https://new.example.com", true, 7L, "tester", target()))
                .thenReturn(new AgentBootstrapService.Created("migration", "token", "agent-1", "bound",
                        "MIGRATE_URL", "bound", 2L, "https://new.example.com", "host-1", "curl command", java.util.List.of()));
        assertThat(service.migrate(MANAGED, "https://new.example.com", true, 7L, "tester").mode()).isEqualTo("bound");
        var order = inOrder(transport, bootstrap);
        order.verify(transport).runShell(any(), contains("/api/health"), eq(20_000), anyString());
        order.verify(bootstrap).createManagedConnectionMigration(MANAGED, "https://new.example.com", true, 7L, "tester", target());
        order.verify(transport).runShell(any(), contains("curl command"), eq(120_000), anyString());
    }

    @Test
    void changedModeSwitchRouteRequiresExplicitReconfirmation() {
        assertThat(service.canSwitchModeAutomatically("agent-1")).isTrue();
        assertThat(service.canSwitchModeAutomatically("agent-2")).isFalse();
        assertThatThrownBy(() -> service.switchMode(MANAGED, "legacy", true, 7L, "tester", false))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("MODE_SWITCH_METHOD_CHANGED"));
        assertThatThrownBy(() -> service.switchMode(MANUAL, "bound", true, 7L, "tester", true))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("MODE_SWITCH_METHOD_CHANGED"));
        verifyNoInteractions(bootstrap, transport);
    }

    @Test
    void confirmedManagedSwitchExecutesTheExistingSshPath() throws Exception {
        when(bootstrap.createModeSwitch(MANAGED, "legacy", true, 7L, "tester", target()))
                .thenReturn(new AgentBootstrapService.Created("switch", "token", "agent-1", "legacy",
                        "SWITCH_MODE", "bound", 2L, "https://shell.example.com", "host-1", "curl command", java.util.List.of()));
        var result = service.switchMode(MANAGED, "legacy", true, 7L, "tester", true);
        assertThat(result.autoExecuted()).isTrue();
        assertThat(result.executionStatus()).isEqualTo("WAITING");
        assertThat(result.command()).isNull();
        verify(transport).runShell(any(), contains("bash -o pipefail"), eq(120_000), eq("a".repeat(64)));
    }

    @Test
    void failedHealthCheckDoesNotCreateAMigrationSession() throws Exception {
        when(transport.runShell(any(), contains("https://new.example.com/api/health"), eq(20_000), anyString()))
                .thenThrow(new IllegalStateException("unreachable"));
        assertThatThrownBy(() -> service.migrate(MANAGED, "https://new.example.com", true, 7L, "tester"))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo("AGENT_MIGRATION_TARGET_UNVERIFIED"));
        verifyNoInteractions(bootstrap);
        verify(transport, never()).runShell(any(), anyString(), eq(120_000), anyString());
    }

    @Test
    void sshFailureLeavesTheOperationOpenForAuthenticatedReconciliation() throws Exception {
        when(bootstrap.createManagedConnectionMigration(MANAGED, "https://new.example.com", true, 7L, "tester", target()))
                .thenReturn(new AgentBootstrapService.Created("migration", "token", "agent-1", "legacy",
                        "MIGRATE_URL", "legacy", 2L, "https://new.example.com", "host-1", "curl command", java.util.List.of()));
        when(transport.runShell(any(), contains("curl command"), eq(120_000), anyString()))
                .thenThrow(new IllegalStateException("installer failed"));
        var result = service.migrate(MANAGED, "https://new.example.com", true, 7L, "tester");
        assertThat(result.id()).isEqualTo("migration");
        assertThat(result.executionStatus()).isEqualTo("UNKNOWN");
        assertThat(result.command()).isNull();
        var order = inOrder(transport, bootstrap);
        order.verify(transport).runShell(any(), contains("/api/health"), eq(20_000), anyString());
        order.verify(bootstrap).createManagedConnectionMigration(MANAGED, "https://new.example.com", true, 7L, "tester", target());
        order.verify(transport).runShell(any(), contains("curl command"), eq(120_000), anyString());
        order.verify(bootstrap).status("agent-1", "migration");
    }

    @Test
    void savedPinnedCredentialDoesNotGrantLifecycleAccessByIp() {
        credential(3L, "192.0.2.20");
        assertThat(service.switchMode(MANUAL, "bound", true, 7L, "tester", false).command()).isEqualTo("curl command");
        verifyNoInteractions(transport);
    }

    @Test
    void staleIdentityBlocksBothAutomaticSwitchAndMigrationBeforeAnySshOrSession() {
        jdbc.update("UPDATE host_identity SET generation=3 WHERE agent_id='agent-1'");
        assertThatThrownBy(() -> service.switchMode(MANAGED, "legacy", true, 7L, "tester", true))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("HOST_GENERATION_CHANGED"));
        assertThatThrownBy(() -> service.migrate(MANAGED, "https://new.example.com", true, 7L, "tester"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("HOST_GENERATION_CHANGED"));
        verifyNoInteractions(bootstrap, transport);
    }

    @Test
    void caseInsensitiveLookupCannotAuthorizeDifferentLedgerOrAgentSpelling() {
        jdbc.update("UPDATE host_identity SET agent_id='AGENT-1' WHERE agent_id='agent-1'");
        jdbc.execute("ALTER TABLE host_identity ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        for (String id : new String[]{"agent-1", "AGENT-1"}) {
            assertThatThrownBy(() -> service.migrate(new ReviewedHost(id, 2L), "https://new.example.com", true, 7L, "tester"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("HOST_GENERATION_CHANGED"));
        }
        verifyNoInteractions(bootstrap, transport);
    }
}
