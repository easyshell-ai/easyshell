package com.easyshell.server.service;

import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.service.impl.TaskCounterService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** H2 establishes state transitions and commit boundaries, not MySQL lock semantics. */
public class JobSendLedgerTest {
    private JdbcTemplate jdbc;
    private JobSendLedger ledger;
    private TaskCounterService counters;
    private JobRepository jobs;
    private javax.sql.DataSource source;
    private AuditLogService audit;

    /** Shared proof matrix; caller must verify its isolated schema before invoking this. */
    public void proveSendLedgerOnGuardedDataSource(javax.sql.DataSource dataSource) {
        setupDataSource(dataSource);
        frozenGenerationAndResourceBoundRequirementArePersistentlyEnforced();
        lateResultReconcilesUnknownOnceAndRejectsWrongConnectionGenerationAndStatus();
        insert("guard", 3, false);
        startGuardClaim("guard");
        assertGuards("guard");
        insert("rollback", 3, false);
        assertRollback("rollback");
    }

    @BeforeEach void setup() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        setupDataSource(dataSource);
    }

    void setupDataSource(javax.sql.DataSource dataSource) {
        source = dataSource;
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE task (id VARCHAR(64) PRIMARY KEY,status INT)");
        jdbc.update("INSERT INTO task (id,status) VALUES ('t',1)");
        jdbc.execute("CREATE TABLE job (id VARCHAR(64) PRIMARY KEY, task_id VARCHAR(64), agent_id VARCHAR(64),status INT,started_at TIMESTAMP,finished_at TIMESTAMP,created_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE task_target_snapshot (task_id VARCHAR(64) PRIMARY KEY,target_count INT,completed TINYINT)");
        jdbc.execute("CREATE TABLE task_target_snapshot_item (task_id VARCHAR(64),agent_id VARCHAR(64),generation BIGINT,PRIMARY KEY(task_id,agent_id))");
        jdbc.update("INSERT INTO task_target_snapshot VALUES ('t',1,1)");
        jdbc.update("INSERT INTO task_target_snapshot_item VALUES ('t','host',3)");
        new ResourceDatabasePopulator(new FileSystemResource("src/main/resources/db/migration/V1_2_16__job_send_ledger.sql")).execute(dataSource);
        try (var connection=dataSource.getConnection()) {
            var context=mock(org.flywaydb.core.api.migration.Context.class);
            when(context.getConnection()).thenReturn(connection);
            new db.migration.V1_2_16_1__job_send_guards().migrate(context);
        } catch(Exception failure) { throw new IllegalStateException(failure); }
        jobs = mock(JobRepository.class);
        counters = mock(TaskCounterService.class);
        ledger = new JobSendLedger(jdbc, jobs, counters, new DataSourceTransactionManager(dataSource));
        audit = mock(AuditLogService.class);
        ledger.setAuditLogService(audit);
        insert("j", 3, false);
    }

    void insert(String id, long generation, boolean bound) {
        jdbc.update("INSERT INTO job (id,task_id,agent_id,status,created_at,target_generation,bound_required) VALUES (?,'t','host',0,?,?,?)",
                id, LocalDateTime.now(), generation, bound);
        Job job = new Job(); job.setId(id); job.setTaskId("t"); job.setAgentId("host"); job.setTargetGeneration(generation);
        when(jobs.findById(id)).thenReturn(Optional.of(job));
    }

    @Test void claimCommitsBeforeReturnAndCannotBeClaimedAgain() {
        assertThat(ledger.start("j", "host", 3, "c1", "LEGACY", false, 30)).isNotNull();
        assertThat(jdbc.queryForObject("SELECT state FROM job_send_attempt WHERE job_id='j'", String.class)).isEqualTo("SEND_STARTED");
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id='j'", Integer.class)).isEqualTo(1);
        assertThat(ledger.start("j", "host", 3, "c2", "LEGACY", false, 30)).isNull();
        ledger.unknown("j");
        assertThat(ledger.start("j", "host", 3, "c1", "LEGACY", false, 30)).isNull();
        verifyNoInteractions(counters);
    }

    @Test void frozenGenerationAndResourceBoundRequirementArePersistentlyEnforced() {
        assertThat(ledger.start("j", "host", 4, "c", "BOUND", false, 30)).isNull();
        insert("resource", 3, true);
        assertThat(ledger.start("resource", "host", 3, "c", "LEGACY", true, 30)).isNull();
        assertThat(ledger.start("resource", "host", 3, "c", "BOUND", false, 30)).isNull();
        assertThat(ledger.start("resource", "host", 3, "c", "BOUND", true, 30)).isNotNull();
    }

    @Test void closeOnlyMarksJobsSentOnExactConnection() {
        insert("other", 3, false);
        insert("pending", 3, false);
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        ledger.start("other", "host", 3, "c2", "LEGACY", false, 30);
        ledger.disconnected("host", "c1");
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id='j'", Integer.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id='other'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id='pending'", Integer.class)).isZero();
    }

    @Test void lateResultReconcilesUnknownOnceAndRejectsWrongConnectionGenerationAndStatus() {
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        ledger.unknown("j");
        var result = JobResultRequest.builder().jobId("j").status(2).output("done").build();
        assertThat(ledger.result(result, "host", 4, "c1")).isFalse();
        assertThat(ledger.result(result, "host", 3, "c2")).isFalse();
        assertThat(ledger.result(JobResultRequest.builder().jobId("j").status(1).build(), "host", 3, "c1")).isFalse();
        assertThat(ledger.result(result, "host", 3, "c1")).isTrue();
        assertThat(ledger.result(result, "host", 3, "c1")).isFalse();
        verify(counters, times(1)).resolveSentJob(any(), eq(2), isNull(), eq("done"));
        assertThat(jdbc.queryForObject("SELECT result_output FROM job_send_attempt WHERE job_id='j'", String.class)).isEqualTo("done");
    }

    @Test void resultAndCounterFailureRollBackTogether() {
        assertRollback("j");
    }

    @Test void resultIsFilteredBeforeBothLedgerAndCounterAndOversizeInputIsDiscarded() {
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        assertThat(ledger.result(JobResultRequest.builder().jobId("j").status(2).output("password=secret-value").build(),
                "host", 3, "c1")).isTrue();
        assertThat(jdbc.queryForObject("SELECT result_output FROM job_send_attempt WHERE job_id='j'", String.class))
                .isEqualTo("password=***");
        verify(counters).resolveSentJob(any(), eq(2), isNull(), eq("password=***"));
        assertThat(ledger.safeOutput("x".repeat(JobSendLedger.MAX_RESULT_LENGTH + 1)))
                .isEqualTo("[SYSTEM] Output exceeded limit");
    }

    @Test void httpResultUsesCredentialGenerationAndReconcilesOriginalUnknown() {
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        ledger.unknown("j");
        var identities = mock(HostIdentityService.class);
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 3, true));
        var jwt = mock(com.easyshell.server.security.JwtUtils.class);
        var validator = mock(com.easyshell.server.security.AgentCredentialGenerationValidator.class);
        var claims = mock(io.jsonwebtoken.Claims.class);
        when(jwt.parseToken("credential")).thenReturn(claims);
        when(claims.getSubject()).thenReturn("host");
        when(claims.getExpiration()).thenReturn(java.util.Date.from(java.time.Instant.now().plusSeconds(300)));
        when(claims.get("type")).thenReturn("agent");
        when(validator.permitsLegacyLocked("host")).thenReturn(true);
        ledger.setResultProtocol(new com.easyshell.server.ai.security.SensitiveDataFilter(),
                new AgentConnectionFence(identities, new DataSourceTransactionManager(source)), jwt, validator);
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer credential");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        var result = JobResultRequest.builder().jobId("j").status(2).output("token=private").build();
        try {
            var acceptedLogs = new java.util.ArrayList<String>();
            when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 4, true));
            assertThat(ledger.logHttp("j", "host", "password=private", acceptedLogs::add)).isFalse();
            assertThat(ledger.resultHttp(result, "host")).isFalse();
            when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 3, true));
            insert("unclaimed", 3, false);
            assertThat(ledger.logHttp("unclaimed", "host", "x", acceptedLogs::add)).isFalse();
            assertThat(ledger.logHttp("j", "host", "password=private", acceptedLogs::add)).isTrue();
            assertThat(acceptedLogs).containsExactly("password=***");
            insert("bound-log", 3, true);
            ledger.start("bound-log", "host", 3, "c1", "BOUND", true, 30);
            assertThat(ledger.logHttp("bound-log", "host", "x", acceptedLogs::add)).isFalse();
            when(claims.get("type")).thenReturn("bound-agent");
            when(validator.validate("credential")).thenReturn(java.util.Optional.of(
                    new com.easyshell.server.security.AgentCredentialGenerationValidator.Identity("host", 2)));
            assertThat(ledger.logHttp("bound-log", "host", "x", acceptedLogs::add)).isFalse();
            when(validator.validate("credential")).thenReturn(java.util.Optional.of(
                    new com.easyshell.server.security.AgentCredentialGenerationValidator.Identity("host", 3)));
            assertThat(ledger.logHttp("bound-log", "host", "token=private", acceptedLogs::add)).isTrue();
            when(claims.get("type")).thenReturn("agent");
            assertThat(ledger.resultHttp(result, "host")).isTrue();
            assertThat(ledger.logHttp("j", "host", "post-terminal", acceptedLogs::add)).isFalse();
            verify(counters).resolveSentJob(any(), eq(2), isNull(), eq("token=***"));
        } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
    }

    void assertRollback(String id) {
        ledger.start(id, "host", 3, "c1", "LEGACY", false, 30);
        when(counters.resolveSentJob(any(), anyInt(), any(), any())).thenThrow(new IllegalStateException("counter failure"));
        assertThatThrownBy(() -> ledger.result(JobResultRequest.builder().jobId(id).status(2).build(), "host", 3, "c1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT state FROM job_send_attempt WHERE job_id=?", String.class, id)).isEqualTo("SEND_STARTED");
    }

    @Test void resultProjectionReadsPersistedSendIdentityBeforeMockRepository() {
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        var result = JobResultRequest.builder().jobId("j").status(2).build();
        // JdbcTemplate is real, not SQL-string stubbed. A same-connection report still
        // cannot pass the new job projection if its authenticated agent differs.
        assertThat(ledger.result(result, "other-host", 3, "c1")).isFalse();
        verifyNoInteractions(jobs, counters, audit);
        assertThat(ledger.result(result, "host", 3, "c1")).isTrue();
        verify(jobs).findById("j");
        verifyNoInteractions(audit);
    }

    @Test void restartRecoveryNeverCreatesAResendClaim() {
        LocalDateTime old = LocalDateTime.now().minusMinutes(3);
        jdbc.update("INSERT INTO job_send_attempt (job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,state,started_at,lease_until) VALUES ('j','expired','t','host',3,'c1','LEGACY','SEND_STARTED',?,?)",
                old, old.plusSeconds(30));
        jdbc.update("UPDATE job SET status=1,started_at=? WHERE id='j'", old);
        assertThatThrownBy(() -> jdbc.update("UPDATE job_send_attempt SET lease_until=?", LocalDateTime.now().minusMinutes(1)))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        insert("gap", 3, false);
        jdbc.update("UPDATE job SET created_at=? WHERE id='gap'", LocalDateTime.now().minusMinutes(3));
        ledger.recoverUnresolved(); ledger.recoverUnresolved();
        assertThat(jdbc.queryForList("SELECT status FROM job", Integer.class)).containsOnly(6);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt", Integer.class)).isEqualTo(1);
        verifyNoInteractions(counters);
    }

    @Test void databaseGuardsRejectClaimTamperingDeletionEnumDowngradeAndReplay() {
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        assertGuards("j");
    }

    void assertGuards(String id) {
        assertThatThrownBy(() -> jdbc.update("INSERT INTO job_send_attempt (job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,state,started_at,lease_until) VALUES ('missing','forged','t','host',3,'c1','LEGACY','SEND_STARTED',?,?)",
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(1)))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        for(String assignment : java.util.List.of("generation=4", "connection_id='replacement'", "attempt_id='replacement'",
                "auth_kind='BOUND'", "auth_kind='legacy'", "state='unknown'", "job_id='replacement'", "task_id='replacement'")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE job_send_attempt SET " + assignment + " WHERE job_id=?", id))
                    .as(assignment).isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
        assertThatThrownBy(() -> jdbc.update("DELETE FROM job_send_attempt WHERE job_id=?", id)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE job SET target_generation=4 WHERE id=?", id)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE job SET status=0 WHERE id=?", id)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM job WHERE id=?", id)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE task_target_snapshot_item SET generation=4 WHERE task_id='t'"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE task_target_snapshot SET completed=0 WHERE task_id='t'"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM task_target_snapshot_item WHERE task_id='t'"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO task_target_snapshot_item VALUES ('t','extra',3)"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE job_send_attempt SET state='RESULT',result_status=1,finished_at=? WHERE job_id=?",
                LocalDateTime.now(), id)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        ledger.unknown(id);
        assertThatThrownBy(() -> jdbc.update("UPDATE job_send_attempt SET state='SEND_STARTED' WHERE job_id=?", id))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(ledger.result(JobResultRequest.builder().jobId(id).status(2).output("done").build(),"host",3,"c1")).isTrue();
        assertThatThrownBy(() -> jdbc.update("UPDATE job_send_attempt SET result_output='tampered' WHERE job_id=?", id))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE job_send_attempt SET state='UNKNOWN',finished_at=NULL,result_status=NULL,result_output=NULL WHERE job_id=?", id))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
    }

    void startGuardClaim(String id) { ledger.start(id, "host", 3, "c1", "LEGACY", false, 30); }
}
