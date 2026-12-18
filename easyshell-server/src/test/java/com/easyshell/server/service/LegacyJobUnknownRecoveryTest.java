package com.easyshell.server.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.impl.TaskCounterService;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Pre-V16 rows upgraded with real schema resources. No clean, repair or business database. */
public class LegacyJobUnknownRecoveryTest {
    private JdbcTemplate jdbc;
    private JobSendLedger ledger;
    private TaskCounterService counters;
    private AuditLogService audit;
    private DataSource source;

    private void fresh() {
        prepare(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", ""));
    }

    public void prepare(DataSource dataSource) {
        source = dataSource; jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql"),
                new ClassPathResource("historical/migration/V1_2_11__task_target_snapshot.sql")).execute(source);
        old("pending", 0, false); old("running", 1, true); old("no-start", 1, false);
        old("no-task", 1, false); jdbc.update("DELETE FROM task WHERE id='t-no-task'");
        old("old-unknown", 6, true); old("failed", 3, true);
        for (int n = 0; n < 15; n++) old("success-" + n, 2, true);
        var before = history();
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1_2_16__job_send_ledger.sql")).execute(source);
        try (var c = source.getConnection()) {
            var context = mock(org.flywaydb.core.api.migration.Context.class);
            when(context.getConnection()).thenReturn(c);
            new db.migration.V1_2_16_1__job_send_guards().migrate(context);
        } catch (Exception failure) { throw new IllegalStateException(failure); }
        assertThat(history()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM job WHERE target_generation IS NOT NULL", Integer.class)).isZero();
        assertThat(attempts()).isZero();
        counters = mock(TaskCounterService.class); audit = mock(AuditLogService.class);
        // Adapter writes the existing audit table within the ledger transaction. Production
        // injects the shared AuditLogService; no Spring context is needed for this migration proof.
        doAnswer(call -> {
            jdbc.update("INSERT INTO audit_log(action,resource_type,resource_id,detail,result,created_at) VALUES(?,?,?,?,?,?)",
                    call.getArgument(2), call.getArgument(3), call.getArgument(4), call.getArgument(5),
                    call.getArgument(7), LocalDateTime.now());
            return null;
        }).when(audit).logSync(any(), any(), anyString(), anyString(), anyString(), anyString(), any(), anyString());
        ledger = new JobSendLedger(jdbc, counters, new DataSourceTransactionManager(source));
        ledger.setAuditLogService(audit);
    }

    private void old(String id, int status, boolean started) {
        jdbc.update("INSERT INTO task(id,name,status,total_count,success_count,failed_count,timeout_seconds) VALUES(?,?,?,1,?,?,1)",
                "t-" + id, id, status == 2 ? 2 : status == 3 ? 4 : status == 6 ? 7 : 1,
                status == 2 ? 1 : 0, status == 3 ? 1 : 0);
        jdbc.update("INSERT INTO job(id,task_id,agent_id,status,output,exit_code,created_at,started_at,finished_at) VALUES(?,?,'host',?,?,17,?,?,?)",
                id, "t-" + id, status, "historical-password=KEEP-" + id,
                LocalDateTime.of(2020, 1, 1, 0, 0), started ? LocalDateTime.of(2020, 1, 1, 0, 1) : null,
                status == 2 || status == 3 ? LocalDateTime.of(2020, 1, 1, 0, 2) : null);
    }
    private List<Map<String,Object>> history() {
        return jdbc.queryForList("SELECT id,task_id,agent_id,output,exit_code,created_at,started_at,finished_at FROM job ORDER BY id");
    }
    private List<Map<String,Object>> counts() {
        return jdbc.queryForList("SELECT id,total_count,success_count,failed_count,finished_at FROM task ORDER BY id");
    }
    private List<Map<String,Object>> recoveryStatuses() {
        return jdbc.queryForList("""
                SELECT j.id, j.status AS job_status, t.status AS task_status
                FROM job j LEFT JOIN task t ON t.id=j.task_id ORDER BY j.id
                """);
    }
    private int attempts() { return jdbc.queryForObject("SELECT count(*) FROM job_send_attempt", Integer.class); }
    private int status(String id) { return jdbc.queryForObject("SELECT status FROM job WHERE id=?", Integer.class, id); }

    @Test void realMigrationPreservesHistoryCountsAndFifteenSuccessfulJobs() { fresh(); proveRecovery(); }
    public void proveRecovery() {
        var original = history(); var originalCounts = counts();
        ledger.recoverUnresolved();
        for (String id : List.of("pending", "running", "no-start", "no-task", "old-unknown")) assertThat(status(id)).isEqualTo(6);
        for (String id : List.of("pending", "running", "no-start", "old-unknown")) {
            assertThat(jdbc.queryForObject("SELECT status FROM task WHERE id=?", Integer.class, "t-" + id)).isEqualTo(7);
        }
        for (int n = 0; n < 15; n++) assertThat(status("success-" + n)).isEqualTo(2);
        assertThat(status("failed")).isEqualTo(3);
        var recovered = recoveryStatuses();
        ledger.recoverUnresolved(); ledger.disconnected("host", "new-connection");
        for (String id : List.of("pending", "running", "old-unknown", "success-0", "failed")) ledger.unknown(id);
        assertThat(recoveryStatuses()).isEqualTo(recovered);
        assertThat(history()).isEqualTo(original); assertThat(counts()).isEqualTo(originalCounts);
        assertThat(attempts()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM job WHERE target_generation IS NOT NULL", Integer.class)).isZero();
        verifyNoInteractions(counters, audit);
    }

    @Test void actualDisconnectAlsoQuarantinesHistoricalInFlightRows() {
        fresh(); var original = history(); var originalCounts = counts();
        ledger.disconnected("other-host", "connection"); assertThat(status("running")).isEqualTo(1);
        ledger.disconnected("host", "connection");
        for (String id : List.of("pending", "running", "no-start")) assertThat(status(id)).isEqualTo(6);
        assertThat(status("success-0")).isEqualTo(2);
        assertThat(history()).isEqualTo(original); assertThat(counts()).isEqualTo(originalCounts);
        assertThat(attempts()).isZero(); verifyNoInteractions(counters);
    }

    @Test void currentAuthenticatedLateReportsAreMetadataOnlyAndNeverAuthoritative() {
        fresh();
        var identities = mock(HostIdentityService.class);
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 99, true));
        var jwt = mock(JwtUtils.class); var credentials = mock(AgentCredentialGenerationValidator.class); var claims = mock(Claims.class);
        when(jwt.parseToken("current-credential")).thenReturn(claims);
        when(claims.getSubject()).thenReturn("host");
        when(claims.getExpiration()).thenReturn(Date.from(Instant.now().plusSeconds(300)));
        when(claims.get("type")).thenReturn(JwtUtils.TOKEN_TYPE_AGENT);
        when(claims.get(AgentCredentialGenerationValidator.GENERATION_CLAIM)).thenReturn(99L);
        when(credentials.permitsLegacyLocked("host")).thenReturn(true);
        var sharedFilter = spy(new SensitiveDataFilter());
        ledger.setResultProtocol(sharedFilter,
                new AgentConnectionFence(identities, new DataSourceTransactionManager(source)), jwt, credentials);
        var report = JobResultRequest.builder().jobId("running").status(2).exitCode(0)
                .output("password=PRIVATE-OUTPUT-SENTINEL").build();
        var original = history(); var originalCounts = counts();
        try {
            RequestContextHolder.resetRequestAttributes();
            assertThat(ledger.resultHttp(report, "host")).isFalse(); verifyNoInteractions(audit);
            var request = new MockHttpServletRequest(); request.addHeader("Authorization", "Bearer current-credential");
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            report.setJobId("missing"); assertThat(ledger.resultHttp(report, "host")).isFalse();
            jdbc.update("UPDATE job SET agent_id='other-host' WHERE id='running'");
            report.setJobId("running"); assertThat(ledger.resultHttp(report, "host")).isFalse();
            jdbc.update("UPDATE job SET agent_id='host' WHERE id='running'"); verifyNoInteractions(audit);
            assertThat(ledger.resultHttp(report, "host")).isFalse();
            report.setStatus(3); assertThat(ledger.resultHttp(report, "host")).isFalse();
            assertThat(status("running")).isEqualTo(6);
            assertThat(history()).isEqualTo(original); assertThat(counts()).isEqualTo(originalCounts);
            assertThat(attempts()).isZero(); verifyNoInteractions(counters);
            var metadata = jdbc.queryForList("SELECT action,resource_id,detail,result FROM audit_log");
            assertThat(metadata).hasSize(2);
            assertThat(metadata.toString()).contains("JOB_RESULT_UNVERIFIED", "MISSING_SEND_IDENTITY", "authoritative=false",
                    "reportingGeneration=99", "reportedStatus=2", "reportedStatus=3", "unverified")
                    .doesNotContain("PRIVATE-OUTPUT-SENTINEL", "password=", "historical-password");
            verify(sharedFilter, times(2)).filter(startsWith("reason=MISSING_SEND_IDENTITY, authoritative=false, reportingAgent=host"));
            // Infrastructure failures reach the HTTP caller instead of acknowledging unsaved evidence.
            doThrow(new IllegalStateException("synthetic audit failure")).when(audit)
                    .logSync(any(), any(), anyString(), anyString(), anyString(), anyString(), any(), anyString());
            report.setJobId("no-start");
            assertThatThrownBy(() -> ledger.resultHttp(report, "host")).isInstanceOf(IllegalStateException.class);
            assertThat(status("no-start")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT status FROM task WHERE id='t-no-start'", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log", Integer.class)).isEqualTo(2);
            assertThat(history()).isEqualTo(original); assertThat(counts()).isEqualTo(originalCounts);
            assertThat(attempts()).isZero(); verifyNoInteractions(counters);
        } finally { RequestContextHolder.resetRequestAttributes(); }
    }

    @Test void entireMetadataUsesSharedMaskerIncludingReportingAgent() {
        fresh();
        jdbc.update("UPDATE job SET agent_id='password=AGENT-SECRET' WHERE id='running'");
        var filter = new SensitiveDataFilter();
        ledger.setResultProtocol(filter, null, null, null);
        // result() is the existing internal WS trusted-connection entry, not a public
        // authentication bypass. Only resultHttp() accepts HTTP credential evidence.
        assertThat(ledger.result(JobResultRequest.builder().jobId("running").status(2)
                .output("OUTPUT-MUST-NOT-BE-SAVED").build(), "password=AGENT-SECRET", 99, "connection")).isFalse();
        String detail = jdbc.queryForObject("SELECT detail FROM audit_log", String.class);
        assertThat(detail).contains("authoritative=false", "reportedStatus=2")
                .doesNotContain("AGENT-SECRET", "OUTPUT-MUST-NOT-BE-SAVED");
        assertThat(status("running")).isEqualTo(6); assertThat(attempts()).isZero();
        verifyNoInteractions(counters);
    }

    @Test void auditFailureRollsBackQuarantineAndNeverWritesResult() {
        fresh();
        doThrow(new IllegalStateException("synthetic audit failure")).when(audit)
                .logSync(any(), any(), anyString(), anyString(), anyString(), anyString(), any(), anyString());
        assertThatThrownBy(() -> ledger.result(JobResultRequest.builder().jobId("running").status(2).output("secret").build(),
                "host", 99, "current-connection")).isInstanceOf(IllegalStateException.class);
        assertThat(status("running")).isEqualTo(1); assertThat(attempts()).isZero(); verifyNoInteractions(counters);
    }

    private void newPending(String id) {
        jdbc.update("INSERT INTO task(id,name,status,total_count,success_count,failed_count,timeout_seconds) VALUES(?,?,1,1,0,0,3600)", "t-"+id, id);
        jdbc.update("INSERT INTO task_target_snapshot VALUES(?,1,0)", "t-"+id);
        jdbc.update("INSERT INTO task_target_snapshot_item VALUES(?,'host',99)", "t-"+id);
        jdbc.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id=?", "t-"+id);
        jdbc.update("INSERT INTO job(id,task_id,agent_id,status,target_generation,bound_required,created_at) VALUES(?,?,'host',0,99,FALSE,?)",
                id, "t-"+id, LocalDateTime.now());
    }

    @Test void freshNewPendingIsPreservedButOrphanRunningIsUnknown() {
        fresh(); newPending("fresh"); newPending("orphan"); jdbc.update("UPDATE job SET status=1 WHERE id='orphan'");
        ledger.recoverUnresolved();
        assertThat(status("fresh")).isZero(); assertThat(status("orphan")).isEqualTo(6);
        assertThat(attempts()).isZero(); verifyNoInteractions(counters);
    }

    @Test void recoveryRechecksAtomicClaimAndDoesNotOverwriteTerminalEvidence() throws Exception { fresh(); proveClaimRace(); }
    public void proveClaimRace() throws Exception {
        newPending("claim-race");
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1); var executor = Executors.newFixedThreadPool(2);
        try {
            var send = executor.submit(() -> new TransactionTemplate(new DataSourceTransactionManager(source)).execute(tx -> {
                jdbc.queryForList("SELECT id FROM job WHERE id='claim-race' FOR UPDATE");
                jdbc.update("INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,state,started_at,lease_until)"
                                + " VALUES('claim-race','attempt','t-claim-race','host',99,'connection','LEGACY','SEND_STARTED',?,?)",
                        LocalDateTime.now(), LocalDateTime.now().plusHours(1));
                jdbc.update("UPDATE job SET status=1 WHERE id='claim-race'"); locked.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                return true;
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            ledger.recoverUnresolved();
            // Explicit stale-hint recheck while the claim is uncommitted. It must wait for
            // the job lock, then see BOTH running and its attempt after the claim commits.
            var recheck = JobSendLedger.class.getDeclaredMethod("recoverIfUnresolved", String.class, LocalDateTime.class);
            recheck.setAccessible(true);
            var checking = new CountDownLatch(1);
            var recovery = executor.submit(() -> {
                checking.countDown(); recheck.invoke(ledger, "claim-race", LocalDateTime.now()); return true;
            });
            assertThat(checking.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> recovery.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown(); assertThat(send.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(recovery.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(status("claim-race")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT state FROM job_send_attempt WHERE job_id='claim-race'", String.class)).isEqualTo("SEND_STARTED");
            jdbc.update("UPDATE job_send_attempt SET state='RESULT',result_status=2,finished_at=? WHERE job_id='claim-race'", LocalDateTime.now());
            jdbc.update("UPDATE job SET status=2 WHERE id='claim-race'");
            recheck.invoke(ledger, "claim-race", LocalDateTime.now().plusDays(1)); ledger.unknown("claim-race");
            assertThat(status("claim-race")).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT state FROM job_send_attempt WHERE job_id='claim-race'", String.class)).isEqualTo("RESULT");
            verifyNoInteractions(counters);
        } finally { release.countDown(); executor.shutdownNow(); }
    }
}
