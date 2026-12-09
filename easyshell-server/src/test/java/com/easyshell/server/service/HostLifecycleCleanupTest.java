package com.easyshell.server.service;

import com.easyshell.server.common.exception.ActiveTasksException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

class HostLifecycleCleanupTest {

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AgentRepository agents;
    private ClusterMembershipService memberships;
    private MetricSnapshotRepository metrics;
    private UserRepository users;
    private AuditLogService audit;
    private HostLifecycleService service;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        var transactions = new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(transactions);
        memberships = spy(new ClusterMembershipService(jdbc));
        jdbc.update("INSERT INTO agent(id,hostname,ip,status,runtime_json,runtime_updated_at) "
                + "VALUES ('a','fixture','192.0.2.9',0,'{\"agentVersion\":\"1\"}',"
                + "CURRENT_TIMESTAMP(6))");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES ('a',3,TRUE)");
        jdbc.update("INSERT INTO agent_bound_key VALUES ('a',3,'public')");
        jdbc.update("INSERT INTO agent_key_challenge(challenge_hash,agent_id,generation,expires_at) "
                + "VALUES (?,'a',3,CURRENT_TIMESTAMP(6))", "a".repeat(64));
        jdbc.update("INSERT INTO agent_enrollment_token(token_hash,agent_id,generation,initiated_by,expires_at) "
                + "VALUES (?,'a',3,7,CURRENT_TIMESTAMP(6))", "b".repeat(64));
        jdbc.update("INSERT INTO agent_config_override VALUES ('a','{}',7,CURRENT_TIMESTAMP(6))");
        jdbc.update("INSERT INTO agent_bootstrap_session(id,token_hash,agent_id,mode,operation,server_url,status,"
                + "initiated_by,expires_at,created_at) VALUES ('s1',?,'a','bound','INSTALL','https://server.example.test',"
                + "'COMPLETED',7,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))", "c".repeat(64));
        jdbc.update("INSERT INTO host_provision_owner VALUES(1,'fixture')");
        jdbc.update("INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status,bootstrap_session_id) "
                + "VALUES (9,'192.0.2.9',22,'root','password','INSTALLED_VERIFIED','s1')");
        jdbc.update("INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,arch,"
                + "host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,created_at,updated_at) "
                + "VALUES ('i1',9,'install',?,1,'a','amd64','key','bin','config','unit','path','[]','INSTALLED',"
                + "CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))", "d".repeat(64));

        agents = mock(AgentRepository.class);
        Agent agent = new Agent();
        agent.setId("a");
        agent.setHostname("demo");
        when(agents.findById("a")).thenReturn(Optional.of(agent));
        metrics = mock(MetricSnapshotRepository.class);
        users = mock(UserRepository.class);
        User user = new User();
        user.setUsername("operator");
        user.setStatus(1);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        audit = mock(AuditLogService.class);
        var identities = new HostIdentityService(jdbc, agents);
        service = new HostLifecycleService(agents, metrics, identities, users, audit, jdbc, memberships,
                new ClusterCustomFieldService(jdbc, new ObjectMapper()),
                new HostTagMemberships(jdbc, identities, mock(TagRepository.class)), transactions);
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
        jdbc.update("INSERT INTO job(id,agent_id,task_id,status) VALUES ('j1','a','task',1)");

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

