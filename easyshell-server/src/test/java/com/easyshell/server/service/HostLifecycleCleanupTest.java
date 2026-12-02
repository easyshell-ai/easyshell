package com.easyshell.server.service;

import com.easyshell.server.common.exception.ActiveTasksException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HostLifecycleCleanupTest {

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AgentRepository agents;
    private AgentTagRepository tags;
    private MetricSnapshotRepository metrics;
    private UserRepository users;
    private AuditLogService audit;
    private HostLifecycleService service;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:host_delete_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        jdbc.execute("CREATE TABLE agent (id VARCHAR(64) PRIMARY KEY, runtime_json CLOB,"
                + "runtime_updated_at TIMESTAMP(6))");
        jdbc.execute("CREATE TABLE host_identity (agent_id VARCHAR(64) PRIMARY KEY,"
                + "generation BIGINT NOT NULL, active BOOLEAN NOT NULL)");
        jdbc.execute("CREATE TABLE job (id VARCHAR(64) PRIMARY KEY, agent_id VARCHAR(64) NOT NULL,"
                + "status INT NOT NULL)");
        jdbc.execute("CREATE TABLE agent_bound_key (agent_id VARCHAR(64), generation BIGINT,"
                + "public_key VARCHAR(128), PRIMARY KEY(agent_id,generation))");
        jdbc.execute("CREATE TABLE agent_key_challenge (challenge_hash CHAR(64) PRIMARY KEY,"
                + "agent_id VARCHAR(64), generation BIGINT)");
        jdbc.execute("CREATE TABLE agent_enrollment_token (token_hash CHAR(64) PRIMARY KEY,"
                + "agent_id VARCHAR(64), generation BIGINT)");
        jdbc.execute("CREATE TABLE agent_config_override (agent_id VARCHAR(64) PRIMARY KEY,"
                + "config_json CLOB)");
        jdbc.execute("CREATE TABLE agent_bootstrap_session (id VARCHAR(36) PRIMARY KEY,"
                + "agent_id VARCHAR(64))");
        jdbc.execute("CREATE TABLE host_credential (id BIGINT PRIMARY KEY, ip VARCHAR(64), archived_at TIMESTAMP(6))");
        jdbc.execute("CREATE TABLE host_managed_install (id VARCHAR(36) PRIMARY KEY,"
                + "credential_id BIGINT, agent_id VARCHAR(64))");

        jdbc.update("INSERT INTO agent(id,runtime_json,runtime_updated_at) VALUES ('a','{\"agentVersion\":\"1\"}',"
                + "CURRENT_TIMESTAMP(6))");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES ('a',3,TRUE)");
        jdbc.update("INSERT INTO agent_bound_key VALUES ('a',3,'public')");
        jdbc.update("INSERT INTO agent_key_challenge VALUES ('" + "a".repeat(64) + "','a',3)");
        jdbc.update("INSERT INTO agent_enrollment_token VALUES ('" + "b".repeat(64) + "','a',3)");
        jdbc.update("INSERT INTO agent_config_override VALUES ('a','{}')");
        jdbc.update("INSERT INTO agent_bootstrap_session VALUES ('s1','a')");
        jdbc.update("INSERT INTO host_credential(id,ip) VALUES (9,'10.0.0.9')");
        jdbc.update("INSERT INTO host_managed_install VALUES ('i1',9,'a')");

        agents = mock(AgentRepository.class);
        Agent agent = new Agent();
        agent.setId("a");
        agent.setHostname("demo");
        when(agents.findById("a")).thenReturn(Optional.of(agent));
        tags = mock(AgentTagRepository.class);
        when(tags.findByAgentId("a")).thenReturn(List.of());
        metrics = mock(MetricSnapshotRepository.class);
        users = mock(UserRepository.class);
        User user = new User();
        user.setUsername("operator");
        user.setStatus(1);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        audit = mock(AuditLogService.class);
        service = new HostLifecycleService(agents, tags, metrics,
                new HostIdentityService(jdbc, agents), users, audit, jdbc);
    }

    @Test
    void removesAgentScopedMaterialButKeepsIdentityLedgerAndSshCredentials() {
        tx.executeWithoutResult(status -> service.removeHost("a", 7L, "operator"));

        assertThat(count("agent_bound_key")).isZero();
        assertThat(count("agent_key_challenge")).isZero();
        assertThat(count("agent_enrollment_token")).isZero();
        assertThat(count("agent_config_override")).isZero();
        assertThat(count("agent_bootstrap_session")).isZero();
        assertThat(jdbc.queryForObject("SELECT runtime_json FROM agent WHERE id='a'", String.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT runtime_updated_at FROM agent WHERE id='a'",
                java.sql.Timestamp.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT active FROM host_identity WHERE agent_id='a'",
                Boolean.class)).isFalse();
        assertThat(count("host_credential")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT archived_at FROM host_credential WHERE id=9",
                java.sql.Timestamp.class)).isNotNull();
        assertThat(count("host_managed_install")).isEqualTo(1);
        verify(agents).deleteById("a");
        verify(audit).logSync(7L, "operator", "DELETE_HOST", "agent", "a",
                "Host record retired", null, "success");
    }

    @Test
    void activeJobsBlockDeletionUntilForceAndJobsAreNeverDeletedHere() {
        jdbc.update("INSERT INTO job(id,agent_id,status) VALUES ('j1','a',1)");

        assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                service.removeHost("a", 7L, "operator")))
                .isInstanceOfSatisfying(ActiveTasksException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isEqualTo("ACTIVE_TASKS");
                    assertThat(failure.getCount()).isEqualTo(1);
                });
        assertThat(count("agent_bound_key")).isEqualTo(1);

        tx.executeWithoutResult(status -> service.removeHost("a", 7L, "operator", true));
        assertThat(count("agent_bound_key")).isZero();
        assertThat(count("job")).isEqualTo(1);
        verify(audit).logSync(7L, "operator", "DELETE_HOST", "agent", "a",
                "Host record retired (forced)", null, "success");
    }

    @Test
    void optionalLifecycleTablesMayBeAbsentOnAnOlderDeployment() {
        jdbc.execute("DROP TABLE agent_config_override");
        jdbc.execute("DROP TABLE agent_bootstrap_session");

        tx.executeWithoutResult(status -> service.removeHost("a", 7L, "operator"));

        assertThat(count("agent_bound_key")).isZero();
        assertThat(count("host_credential")).isEqualTo(1);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
