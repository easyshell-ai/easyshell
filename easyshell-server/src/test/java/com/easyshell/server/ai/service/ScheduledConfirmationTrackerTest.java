package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.easyshell.server.common.time.StorageTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ScheduledConfirmationTrackerTest {
    private JdbcTemplate jdbc;
    private ScheduledConfirmationTracker tracker;

    @BeforeEach
    void setup() {
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(data);
        tracker = new ScheduledConfirmationTracker(jdbc, new DataSourceTransactionManager(data),
                new SensitiveDataFilter(), mock(ScheduledApprovalReconciler.class));
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(71001,'tracker','test','user',1)");
    }

    @AfterEach
    void stop() {
        tracker.shutdown();
    }

    @Test
    void staleClaimCasRequiresAnUnboundOrdinaryOccurrence() {
        var now = StorageTime.now();
        for (int i = 1; i <= 4; i++) {
            jdbc.update("""
                    INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,active_schedule_id,slot_key,state,
                            planned_epoch,created_at,next_check_at,task_id)
                    VALUES(?,?,?,?,'CLAIMED',?,?,CURRENT_TIMESTAMP(6),?)
                    """, "run-" + i, i, i, i == 4 ? "security:4" : "cron:" + i, i == 4 ? null : 123L,
                    i == 2 ? now : now.minusMinutes(3), i == 3 ? "already-bound" : null);
        }
        tracker.refresh();
        assertSettled(1, "FAILED");
        assertThat(field(1, "error")).isEqualTo("CLAIM_EXPIRED");
        for (int id = 2; id <= 4; id++) assertThat(field(id, "state")).isEqualTo("CLAIMED");
        assertThat(tracker.legacyBusy(4)).isFalse();
    }

    @Test
    void pendingTaskIdIsNotAnExecutionAndOnlyUnconsumedDecisionsCanCancel() {
        waiting(1, false);
        waiting(2, false);
        waiting(3, false);
        waiting(4, false);
        jdbc.update("UPDATE dispatch_confirmation SET status='rejected' WHERE pending_task_id='p2'");
        jdbc.update("""
                UPDATE dispatch_confirmation SET expires_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6))
                WHERE pending_task_id='p3'
                """);
        jdbc.update("""
                UPDATE dispatch_confirmation SET status='approved',consumed_at=CURRENT_TIMESTAMP(6)
                WHERE pending_task_id='p4'
                """);
        tracker.refresh();
        assertThat(field(1, "state")).isEqualTo("WAITING");
        assertThat(field(1, "active_schedule_id")).isEqualTo("1");
        assertThat(report(1, "status")).isEqualTo("pending_confirmation");
        assertThat(report(1, "execution_task_id")).isNull();
        assertSettled(2, "CANCELLED");
        assertThat(report(2, "status")).isEqualTo("rejected");
        assertThat(field(2, "error")).isEqualTo("CONFIRMATION_REJECTED");
        assertSettled(3, "CANCELLED");
        assertThat(report(3, "status")).isEqualTo("expired");
        assertThat(field(3, "error")).isEqualTo("CONFIRMATION_EXPIRED");
        assertThat(field(4, "state")).isEqualTo("UNKNOWN");
        assertThat(field(4, "active_schedule_id")).isEqualTo("4");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job", Integer.class)).isZero();
    }

    @Test
    void missingConfirmationAndInactiveAccountCloseOnlyUnconsumedIntents() {
        waiting(1, false);
        waiting(2, false);
        jdbc.update("DELETE FROM dispatch_confirmation WHERE pending_task_id='p1'");
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=71001");
        tracker.refresh();
        assertSettled(1, "FAILED");
        assertThat(report(1, "status")).isEqualTo("invalid");
        assertSettled(2, "CANCELLED");
        assertThat(report(2, "status")).isEqualTo("blocked");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt", Integer.class)).isZero();
    }

    @Test
    void aConsumedApprovalTracksOnlyTheNewTaskAndItsFrozenCompleteResults() {
        waiting(1, false, 2);
        confirm(1, 2);
        jdbc.update("""
                UPDATE ai_schedule_occurrence SET state='SENT',task_id='t1' WHERE id='run-1'
                """);
        jdbc.update("UPDATE ai_inspect_report SET execution_task_id='t1',status='running' WHERE id=1");
        jdbc.update("UPDATE ai_inspect_report_task_binding SET task_id='t1' WHERE report_id=1");
        reserve(1);
        send("t1", 1);
        result("t1-1", 2, 0, "password=do-not-copy");
        tracker.refresh();
        assertThat(report(1, "status")).isEqualTo("running");
        assertThat(report(1, "script_output")).isNull();
        assertThat(reservations(1)).isEqualTo(2);
        send("t1", 2);
        result("t1-2", 2, 0, "final");
        tracker.refresh();
        assertSettled(1, "COMPLETED");
        assertThat(report(1, "status")).isEqualTo("success");
        assertThat(report(1, "pending_task_id")).isEqualTo("p1");
        assertThat(report(1, "script_output")).isEqualTo("[\"password=***\",\"final\"]");
        assertThat(report(1, "output_coverage")).isEqualTo("COMPLETE");
        assertThat(report(1, "postprocess_state")).isEqualTo("pending");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt", Integer.class)).isEqualTo(2);
    }

    @Test
    void missingOutputFromOneHostCannotBeHiddenByAnotherHostsResult() {
        running(1, 2, false);
        send("t1", 1);
        send("t1", 2);
        result("t1-1", 2, 0, "first");
        result("t1-2", 2, 0, "");
        tracker.refresh();
        assertSettled(1, "COMPLETED");
        assertThat(report(1, "output_coverage")).isEqualTo("MISSING");
    }

    @Test
    void failedCanaryWaitsForUnsentSiblingsAndDoesNotCancelThemItself() {
        running(1, 2, false);
        send("t1", 1);
        result("t1-1", 3, 1, "failure");
        tracker.refresh();
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id='t1-2'", Integer.class)).isZero();
        assertThat(reservations(1)).isEqualTo(2);
        assertThat(report(1, "postprocess_state")).isNull();
        jdbc.update("UPDATE job SET status=3,finished_at=CURRENT_TIMESTAMP(6),output='not sent' WHERE id='t1-2'");
        tracker.refresh();
        assertSettled(1, "FAILED");
        assertThat(field(1, "error")).isEqualTo("JOBS_FAILED");
        assertThat(report(1, "status")).isEqualTo("failed");
        assertThat(report(1, "script_output")).isEqualTo("[\"failure\",\"not sent\"]");
        assertThat(report(1, "output_coverage")).isEqualTo("MISSING");
        assertThat(report(1, "postprocess_state")).isEqualTo("pending");
    }

    @Test
    void unknownDominatesLocalFailureUntilALateReceiptAndHaltIsIrreversible() {
        running(1, 1, false);
        running(2, 2, false);
        send("t1", 1);
        send("t2", 1);
        jdbc.update("UPDATE job SET status=4,finished_at=CURRENT_TIMESTAMP(6) WHERE id='t2-2'");
        jdbc.update("UPDATE job SET status=6 WHERE status=1");
        jdbc.update("UPDATE job_send_attempt SET state='UNKNOWN'");
        tracker.refresh();
        for (int id = 1; id <= 2; id++) {
            assertUnknown(id);
            assertThat(report(id, "script_output")).isNull();
        }
        result("t1-1", 2, 0, "late");
        result("t2-1", 2, 0, "late");
        due();
        tracker.refresh();
        assertSettled(1, "COMPLETED");
        assertSettled(2, "FAILED");
        assertThat(report(1, "script_output")).isEqualTo("late");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_schedule_occurrence WHERE halted=TRUE",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt", Integer.class)).isEqualTo(2);
    }

    @Test
    void noSuccessFromCountersMissingOrConflictingReceiptsOrAnIncompleteTargetSet() {
        for (int id = 1; id <= 6; id++) running(id, id == 6 ? 2 : 1, false);
        for (int id = 2; id <= 6; id++) send("t" + id, 1);
        result("t2-1", 2, 0, "wrong status", 3);
        result("t3-1", 2, 1, "wrong exit");
        result("t4-1", 2, null, "missing exit");
        result("t5-1", 2, 7, "nonzero");
        result("t6-1", 2, 0, "partial");
        jdbc.update("UPDATE job SET status=2,exit_code=0 WHERE id IN ('t1-1','t3-1')");
        jdbc.update("UPDATE task SET status=2,total_count=1,success_count=1");
        tracker.refresh();
        for (int id : new int[]{1, 2, 3, 4, 6}) assertUnknown(id);
        assertSettled(5, "FAILED");
    }

    @Test
    void legacySentIsNotAnActiveBackfillOrProofOfExecutionAndFalseFailuresBlockUntilVerified() {
        running(1, 1, true);
        running(2, 1, true);
        send("t1", 1);
        result("t1-1", 2, 0, "retained");
        jdbc.update("UPDATE ai_inspect_report SET status='success',script_output='old',postprocess_state='completed_delivered' WHERE id=1");
        send("t2", 1);
        jdbc.update("UPDATE job SET status=6 WHERE id='t2-1'");
        jdbc.update("UPDATE job_send_attempt SET state='UNKNOWN' WHERE job_id='t2-1'");
        jdbc.update("UPDATE ai_inspect_report SET status='failed',postprocess_state='notification_unknown' WHERE id=2");
        assertThat(tracker.legacyBusy(1)).isFalse();
        assertThat(tracker.legacyBusy(2)).isTrue();
        tracker.refresh();
        assertThat(report(1, "script_output")).isEqualTo("old");
        assertThat(report(1, "postprocess_state")).isEqualTo("completed_delivered");
        assertThat(field(2, "state")).isEqualTo("UNKNOWN");
        assertThat(field(2, "active_schedule_id")).isNull();
        assertThat(report(2, "status")).isEqualTo("unknown");
        assertThat(tracker.legacyBusy(2)).isTrue();
        result("t2-1", 2, 0, "late");
        due();
        tracker.refresh();
        assertThat(tracker.legacyBusy(2)).isFalse();
        assertThat(report(2, "status")).isEqualTo("success");
        assertThat(report(2, "postprocess_state")).isEqualTo("notification_unknown");
    }

    @Test
    void legacyApprovalFollowsItsConsumedTaskAndAnUnlinkedReportStillProtectsTheSchedule() {
        waiting(1, true);
        confirm(1, 1);
        running(2, 1, true);
        jdbc.update("UPDATE ai_inspect_report SET ai_analysis='historical' WHERE id=1");
        jdbc.update("DELETE FROM ai_schedule_occurrence WHERE id='run-2'");
        send("t1", 1);
        send("t2", 1);
        assertThat(tracker.legacyBusy(1)).isTrue();
        assertThat(tracker.legacyBusy(2)).isTrue();
        tracker.refresh();
        assertThat(report(1, "execution_task_id")).isEqualTo("t1");
        assertThat(report(1, "pending_task_id")).isEqualTo("p1");
        assertThat(report(1, "status")).isEqualTo("running");
        assertThat(jdbc.queryForObject("SELECT task_id FROM ai_inspect_report_task_binding WHERE report_id=1",
                String.class)).isEqualTo("t1");
        result("t1-1", 2, 0, "approved");
        result("t2-1", 2, 0, "orphan");
        due();
        tracker.refresh();
        assertThat(tracker.legacyBusy(1)).isFalse();
        assertThat(tracker.legacyBusy(2)).isFalse();
        assertThat(report(2, "status")).isEqualTo("success");
        assertThat(report(1, "ai_analysis")).isEqualTo("historical");
        for (int id : new int[]{1, 2}) {
            assertThat(report(id, "postprocess_state")).isNull();
            assertThat(report(id, "output_coverage")).isNull();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_schedule_occurrence", Integer.class)).isOne();
    }

    @Test
    void failedReportWriteRollsBackOnlyItsOccurrenceAndReservations() {
        for (int id = 1; id <= 2; id++) {
            running(id, 1, false);
            send("t" + id, 1);
            result("t" + id + "-1", 2, 0, "ok");
        }
        jdbc.execute("ALTER TABLE ai_inspect_report ADD CONSTRAINT test_failure CHECK(id<>1 OR status<>'success')");
        tracker.refresh();
        assertSettled(2, "COMPLETED");
        assertThat(field(1, "state")).isEqualTo("SENT");
        assertThat(field(1, "active_schedule_id")).isEqualTo("1");
        assertThat(reservations(1)).isEqualTo(2);
        jdbc.execute("ALTER TABLE ai_inspect_report DROP CONSTRAINT test_failure");
        due();
        tracker.refresh();
        assertSettled(1, "COMPLETED");
    }

    private void running(int id, int count, boolean legacy) {
        task("t" + id, count, false);
        if (legacy) jdbc.update("UPDATE task SET source='user' WHERE id=?", "t" + id);
        bind(id, false, legacy);
        if (!legacy) reserve(id);
    }

    private void waiting(int id, boolean legacy) {
        waiting(id, legacy, 1);
    }

    private void waiting(int id, boolean legacy, int count) {
        String pending = "p" + id;
        task(pending, count, true);
        bind(id, true, legacy);
        jdbc.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,expires_at)
                VALUES(?,?,71001,'tracker','scheduled','shell','echo test','[]','echo test',120,'test','HIGH','pending',
                       CURRENT_TIMESTAMP(6),TIMESTAMPADD(MINUTE,15,CURRENT_TIMESTAMP(6)))
                """, "c" + id, pending);
    }

    private void confirm(int id, int count) {
        task("t" + id, count, false);
        jdbc.update("""
                UPDATE dispatch_confirmation SET status='approved',dispatched_task_id=?,consumed_at=CURRENT_TIMESTAMP(6),
                    decided_at=CURRENT_TIMESTAMP(6),decided_by=submitted_by WHERE pending_task_id=?
                """, "t" + id, "p" + id);
    }

    private void bind(int id, boolean waiting, boolean legacy) {
        String task = (waiting ? "p" : "t") + id;
        jdbc.update("""
                INSERT INTO ai_inspect_report(id,scheduled_task_id,status,created_by,pending_task_id,execution_task_id)
                VALUES(?,?,?,71001,?,?)
                """, id, id, waiting ? "pending_confirmation" : "running", waiting ? task : null, waiting ? null : task);
        jdbc.update("INSERT INTO ai_inspect_report_task_binding(report_id,task_id) VALUES(?,?)", id, task);
        jdbc.update("""
                INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,report_id,task_id,
                         pending_task_id,planned_epoch,active_schedule_id,next_check_at)
                VALUES(?,?,?,?,?,?,?,?,?,CASE WHEN ? THEN NULL ELSE CURRENT_TIMESTAMP(6) END)
                """, "run-" + id, id, (legacy ? "slot:" : "cron:") + id, waiting && !legacy ? "WAITING" : "SENT",
                id, task, waiting && !legacy ? task : null, legacy ? null : 123L, legacy ? null : id, legacy);
    }

    private void task(String task, int count, boolean pending) {
        jdbc.update("""
                INSERT INTO task(id,name,source,status,total_count,created_by,timeout_seconds,created_at)
                VALUES(?,'fixture','scheduled',?,?,71001,120,CURRENT_TIMESTAMP(6))
                """, task, pending ? 6 : 1, count);
        jdbc.update("INSERT INTO task_target_snapshot VALUES(?,?,0)", task, count);
        for (int i = 1; i <= count; i++) {
            jdbc.update("INSERT INTO task_target_snapshot_item VALUES(?,?,7)", task, "host-" + i);
        }
        jdbc.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id=?", task);
        if (!pending) {
            for (int i = 1; i <= count; i++) {
                jdbc.update("INSERT INTO job(id,task_id,agent_id,status,target_generation) VALUES(?,?,?,0,7)",
                        task + "-" + i, task, "host-" + i);
            }
        }
    }

    private void send(String task, int index) {
        String job = task + "-" + index;
        jdbc.update("""
                INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                        state,started_at,lease_until)
                VALUES(?,?,?,?,7,'connection','BOUND','SEND_STARTED',CURRENT_TIMESTAMP(6),
                        TIMESTAMPADD(SECOND,180,CURRENT_TIMESTAMP(6)))
                """, job, "attempt-" + job, task, "host-" + index);
        jdbc.update("UPDATE job SET status=1,started_at=CURRENT_TIMESTAMP(6) WHERE id=?", job);
    }

    private void result(String job, int status, Integer exit, String output) {
        result(job, status, exit, output, status);
    }

    private void result(String job, int status, Integer exit, String output, int jobStatus) {
        result(job, status, exit, output, jobStatus, "COMPLETE");
    }

    @Test
    void distinctJsonResultsRemainSeparateAcrossRedaction() {
        running(1, 2, false);
        send("t1", 1);
        send("t1", 2);
        result("t1-1", 2, 0, "{\"cpu\":12,\"token\":\"private\"}");
        result("t1-2", 2, 0, "{\"cpu\":98}");
        tracker.refresh();
        var evidence = new com.easyshell.server.ai.security.SensitiveDataFilter().evidence(report(1, "script_output"));
        assertThat(evidence.retained()).isTrue();
        assertThat(evidence.text()).contains("12", "98", "***").doesNotContain("private");
        assertThat(report(1, "output_coverage")).isEqualTo("COMPLETE");
    }

    @Test
    void onlyAnExplicitlyCompleteReceiptProvesCoverage() {
        String[] flags = {null, "TRUNCATED", "COMPLETE"};
        for (int id = 1; id <= flags.length; id++) {
            running(id, 1, false);
            send("t" + id, 1);
            result("t" + id + "-1", 2, 0, "same output", 2, flags[id - 1]);
        }
        tracker.refresh();
        assertThat(report(1, "output_coverage")).isEqualTo("MISSING");
        assertThat(report(2, "output_coverage")).isEqualTo("TRUNCATED");
        assertThat(report(3, "output_coverage")).isEqualTo("COMPLETE");
    }

    private void result(String job, int status, Integer exit, String output, int jobStatus, String coverage) {
        jdbc.update("""
                UPDATE job_send_attempt SET state='RESULT',result_status=?,result_exit_code=?,result_output=?,
                       result_coverage=?,finished_at=CURRENT_TIMESTAMP(6) WHERE job_id=?
                """, status, exit, output, coverage, job);
        jdbc.update("UPDATE job SET status=?,exit_code=?,output='untrusted live log' WHERE id=?", jobStatus, exit, job);
    }

    private void reserve(int id) {
        jdbc.update("INSERT INTO ai_schedule_reservation VALUES(?,?),(?,?)",
                "global:" + id, "run-" + id, "host:" + id, "run-" + id);
    }

    private void due() {
        jdbc.update("UPDATE ai_schedule_occurrence SET next_check_at=CURRENT_TIMESTAMP(6) WHERE next_check_at IS NOT NULL");
    }

    private String field(int id, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM ai_schedule_occurrence WHERE id=?", String.class, "run-" + id);
    }

    private String report(int id, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM ai_inspect_report WHERE id=?", String.class, id);
    }

    private int reservations(int id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ai_schedule_reservation WHERE occurrence_id=?", Integer.class, "run-" + id);
    }

    private void assertUnknown(int id) {
        assertThat(field(id, "state")).isEqualTo("UNKNOWN");
        assertThat(field(id, "active_schedule_id")).isEqualTo(String.valueOf(id));
        assertThat(field(id, "next_check_at")).isNotNull();
        assertThat(report(id, "status")).isEqualTo("unknown");
        assertThat(report(id, "postprocess_state")).isNull();
        assertThat(reservations(id)).isEqualTo(2);
    }

    private void assertSettled(int id, String state) {
        assertThat(field(id, "state")).isEqualTo(state);
        assertThat(field(id, "active_schedule_id")).isNull();
        assertThat(field(id, "next_check_at")).isNull();
        assertThat(reservations(id)).isZero();
    }
}