    @Test void platformDeletionCannotOverrideEitherReservationEvenWithForce() {
        for (String reservation : List.of("active_attempt_id", "lifecycle_session_id")) {
            jdbc.update("UPDATE host_credential SET " + reservation + "='in-progress' WHERE id=9");
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> service.removeHost("a", 7L, "operator", true)))
                    .hasMessage(reservation.equals("active_attempt_id") ? "PROVISION_ALREADY_ACTIVE" : "LIFECYCLE_SESSION_ACTIVE");
            assertThat(count("agent_bootstrap_session")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT archived_at FROM host_credential WHERE id=9", Timestamp.class)).isNull();
            jdbc.update("UPDATE host_credential SET " + reservation + "=NULL WHERE id=9");
        }
        verify(agents, never()).deleteById("a");
    }

    @Test void platformDeletionAlsoFencesAQueuedInstallBeforeTheManagedLinkExists() {
        jdbc.update("DELETE FROM host_managed_install WHERE id='i1'");
        jdbc.update("INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,operation,status,owner_id,"
                + "summary,stage_log,created_at,updated_at,deadline_at,bootstrap_session_id) "
                + "VALUES ('queued',9,7,'operator','INSTALL','QUEUED','fixture','QUEUED','',CURRENT_TIMESTAMP(6),"
                + "CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),'s1')");
        jdbc.update("UPDATE host_credential SET bootstrap_session_id=NULL,active_attempt_id='queued' WHERE id=9");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> service.removeHost("a", 7L, "operator", true)))
                .hasMessage("PROVISION_ALREADY_ACTIVE");
        assertThat(count("agent_bootstrap_session")).isEqualTo(1);
        verify(agents, never()).deleteById("a");
    }

    @Test void deletionWaitsForTheCredentialWriterAndChecksTheCommittedReservation() throws Exception {
        var reservationWritten = new CountDownLatch(1);
        var permitCommit = new CountDownLatch(1);
        var deletionStarted = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var reservation = workers.submit(() -> tx.executeWithoutResult(status -> {
                jdbc.update("UPDATE host_credential SET lifecycle_session_id='uncommitted' WHERE id=9");
                reservationWritten.countDown();
                try {
                    if (!permitCommit.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test did not release reservation");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }));
            try {
                assertThat(reservationWritten.await(5, TimeUnit.SECONDS)).isTrue();
                var deletion = workers.submit(() -> {
                    deletionStarted.countDown();
                    tx.executeWithoutResult(status -> service.removeHost("a", 7L, "operator", true));
                });
                assertThat(deletionStarted.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> deletion.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
                permitCommit.countDown();
                reservation.get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> deletion.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(com.easyshell.server.common.exception.BusinessException.class)
                        .hasRootCauseMessage("LIFECYCLE_SESSION_ACTIVE");
            } finally {
                permitCommit.countDown();
            }
        } finally {
            workers.shutdownNow();
        }
        verify(agents, never()).deleteById("a");
    }

    @Test void finalizerChecksTheClaimAndGenerationAndUsesThePriorAuthorization() {
        Timestamp claim = createUninstallClaim();

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> service.finalizeManagedUninstall("uninstall", "a",
                Timestamp.from(claim.toInstant().minusSeconds(1))))).hasMessage("UNINSTALL_FINALIZATION_FENCED");
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='a'");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> service.finalizeManagedUninstall("uninstall", "a", claim)))
                .hasMessage("UNINSTALL_FINALIZATION_FENCED");
        assertThat(count("agent_bound_key")).isEqualTo(1);
        verify(agents, never()).deleteById("a");

        jdbc.update("UPDATE host_identity SET generation=3 WHERE agent_id='a'");
        tx.executeWithoutResult(status -> service.finalizeManagedUninstall("uninstall", "a", claim));
        assertThat(jdbc.queryForObject("SELECT finalize_state FROM host_provision_attempt WHERE id='uninstall'", String.class)).isEqualTo("DONE");
        verify(agents).deleteById("a");
        verify(users, never()).findById(22L);
        verify(audit).logSync(22L, "former-operator", "DELETE_HOST", "agent", "a", "Host record retired", null, "success");
    }

    @Test
    void optionalLifecycleTablesMayBeAbsentOnAnOlderDeployment() {
        jdbc.execute("DROP TABLE agent_config_override");
        jdbc.execute("DROP TABLE agent_bootstrap_session");

        tx.executeWithoutResult(status -> service.removeHost("a", 7L, "operator"));

        assertThat(count("agent_bound_key")).isZero();
        assertThat(count("host_credential")).isEqualTo(1);
    }

    @Test
    void newParentAfterDiscoveryRetriesAndRemovesItsFieldsAndPin() throws Exception {
        var claim = createUninstallClaim();
        prepareCluster(11);
        prepareCluster(29);
        prepareCluster(41);
        jdbc.update("INSERT INTO cluster_agent_field VALUES (41,'a',43,'\"legacy-value\"',CURRENT_TIMESTAMP(6))");
        tx.executeWithoutResult(status -> memberships.addAgents(11L, List.of("a")));
        var discovered = new CountDownLatch(1);
        var joined = new CountDownLatch(1);
        var reads = new AtomicInteger();
        doAnswer(call -> {
            Object parents = call.callRealMethod();
            if (reads.incrementAndGet() == 1) {
                discovered.countDown();
                await(joined);
            }
            return parents;
        }).when(memberships).currentParents("a");
        var workers = Executors.newSingleThreadExecutor();
        try {
            var retired = workers.submit(() -> service.finalizeManagedUninstall("uninstall", "a", claim));
            try {
                await(discovered);
                tx.executeWithoutResult(status -> {
                    memberships.addAgents(29L, List.of("a"));
                    jdbc.update("INSERT INTO cluster_rule_pin VALUES (29,'a',7,CURRENT_TIMESTAMP(6))");
                    jdbc.update("INSERT INTO cluster_custom_field (id,cluster_id,label,field_type,required,sort_order,created_at) "
                            + "VALUES (31,29,'tier','text',FALSE,0,CURRENT_TIMESTAMP(6))");
                    jdbc.update("INSERT INTO cluster_agent_field VALUES (29,'a',31,'\"core\"',CURRENT_TIMESTAMP(6))");
                });
            } finally {
                joined.countDown();
            }
            retired.get(5, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }

        assertThat(reads.get()).isEqualTo(4);
        assertThat(count("cluster_agent")).isZero();
        assertThat(count("cluster_agent_field")).isZero();
        assertThat(count("cluster_rule_pin")).isZero();
        assertThat(jdbc.queryForList("SELECT membership_revision FROM cluster ORDER BY id", Long.class))
                .containsExactly(3L, 3L, 1L);
        assertThat(jdbc.queryForObject("SELECT finalize_state FROM host_provision_attempt WHERE id='uninstall'", String.class))
                .isEqualTo("DONE");
        verify(agents).deleteById("a");
    }

    @Test
    void aGenerationChangeBetweenAttemptsFencesRetirement() throws Exception {
        prepareCluster(11);
        var discovered = new CountDownLatch(1);
        var joined = new CountDownLatch(1);
        var retryStarted = new CountDownLatch(1);
        var rotated = new CountDownLatch(1);
        var reads = new AtomicInteger();
        doAnswer(call -> {
            Object parents = call.callRealMethod();
            switch (reads.incrementAndGet()) {
                case 1 -> {
                    discovered.countDown();
                    await(joined);
                }
                case 3 -> {
                    retryStarted.countDown();
                    await(rotated);
                }
                default -> { }
            }
            return parents;
        }).when(memberships).currentParents("a");
        var workers = Executors.newSingleThreadExecutor();
        try {
            var retired = workers.submit(() -> service.removeHost("a", 7L, "operator"));
            try {
                await(discovered);
                tx.executeWithoutResult(status -> memberships.addAgents(11L, List.of("a")));
                joined.countDown();
                await(retryStarted);
                // This update can only proceed after the failed retirement's identity lock rolls back.
                jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='a'");
            } finally {
                joined.countDown();
                rotated.countDown();
            }
            assertThatThrownBy(() -> retired.get(5, TimeUnit.SECONDS))
                    .hasRootCauseMessage("Host identity changed during retirement");
        } finally {
            workers.shutdownNow();
        }

        assertThat(count("cluster_agent")).isOne();
        assertThat(jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='a' AND active=1", Long.class))
                .isEqualTo(4L);
        assertThat(count("agent_bound_key")).isOne();
        verify(agents, never()).deleteById("a");
    }

    @Test
    void finalizingAnAlreadyRetiredGenerationRemovesResidualMembership() {
        var claim = createUninstallClaim();
        prepareCluster(11);
        tx.executeWithoutResult(status -> memberships.addAgents(11L, List.of("a")));
        jdbc.update("UPDATE host_identity SET active=FALSE WHERE agent_id='a'");
        jdbc.update("DELETE FROM agent WHERE id='a'");
        when(agents.findById("a")).thenReturn(Optional.empty());

        service.finalizeManagedUninstall("uninstall", "a", claim);

        assertThat(count("cluster_agent")).isZero();
        assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=11", Long.class)).isEqualTo(3L);
        assertThat(jdbc.queryForObject("SELECT finalize_state FROM host_provision_attempt WHERE id='uninstall'", String.class))
                .isEqualTo("DONE");
        verify(agents, never()).deleteById("a");
    }

    @Test
    void relationReadFailureDoesNotRemoveTheHostOrRetryAsIfThereWereNoRelations() {
        var reads = new AtomicInteger();
        doAnswer(call -> {
            if (reads.incrementAndGet() == 2) {
                throw new org.springframework.dao.DataAccessResourceFailureException("relation query failed");
            }
            return call.callRealMethod();
        }).when(memberships).currentParents("a");
        assertThatThrownBy(() -> service.removeHost("a", 7L, "operator"))
                .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
        assertThat(reads.get()).isEqualTo(2);
        assertThat(count("agent_bound_key")).isOne();
        verify(agents, never()).deleteById("a");
    }

    private void prepareCluster(long id) {
        jdbc.update("INSERT INTO cluster (id,name,created_by,created_at) VALUES (?,?,7,CURRENT_TIMESTAMP(6))", id, "cluster-" + id);
    }

    private Timestamp createUninstallClaim() {
        var claim = Timestamp.from(Instant.now().truncatedTo(ChronoUnit.MICROS));
        jdbc.update("INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,operation,target_revision,"
                + "managed_install_id,status,owner_id,summary,stage_log,created_at,updated_at,deadline_at,finished_at,"
                + "finalize_state,finalize_started_at,reconnect_generation) VALUES ('uninstall',9,22,'former-operator',"
                + "'UNINSTALL',1,'i1','UNINSTALLED','fixture','UNINSTALLED','',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),"
                + "CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),'PROCESSING',?,3)", claim);
        jdbc.update("UPDATE host_managed_install SET lifecycle='UNINSTALLED_RESIDUALS' WHERE id='i1'");
        jdbc.update("UPDATE host_credential SET latest_attempt_id='uninstall',archived_at=CURRENT_TIMESTAMP(6) WHERE id=9");
        return claim;
    }

    private static void await(CountDownLatch barrier) {
        try {
            if (!barrier.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test barrier timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
