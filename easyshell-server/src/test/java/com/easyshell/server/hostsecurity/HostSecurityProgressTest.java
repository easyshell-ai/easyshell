package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.service.HostSecurityProgress;
import com.easyshell.server.hostsecurity.service.HostSecurityProgress.Step;
import com.easyshell.server.hostsecurity.service.HostSecurityProgress.View;
import com.easyshell.server.hostsecurity.service.HostSecurityProgress.Waiting;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

class HostSecurityProgressTest {
    private static final LocalDateTime AT = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123456000);
    private static final String SESSION = "Session_A%";
    private static final SensitiveDataFilter FILTER = new SensitiveDataFilter();
    private final CountingJdbc db = new CountingJdbc();

    @Test
    void latestObservationWinsByReceiptThenIdAndRequiresTheRecordedSession() {
        var first = scan(1);
        var second = scan(2);
        task("task-1", "fallback", 1, 7, 0);
        bind(1, "task-1", SESSION, 7, false, true);
        observe(1, SESSION, null, "earlier", AT);
        observe(1, SESSION, "task-1", "  latest\n token=private-value  ", AT);
        observe(1, SESSION, null, "out of order", AT.minusSeconds(1));
        observe(2, SESSION, null, "x".repeat(198) + "\uD83D\uDD12end", AT);

        var views = HostSecurityProgress.read(List.of(first, second), db, FILTER);
        assertThat(views.get(1L)).isEqualTo(new View(new Step("TASK_EVIDENCE", "latest token=***", null), null, 1));
        assertThat(views.get(2L).latestStep()).isEqualTo(new Step("AI_RECORD", "x".repeat(198) + "…", null));

        observe(1, "session_A%", null, "wrong case", AT.plusSeconds(1));
        observe(2, null, null, "unattributed", AT.plusSeconds(1));
        views = HostSecurityProgress.read(List.of(first, second), db, FILTER);
        assertThat(views.get(1L).latestStep()).isEqualTo(new Step("HOST_TASK", "fallback", 1));
        assertThat(views.get(2L).latestStep()).isNull();
    }

    @Test
    void fallbackAndCountsRequireExactSuccessfulEvidenceButSurviveRunReplacement() {
        var scan = scan(1);
        scan(2);
        task("queued", "queued", 0, 7, 1);
        task("running", "running", 1, 7, 2);
        task("finished", "finished\npassword=fake", 2, 7, 3);
        for (String id : List.of("queued", "running", "finished")) bind(1, id, SESSION, 7, false, true);

        for (String id : List.of("unbound", "foreign-scan", "foreign-actor", "alias", "unfinished", "Case", "foreign-owner")) {
            task(id, "unrelated", 1, "foreign-owner".equals(id) ? 8 : 7, 9);
        }
        bind(2, "foreign-scan", SESSION, 7, false, true);
        bind(1, "foreign-actor", SESSION, 8, false, true);
        bind(1, "alias", "session_A%", 7, false, true);
        bind(1, "unfinished", SESSION, 7, false, false);
        bind(1, "case", SESSION, 7, false, true);
        bind(1, "foreign-owner", SESSION, 7, false, true);

        assertThat(read(scan)).isEqualTo(new View(new Step("HOST_TASK", "finished password=***", 2), null, 2));
        scan.setAiSessionId("session_A%");
        assertThat(read(scan)).isEqualTo(new View(null, null, 0));
    }

    @Test
    void confirmationMustBeApprovedConsumedAndOwnedAndCountsOnlyTheDispatchedTaskOnce() {
        var scan = scan(1);
        task("pending", "placeholder", 0, 7, 9);
        task("actual", "approved", 1, 7, 1);
        confirm("pending", "actual", 7, "approved", false);
        task("foreign", "foreign", 1, 7, 8);
        confirm("pending-foreign", "foreign", 8, "approved", true);
        task("rejected", "rejected", 1, 7, 7);
        confirm("pending-rejected", "rejected", 7, "rejected", true);
        assertThat(read(scan)).isEqualTo(new View(null, null, 0));

        db.update("UPDATE dispatch_confirmation SET consumed_at=? WHERE pending_task_id='pending'", AT);
        var expected = new View(new Step("HOST_TASK", "approved", 1), null, 1);
        assertThat(read(scan)).isEqualTo(expected);
        bind(1, "actual", SESSION, 7, false, true);
        assertThat(read(scan)).isEqualTo(expected);
    }

    @Test
    void waitsFollowOnlyTheLatestExactSuspendedRunAndEncodeTheStorageOffset() {
        var scan = scan(1);
        continuation(1, SESSION, 7, "run-1", "QUESTION", "WAITING");
        continuation(2, SESSION, 8, "run-1", "PLAN_CONFIRMATION", "WAITING");
        continuation(3, SESSION, 7, "Run-1", "RISK_CONFIRMATION", "WAITING");
        continuation(4, "session_A%", 7, "run-1", "REPEATED_CALL", "WAITING");
        continuation(5, SESSION, 7, "later-turn", "QUESTION", "WAITING");
        String expiry = AT.plusHours(1).toInstant(StorageTime.OFFSET).toString();
        assertThat(read(scan).waiting()).isEqualTo(new Waiting("QUESTION", expiry));
        int id = 6;
        for (String kind : List.of("PLAN_CONFIRMATION", "RISK_CONFIRMATION", "REPEATED_CALL")) {
            continuation(id++, SESSION, 7, "run-1", kind, "WAITING");
            assertThat(read(scan).waiting()).isEqualTo(new Waiting(kind, expiry));
        }
        continuation(id, SESSION, 7, "run-1", "QUESTION", "RESUMED");
        assertThat(read(scan).waiting()).isNull();
    }

    @Test
    void missingFilterSuppressesBothFreeTextSourcesWithoutLosingCounts() {
        var scan = scan(1);
        task("running", "private name", 1, 7, 0);
        bind(1, "running", SESSION, 7, false, true);
        assertThat(HostSecurityProgress.read(List.of(scan), db, null).get(1L)).isEqualTo(new View(null, null, 1));
        observe(1, SESSION, null, "private observation", AT);
        assertThat(HostSecurityProgress.read(List.of(scan), db, null).get(1L)).isEqualTo(new View(null, null, 1));
    }

    @Test
    void oneScanAndAFullPageUseThreeReadsAndEmptyInputUsesNone() {
        var scans = LongStream.rangeClosed(1, 200).mapToObj(this::scan).toList();
        observe(1, SESSION, null, "first", AT);
        task("last", "last", 0, 7, 0);
        bind(200, "last", SESSION, 7, false, true);
        continuation(1, SESSION, 7, "run-200", "QUESTION", "WAITING");
        for (int size : List.of(0, 1, 200)) {
            db.statements = 0;
            var result = HostSecurityProgress.read(scans.subList(0, size), db, FILTER);
            assertThat(db.statements).isEqualTo(size == 0 ? 0 : 3);
            assertThat(result).hasSize(size);
            if (size == 0) continue;
            assertThat(result.get(1L)).isEqualTo(new View(new Step("AI_RECORD", "first", null), null, 0));
            if (size == 200) {
                assertThat(result.get(199L)).isEqualTo(new View(null, null, 0));
                assertThat(result.get(200L)).isEqualTo(new View(new Step("HOST_TASK", "last", 0),
                        new Waiting("QUESTION", StorageTime.iso(AT.plusHours(1))), 1));
            }
        }
    }

    private View read(HostSecurityScan scan) {
        return HostSecurityProgress.read(List.of(scan), db, FILTER).get(scan.getId());
    }

    private HostSecurityScan scan(long id) {
        var scan = new HostSecurityScan();
        scan.setId(id);
        scan.setAiSessionId(SESSION);
        scan.setActorUserId(7L);
        scan.setAiRunId("run-" + id);
        scan.setStatus(HostSecurityScanStatus.WAITING);
        db.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,ai_run_id,
                        submission_key_digest,request_digest,status,request_snapshot_json)
                VALUES(?,'MANUAL',7,?,?,?,'digest','WAITING','{}')
                """, id, SESSION, scan.getAiRunId(), "key-" + id);
        return scan;
    }

    private void observe(long scan, String session, String task, String summary, LocalDateTime received) {
        db.update("""
                INSERT INTO host_security_observation(scan_id,finding_id,session_id,source,task_id,evidence_summary,
                        observed_at,received_at,finding_revision)
                VALUES(?,1,?,'AI',?,?,?,?,1)
                """, scan, session, task, summary, AT, received);
    }

    private void task(String id, String name, int status, int owner, int seconds) {
        db.update("""
                INSERT INTO task(id,name,status,created_by,created_at,script_type,timeout_seconds,provenance_json)
                VALUES(?,?,?,?,?,'shell',60,?)
                """, id, name, status, owner, AT.plusSeconds(seconds), "{\"sessionId\":\"" + SESSION + "\"}");
    }

    private void bind(long scan, String task, String session, int actor, boolean pending, boolean success) {
        String call = "call-" + task;
        db.update("INSERT INTO ai_resource_tool_call(invocation_id,intent_digest,state) VALUES(?,'digest','STARTED')", call);
        db.update("""
                INSERT INTO host_security_dispatch_evidence(invocation_id,scan_id,run_id,session_id,actor_user_id,task_id,
                        pending_confirmation) VALUES(?,?,'prior-run',?,?,?,?)
                """, call, scan, session, actor, task, pending);
        if (success) db.update("UPDATE ai_resource_tool_call SET state='SUCCEEDED',result_text='{}' WHERE invocation_id=?", call);
    }

    private void confirm(String pending, String actual, int actor, String status, boolean consumed) {
        bind(1, pending, SESSION, 7, true, true);
        db.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                        final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,
                        expires_at,consumed_at,dispatched_task_id)
                VALUES(?,?,?,'user','ai_auto','shell','private','[]','private',60,'fixture','MEDIUM',?,?,?,?,?)
                """, "decision-" + pending, pending, actor, status, AT, AT.plusHours(1), consumed ? AT : null, actual);
    }

    private void continuation(int id, String session, int actor, String run, String kind, String state) {
        db.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                        pending_tool_call_id,pending_tool_name,state,context_fingerprint,created_at,expires_at)
                VALUES(?,?,?,?,'MAIN',?,?,'call','tool',?,'fingerprint',?,?)
                """, "wait-" + id, session, actor, run, kind, "ref-" + id, state, AT.plusSeconds(id), AT.plusHours(1));
    }

    private static final class CountingJdbc extends JdbcTemplate {
        int statements;

        CountingJdbc() {
            super(new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
            update("""
                    INSERT INTO host_security_finding(id,fingerprint,agent_id,generation,severity,type,confidence,
                            title,first_seen_at,last_seen_at,created_by)
                    VALUES(1,'fingerprint','host',1,'HIGH','EXPOSURE','LIKELY','fixture',?,?,7)
                    """, AT, AT);
        }

        @Override protected void applyStatementSettings(Statement statement) throws SQLException {
            super.applyStatementSettings(statement);
            statements++;
        }
    }
}
