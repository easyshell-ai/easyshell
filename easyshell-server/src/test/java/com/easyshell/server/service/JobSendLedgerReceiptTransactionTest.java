package com.easyshell.server.service;

import com.easyshell.server.monitor.service.MonitorDispatchGuard;
import com.easyshell.server.monitor.service.MonitorProbeEvidenceVerifier;
import com.easyshell.server.monitor.service.MonitorShellReconciler;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.impl.TaskCounterService;
import com.easyshell.server.support.TemplateH2Database;
import com.zaxxer.hikari.HikariDataSource;
import io.jsonwebtoken.Claims;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.sql.Connection;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** One physical connection for the identity lock, JDBC ledger and JPA counters. */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.flyway.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.connection-timeout=500",
        "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({HostIdentityService.class, TaskCounterService.class, TaskTargetSnapshotRepository.class,
        JobSendLedgerReceiptTransactionTest.TransactionConfig.class})
class JobSendLedgerReceiptTransactionTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired HikariDataSource pool;
    @Autowired CommitFailureManager transactions;
    @Autowired HostIdentityService identities;
    @Autowired TaskTargetSnapshotRepository snapshots;
    @Autowired JobRepository jobs;
    @Autowired TaskCounterService counters;

    private AgentConnectionFence fence;
    private JobSendLedger ledger;
    private TaskDispatchQueue dispatchQueue;
    private MonitorShellReconciler shell;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl();
        registry.add("spring.datasource.url", () -> url);
    }

    @BeforeEach
    void setupReceiptProtocol() {
        assertThat(pool.getMaximumPoolSize()).isEqualTo(1);
        fence = new AgentConnectionFence(identities, transactions);
        ledger = new JobSendLedger(jdbc, counters, transactions);
        dispatchQueue = mock(TaskDispatchQueue.class);
        ledger.setDispatchQueue(dispatchQueue);
        shell = mock(MonitorShellReconciler.class);
        ledger.setShellReconciler(shell);

        var jwt = mock(JwtUtils.class);
        var claims = mock(Claims.class);
        var credentials = new AgentCredentialGenerationValidator(jwt, jdbc);
        when(jwt.parseToken("credential")).thenReturn(claims);
        when(claims.getSubject()).thenReturn("host");
        when(claims.getExpiration()).thenReturn(Date.from(Instant.now().plusSeconds(60)));
        when(claims.get("type")).thenReturn(JwtUtils.TOKEN_TYPE_AGENT);
        when(claims.get(AgentCredentialGenerationValidator.GENERATION_CLAIM)).thenReturn(3L);
        ledger.setResultProtocol(new SensitiveDataFilter(), fence, jwt, credentials);

        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer credential");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void clearCredential() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void missingMonitorBindingIsNotAnOrdinarySendAndExpiryClaimsOnlyAnUnsentJob() {
        String id = "expired-monitor";
        prepare(id);
        jdbc.update("UPDATE task SET source=? WHERE id=?", MonitorDispatchGuard.SOURCE, id);
        assertThat(ledger.start(id, "host", 3, "original", "LEGACY", false, 30)).isNull();
        ledger.setMonitorDispatch(new MonitorDispatchGuard(jdbc, mock(MonitorProbeEvidenceVerifier.class)));
        assertThat(ledger.start(id, "host", 3, "original", "LEGACY", false, 30)).isNull();
        jdbc.update("""
                INSERT INTO monitor_probe_dispatch(task_id,evidence_ref,run_id,job_id,agent_id,generation,send_deadline)
                VALUES(?,'monitor',99,?,'host',3,TIMESTAMPADD(SECOND,30,CURRENT_TIMESTAMP(6)))
                """, id, id);
        assertThat(ledger.expireUnsentMonitor(id, 99)).isFalse();
        jdbc.update("UPDATE monitor_probe_dispatch SET send_deadline=CURRENT_TIMESTAMP(6) WHERE job_id=?", id);
        assertThat(ledger.expireUnsentMonitor(id, 100)).isFalse();
        assertThat(ledger.expireUnsentMonitor(id, 99)).isTrue();
        assertThat(ledger.expireUnsentMonitor(id, 99)).isFalse();
        assertThat(ledger.hasAttempt(id)).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id=?", Integer.class, id)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT failed_count FROM task WHERE id=?", Integer.class, id)).isOne();
    }

    @Test
    void httpLogAndLateResultReuseTheOnlyConnectionAndNotifyAfterRelease() {
        String id = "http";
        claim(id);
        ledger.unknown(id);
        expectCommittedReceipt(id);

        assertThat(ledger.logHttp(id, "host", "password=secret", line -> {
            assertThat(line).isEqualTo("password=***");
            assertThat(jdbc.execute((ConnectionCallback<Integer>) Connection::getTransactionIsolation))
                    .isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
            assertThat(jobs.appendOutputAtomically(id, line, "\n", 262144)).isEqualTo(1);
        })).isTrue();
        assertThat(jobOutput(id)).isEqualTo("password=***");
        verifyNoInteractions(dispatchQueue);

        assertThat(ledger.resultHttp(result(id), "host")).isTrue();
        assertThat(ledger.resultHttp(result(id), "host")).isFalse();
        assertCommittedReceipt(id);
    }

    @Test
    void websocketReceiptJoinsTheFenceAndStillRequiresTheExactConnection() {
        String id = "ws";
        claim(id);
        expectCommittedReceipt(id);

        fence.withReceiptIdentity("host", identity -> {
            assertThat(ledger.owns(id, "host", identity.generation(), "replacement")).isFalse();
            assertThat(ledger.owns(id, "host", identity.generation(), "original")).isTrue();
            assertThat(ledger.result(result(id), "host", identity.generation(), "replacement")).isFalse();
            assertThat(ledger.result(result(id), "host", identity.generation(), "original")).isTrue();
            verifyNoInteractions(dispatchQueue, shell);
            return null;
        });
        assertCommittedReceipt(id);
    }

    @Test
    void receiptCommitFailureRollsBackLedgerJobAndCountersWithoutNotifyingDispatch() {
        String id = "commit-failure";
        claim(id);
        transactions.failNextCommit = true;

        assertThatThrownBy(() -> ledger.resultHttp(result(id), "host"))
                .isInstanceOf(TransactionSystemException.class)
                .hasMessage("injected receipt commit failure");
        assertThat(attemptState(id)).isEqualTo("SEND_STARTED");
        assertThat(attemptCoverage(id)).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id = ?", Integer.class, id)).isEqualTo(1);
        assertThat(successCount(id)).isZero();
        verifyNoInteractions(dispatchQueue, shell);
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();

        expectCommittedReceipt(id);
        assertThat(ledger.resultHttp(result(id), "host")).isTrue();
        assertCommittedReceipt(id);
    }

    @Test
    void postCommitFailureStillNotifiesDispatchAfterTheConnectionIsReturned() {
        String id = "post-commit";
        claim(id);
        expectCommittedReceipt(id);
        var failure = new IllegalStateException("unrelated post-commit failure");

        assertThatThrownBy(() -> fence.withReceiptIdentity("host", identity -> {
            assertThat(ledger.result(result(id), "host", identity.generation(), "original")).isTrue();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    throw failure;
                }
            });
            return null;
        })).isSameAs(failure);
        assertCommittedReceipt(id);
    }

    private void claim(String id) {
        prepare(id);
        // Prepare the claim separately: the one-connection pool is a receipt test.
        assertThat(ledger.start(id, "host", 3, "original", "LEGACY", false, 30)).isNotNull();
    }

    private void prepare(String id) {
        jdbc.update("INSERT INTO host_identity (agent_id,generation,active) VALUES ('host',3,TRUE) "
                + "ON DUPLICATE KEY UPDATE agent_id = agent_id");
        jdbc.update("INSERT INTO task (id,name,status,total_count,success_count,failed_count,timeout_seconds) "
                + "VALUES (?,?,1,1,0,0,30)", id, id);
        fence.withIdentity("host", identity -> {
            snapshots.create(new TaskTargetSnapshot(id, List.of(new TaskTargetSnapshot.Target("host", identity.generation()))));
            jdbc.update("INSERT INTO job (id,task_id,agent_id,status,target_generation) VALUES (?,?,'host',0,?)",
                    id, id, identity.generation());
            return null;
        });
    }

    private void expectCommittedReceipt(String id) {
        doAnswer(call -> {
            assertThat(fence.heldByCurrentThread()).isFalse();
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(attemptState(id)).isEqualTo("RESULT");
            assertThat(attemptCoverage(id)).isEqualTo("COMPLETE");
            assertThat(successCount(id)).isEqualTo(1);
            return null;
        }).when(dispatchQueue).receiptCommitted(id);
    }

    private void assertCommittedReceipt(String id) {
        assertThat(jdbc.queryForObject("SELECT status FROM task WHERE id = ?", Integer.class, id)).isEqualTo(2);
        assertThat(jobOutput(id)).isEqualTo("token=***");
        verify(dispatchQueue).receiptCommitted(id);
        verify(shell).receiptCommitted(id);
        verifyNoMoreInteractions(dispatchQueue);
    }

    private String attemptState(String id) {
        return jdbc.queryForObject("SELECT state FROM job_send_attempt WHERE job_id = ?", String.class, id);
    }

    private String attemptCoverage(String id) {
        return jdbc.queryForObject("SELECT result_coverage FROM job_send_attempt WHERE job_id = ?", String.class, id);
    }

    private int successCount(String id) {
        return jdbc.queryForObject("SELECT success_count FROM task WHERE id = ?", Integer.class, id);
    }

    private String jobOutput(String id) {
        return jdbc.queryForObject("SELECT output FROM job WHERE id = ?", String.class, id);
    }

    private static JobResultRequest result(String id) {
        return JobResultRequest.builder().jobId(id).status(2).exitCode(0).output("token=secret")
                .outputCoverage("COMPLETE").build();
    }

    @TestConfiguration
    static class TransactionConfig {
        @Bean
        CommitFailureManager transactionManager(EntityManagerFactory factory) {
            return new CommitFailureManager(factory);
        }
    }

    static class CommitFailureManager extends JpaTransactionManager {
        private boolean failNextCommit;

        CommitFailureManager(EntityManagerFactory factory) {
            super(factory);
            setRollbackOnCommitFailure(true);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            if (failNextCommit) {
                failNextCommit = false;
                throw new TransactionSystemException("injected receipt commit failure");
            }
            super.doCommit(status);
        }
    }
}
