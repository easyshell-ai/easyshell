package com.easyshell.server.service;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.service.impl.TaskCounterService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** H2 establishes state transitions and commit boundaries, not MySQL lock semantics. */
public class JobSendLedgerTest {
    private JdbcTemplate jdbc;
    private JobSendLedger ledger;
    private TaskCounterService counters;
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
        jdbc.execute("CREATE TABLE task (id VARCHAR(64) PRIMARY KEY,status INT,source VARCHAR(32),created_by BIGINT,provenance_json TEXT)");
        jdbc.update("INSERT INTO task (id,status) VALUES ('t',1)");
        jdbc.execute("CREATE TABLE job (id VARCHAR(64) PRIMARY KEY, task_id VARCHAR(64), agent_id VARCHAR(64),status INT,started_at TIMESTAMP,finished_at TIMESTAMP,created_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE task_target_snapshot (task_id VARCHAR(64) PRIMARY KEY,target_count INT,completed TINYINT)");
        jdbc.execute("CREATE TABLE task_target_snapshot_item (task_id VARCHAR(64),agent_id VARCHAR(64),generation BIGINT,PRIMARY KEY(task_id,agent_id))");
        jdbc.update("INSERT INTO task_target_snapshot VALUES ('t',1,1)");
        jdbc.update("INSERT INTO task_target_snapshot_item VALUES ('t','host',3)");
        new ResourceDatabasePopulator(new FileSystemResource("src/main/resources/db/migration/V1_2_16__job_send_ledger.sql")).execute(dataSource);
        new ResourceDatabasePopulator(new FileSystemResource("src/main/resources/db/migration/V1_2_52__job_result_payload.sql")).execute(dataSource);
        jdbc.execute("ALTER TABLE job_send_attempt ADD COLUMN result_coverage VARCHAR(16) NULL");
        try (var connection=dataSource.getConnection()) {
            var context=mock(org.flywaydb.core.api.migration.Context.class);
            when(context.getConnection()).thenReturn(connection);
            new db.migration.V1_2_16_1__job_send_guards().migrate(context);
        } catch(Exception failure) { throw new IllegalStateException(failure); }
        counters = mock(TaskCounterService.class);
        ledger = new JobSendLedger(jdbc, counters, new DataSourceTransactionManager(dataSource));
        audit = mock(AuditLogService.class);
        ledger.setAuditLogService(audit);
        insert("j", 3, false);
    }

    void insert(String id, long generation, boolean bound) {
        jdbc.update("INSERT INTO job (id,task_id,agent_id,status,created_at,target_generation,bound_required) VALUES (?,'t','host',0,?,?,?)",
                id, LocalDateTime.now(), generation, bound);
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

    @Test void incidentWithoutAQualificationServiceCannotClaimEvenAfterApproval() {
        var host = new ResourceScope("resource", ResourceType.HOST, "host", 3, 42L, null,
                List.of(new ResourceScope.HostTarget("host", 3)));
        var proof = new DispatchProvenance(3, DispatchProvenance.Mode.HOST_SELECTION, 42L,
                DispatchSource.chatSession("session", null), "session", null, null, null, null, 0, 0,
                null, List.of(host), new DispatchProvenance.Incident(2, 7, 5, "first"));
        jdbc.update("UPDATE task SET source='ai_auto',created_by=42,provenance_json=? WHERE id='t'",
                new DispatchProvenanceCodec().encode(proof));
        assertThat(ledger.start("j", "host", 3, "c1", "LEGACY", false, 30)).isNull();
        assertThat(ledger.hasAttempt("j")).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id='j'", Integer.class)).isZero();
    }

    @Test void monitorRevocationPreventsTheSendClaim() {
        var guard = mock(com.easyshell.server.monitor.service.MonitorDispatchGuard.class);
        when(guard.allowSend("t", "j", "host", 3, 30)).thenReturn(false);
        ledger.setMonitorDispatch(guard);

        assertThat(ledger.start("j", "host", 3, "c1", "LEGACY", false, 30)).isNull();
        assertThat(ledger.hasAttempt("j")).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id='j'", Integer.class)).isZero();
        verify(guard).allowSend("t", "j", "host", 3, 30);
    }

    @Test void scheduledJobWithoutWaveServiceFailsClosedAndCannotBecomeAbandonedWork() {
        jdbc.update("UPDATE task SET source='scheduled' WHERE id='t'");
        jdbc.update("UPDATE job SET created_at=? WHERE id='j'", LocalDateTime.now().minusMinutes(5));
        assertThat(ledger.start("j", "host", 3, "c1", "LEGACY", false, 30)).isNull();
        ledger.recoverUnresolved();
        assertThat(ledger.hasAttempt("j")).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id='j'", Integer.class)).isZero();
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
        verify(counters, times(1)).resolveSentJob(eq("j"), eq("t"), eq(2), isNull(), eq("done"), isNull());
        assertThat(jdbc.queryForObject("SELECT result_output FROM job_send_attempt WHERE job_id='j'", String.class)).isEqualTo("done");
        assertThat(coverage("j")).isEqualTo("MISSING");
    }

    private String coverage(String id) {
        return jdbc.queryForObject("SELECT result_coverage FROM job_send_attempt WHERE job_id=?", String.class, id);
    }

    @Test void onlyExplicitCompleteEvidenceWithRetainedOutputCanBeComplete() {
        record Example(String body, String reported, String stored) {}
        var examples = List.of(
                new Example("ordinary", "TRUNCATED", "TRUNCATED"),
                new Example("ordinary", "MISSING", "MISSING"),
                new Example("ordinary", "complete", "MISSING"),
                new Example("ordinary", "COMPLETE ", "MISSING"),
                new Example(null, "COMPLETE", "MISSING"),
                new Example(" \n", "COMPLETE", "MISSING"),
                new Example("{\"a\":1}{\"b\":2}", "COMPLETE", "MISSING"),
                new Example("password=secret", "COMPLETE", "COMPLETE"));
        int index = 0;
        for (var example : examples) {
            String id = "coverage-" + index++;
            insert(id, 3, false);
            ledger.start(id, "host", 3, "c1", "LEGACY", false, 30);
            var result = JobResultRequest.builder().jobId(id).status(2).exitCode(0)
                    .output(example.body()).outputCoverage(example.reported()).build();
            assertThat(ledger.result(result, "host", 3, "c1")).isTrue();
            result.setOutputCoverage("COMPLETE");
            result.setOutput("replacement");
            assertThat(ledger.result(result, "host", 3, "c1")).isFalse();
            assertThat(coverage(id)).isEqualTo(example.stored());
        }
    }

    @Test void clippingBeforeOrAfterFilteringOverridesAgentCoverage() {
        var filter = mock(com.easyshell.server.ai.security.SensitiveDataFilter.class);
        String oversized = "x".repeat(JobSendLedger.MAX_RESULT_LENGTH + 1);
        when(filter.evidence("short")).thenReturn(new com.easyshell.server.ai.security.SensitiveDataFilter.Evidence(oversized, true));
        ledger.setResultProtocol(filter, null, null, null);
        for (String id : List.of("raw", "expanded")) {
            insert(id, 3, false);
            ledger.start(id, "host", 3, "c1", "LEGACY", false, 30);
            var result = JobResultRequest.builder().jobId(id).status(2).exitCode(0).outputCoverage("COMPLETE")
                    .output(id.equals("raw") ? oversized : "short").build();
            assertThat(ledger.result(result, "host", 3, "c1")).isTrue();
            assertThat(coverage(id)).isEqualTo("TRUNCATED");
            verify(counters).resolveSentJob(id, "t", 2, 0, "[SYSTEM] Output exceeded limit", null);
        }
        verify(filter, never()).evidence(oversized);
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
        verify(counters).resolveSentJob(eq("j"), eq("t"), eq(2), isNull(), eq("password=***"), isNull());
        assertThat(ledger.safeOutput("x".repeat(JobSendLedger.MAX_RESULT_LENGTH + 1)))
                .isEqualTo("[SYSTEM] Output exceeded limit");
    }

    @Test void payloadIsStoredCanonicallyAndSanitizedOnFirstResult() {
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        String payload = "{\"schemaVersion\":1,\"resultCode\":0,\"result\":\"ISSUE_PRESENT\","
                + "\"summary\":\"password=hunter2\",\"evidence\":{\"token\":\"sk-abcdefghijklmnopqrstuvwxyz\","
                + "\"path\":\"/tmp/x\",\"nested\":{\"api_key\":\"AKIAABCDEFGHIJKLMNOP\"}}}";
        assertThat(ledger.result(JobResultRequest.builder().jobId("j").status(2).output("done")
                .resultPayload(payload).build(), "host", 3, "c1")).isTrue();
        String stored = jdbc.queryForObject("SELECT result_payload FROM job_send_attempt WHERE job_id='j'", String.class);
        assertThat(stored)
                .contains("\"schemaVersion\":1")
                .contains("\"resultCode\":0")
                .contains("\"result\":\"ISSUE_PRESENT\"")
                .contains("\"summary\":\"password=***\"")
                .contains("\"token\":\"***\"")
                .contains("\"api_key\":\"***\"")
                .contains("\"path\":\"/tmp/x\"")
                .doesNotContain("hunter2")
                .doesNotContain("sk-abcdefghijklmnopqrstuvwxyz")
                .doesNotContain("AKIAABCDEFGHIJKLMNOP");
        verify(counters).resolveSentJob(eq("j"), eq("t"), eq(2), isNull(), eq("done"), eq(stored));
        assertThat(ledger.start("j", "host", 3, "c1", "LEGACY", false, 30)).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt WHERE job_id='j'", Integer.class)).isEqualTo(1);
    }

    @Test void duplicateConflictingPayloadDoesNotOverwriteAuthoritativeValue() {
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        String first = validPayload(0, "ISSUE_PRESENT", "first");
        String second = validPayload(1, "ISSUE_NOT_FOUND", "second");
        assertThat(ledger.result(JobResultRequest.builder().jobId("j").status(2).output("done")
                .resultPayload(first).build(), "host", 3, "c1")).isTrue();
        String stored = jdbc.queryForObject("SELECT result_payload FROM job_send_attempt WHERE job_id='j'", String.class);
        assertThat(ledger.result(JobResultRequest.builder().jobId("j").status(2).output("done")
                .resultPayload(second).build(), "host", 3, "c1")).isFalse();
        assertThat(jdbc.queryForObject("SELECT result_payload FROM job_send_attempt WHERE job_id='j'", String.class))
                .isEqualTo(stored);
        verify(counters, times(1)).resolveSentJob(eq("j"), eq("t"), eq(2), isNull(), eq("done"), eq(stored));
    }

    @Test void unknownLateResultSavesPayloadExactlyOnce() {
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        ledger.unknown("j");
        String payload = validPayload(2, "INCONCLUSIVE", "late");
        assertThat(ledger.result(JobResultRequest.builder().jobId("j").status(4).exitCode(-1)
                .output("timed out").resultPayload(payload).build(), "host", 3, "c1")).isTrue();
        String stored = jdbc.queryForObject("SELECT result_payload FROM job_send_attempt WHERE job_id='j'", String.class);
        assertThat(stored).contains("\"resultCode\":2").contains("\"result\":\"INCONCLUSIVE\"");
        assertThat(ledger.result(JobResultRequest.builder().jobId("j").status(4).output("timed out")
                .resultPayload(validPayload(0, "ISSUE_PRESENT", "duplicate")).build(), "host", 3, "c1")).isFalse();
        assertThat(jdbc.queryForObject("SELECT result_payload FROM job_send_attempt WHERE job_id='j'", String.class))
                .isEqualTo(stored);
        verify(counters, times(1)).resolveSentJob(eq("j"), eq("t"), eq(4), eq(-1), eq("timed out"), eq(stored));
    }

    @Test void invalidPayloadIsStoredAsNullWithoutRejectingExecutionResult() {
        String[] invalid = {
                "{not json",
                validPayload(2, "ISSUE_PRESENT", "code/result conflict"),
                "{\"schemaVersion\":2,\"resultCode\":0,\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\",\"evidence\":{}}",
                "{\"schemaVersion\":1,\"resultCode\":0,\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\",\"evidence\":{},\"extra\":true}",
                "{\"schemaVersion\":1,\"resultCode\":0,\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\",\"evidence\":[]}",
                "{\"schemaVersion\":1,\"schemaVersion\":1,\"resultCode\":0,\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\",\"evidence\":{}}",
                validPayload(0, "ISSUE_PRESENT", "x".repeat(2001)),
                validPayload(0, "ISSUE_PRESENT", "x".repeat(70 * 1024))
        };
        for (int i = 0; i < invalid.length; i++) {
            String id = "invalid-" + i;
            insert(id, 3, false);
            ledger.start(id, "host", 3, "c1", "LEGACY", false, 30);
            assertThat(ledger.result(JobResultRequest.builder().jobId(id).status(2).output("done")
                    .resultPayload(invalid[i]).build(), "host", 3, "c1"))
                    .as("invalid payload %d must not reject the execution result", i).isTrue();
            assertThat(jdbc.queryForObject("SELECT result_payload FROM job_send_attempt WHERE job_id=?", String.class, id))
                    .as("invalid payload %d must be stored as NULL", i).isNull();
        }
        verify(counters, times(invalid.length)).resolveSentJob(startsWith("invalid-"), eq("t"), eq(2), isNull(), eq("done"), isNull());
    }

    private static String validPayload(int code, String result, String summary) {
        return "{\"schemaVersion\":1,\"resultCode\":" + code + ",\"result\":\"" + result
                + "\",\"summary\":\"" + summary + "\",\"evidence\":{}}";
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
        when(claims.get(com.easyshell.server.security.AgentCredentialGenerationValidator.GENERATION_CLAIM)).thenReturn(3L);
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
            // A credential authenticated before rotation cannot report for a new generation's claim.
            when(claims.get(com.easyshell.server.security.AgentCredentialGenerationValidator.GENERATION_CLAIM)).thenReturn(2L);
            assertThat(ledger.resultHttp(result, "host")).isFalse();
            assertThat(ledger.logHttp("j", "host", "old token", acceptedLogs::add)).isFalse();
            when(claims.get(com.easyshell.server.security.AgentCredentialGenerationValidator.GENERATION_CLAIM)).thenReturn(3L);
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
            verify(counters).resolveSentJob(eq("j"), eq("t"), eq(2), isNull(), eq("token=***"), isNull());
        } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
    }

    void assertRollback(String id) {
        ledger.start(id, "host", 3, "c1", "LEGACY", false, 30);
        when(counters.resolveSentJob(eq(id), eq("t"), anyInt(), any(), any(), any()))
                .thenThrow(new IllegalStateException("counter failure"));
        assertThatThrownBy(() -> ledger.result(JobResultRequest.builder().jobId(id).status(2).build(), "host", 3, "c1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT state FROM job_send_attempt WHERE job_id=?", String.class, id)).isEqualTo("SEND_STARTED");
    }

    @Test void resultUsesTheLockedJobIdentityAndParentTask() {
        ledger.start("j", "host", 3, "c1", "LEGACY", false, 30);
        var result = JobResultRequest.builder().jobId("j").status(2).build();
        // A same-connection report still cannot pass if its authenticated agent differs.
        assertThat(ledger.result(result, "other-host", 3, "c1")).isFalse();
        verifyNoInteractions(counters, audit);
        assertThat(ledger.result(result, "host", 3, "c1")).isTrue();
        verify(counters).resolveSentJob("j", "t", 2, null, null, null);
        verifyNoInteractions(audit);
    }

    @Test void liveDatabaseLeaseSurvivesRecoveryWhenTheApplicationClockIsHoursAhead() {
        var db = (DriverManagerDataSource) source;
        db.setUrl(db.getUrl() + ";INIT=SET TIME ZONE '-12:00'");
        assertThat(ledger.start("j", "host", 3, "c1", "LEGACY", false, 30)).isNotNull();
        ledger.recoverUnresolved();
        assertThat(jdbc.queryForObject("SELECT state FROM job_send_attempt WHERE job_id='j'", String.class))
                .isEqualTo("SEND_STARTED");
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id='j'", Integer.class)).isOne();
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
