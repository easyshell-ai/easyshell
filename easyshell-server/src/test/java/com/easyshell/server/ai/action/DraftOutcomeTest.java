package com.easyshell.server.ai.action;

import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DraftOutcomeTest {
    private final String draft = UUID.randomUUID().toString();
    private final String digest = "a".repeat(64);
    private String key;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setup() throws Exception {
        var url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(draft.getBytes(StandardCharsets.UTF_8)));
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES
                    ('chat',701,'source',2),('task',701,'initial',0),('manual',701,'later',0)
                """);
        jdbc.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content) VALUES
                    (9,'chat','user','request'),(10,'chat','assistant','draft')
                """);
    }

    private void receipt(String step) {
        jdbc.update("""
                INSERT INTO ai_chat_business_draft(draft_id,actor_id,submission_digest,step_key,step_ordinal,session_id,turn_id,
                    run_id,user_message_id,assistant_message_id,version,fields_json,targets_json,business_id,business_digest)
                VALUES(?,701,?,?,1,'chat','source','producer',9,10,2,'{}','{}',41,?)
                """, draft, "b".repeat(64), step, digest);
        jdbc.update("""
                INSERT INTO ai_chat_draft_receipt(draft_id,actor_id,session_id,turn_id,producer_run_id,
                    assistant_message_id,step_key,draft_version,business_id,business_digest,receipt_json)
                VALUES(?,701,'chat','source','producer',10,?,2,41,?,'{}')
                """, draft, step, digest);
    }

    private void plan() {
        receipt("OPS_PLAN");
        jdbc.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(41,701,1,'P','{}',TRUE)");
        jdbc.update("""
                INSERT INTO ai_ops_plan_submission(actor_id,key_digest,request_digest,plan_id,submitted_version,configuration_session_id)
                VALUES(701,?,?,41,1,'task')
                """, key, digest);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status,trigger_kind,requested_by,wake_version)
                VALUES('task',41,1,701,'PENDING','AUTO_CONFIGURE',701,1),('manual',41,1,701,'FAILED','MANUAL_RUN',701,NULL)
                """);
    }

    private void scan() {
        receipt("SECURITY_SCAN");
        jdbc.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,submission_key_digest,
                    request_digest,status,request_snapshot_json) VALUES(41,'MANUAL',701,'task',?,?,'PENDING','{}')
                """, key, digest);
    }

    private void start() {
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id)
                VALUES('initial','task',701,'RUNNING','r1')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES('r1','initial','task',1,'RUNNING')
                """);
        jdbc.update("UPDATE ai_ops_start SET run_id='r1',status='RUNNING' WHERE session_id='task'");
        jdbc.update("""
                UPDATE host_security_scan SET status='RUNNING',first_ai_run_id='r1',first_ai_turn_id='initial',
                    ai_run_id='r1',ai_turn_id='initial',active_session_id='task'
                """);
    }

    private void waitFor(String run, String ref, boolean approval) {
        jdbc.update("UPDATE ai_chat_turn SET status=?,active_run_id=?,question_id=?,approval_task_id=? WHERE id='initial'",
                approval ? "WAITING_APPROVAL" : "WAITING_QUESTION", run, approval ? null : ref, approval ? ref : null);
        jdbc.update("UPDATE ai_chat_run_attempt SET status='SUSPENDED' WHERE run_id=?", run);
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                    pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                VALUES(?,'task',701,?,'MAIN',?,?,'call','tool','WAITING','hash',TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP))
                """, ref, run, approval ? "RISK_CONFIRMATION" : "QUESTION", ref);
        jdbc.update("UPDATE ai_ops_start SET status='WAITING' WHERE session_id='task'");
        jdbc.update("UPDATE host_security_scan SET status='WAITING',ai_run_id=?", run);
    }

    private void finish(String state) {
        jdbc.update("""
                UPDATE ai_chat_turn SET status=?,active_run_id=NULL,question_id=NULL,approval_task_id=NULL,
                    finished_at=CURRENT_TIMESTAMP WHERE id='initial'
                """, state);
        jdbc.update("UPDATE ai_chat_run_attempt SET status=?,finished_at=CURRENT_TIMESTAMP WHERE run_id='r1'", state);
    }

    private DraftOutcome read() {
        return DraftOutcome.read(jdbc, draft);
    }

    private DraftOutcome outcome(String kind) {
        var result = read();
        assertThat(result).isNotNull();
        assertThat(result.kind()).isEqualTo(kind);
        assertThat(result.terminal()).isEqualTo(!kind.startsWith("WAITING_"));
        if (!"WITHDRAWN".equals(kind)) assertThat(result.key()).matches("[a-f0-9]{64}");
        return result;
    }

    @Test
    void onlyTheSubmittedConfigurationCanProduceAPreadmissionDecision() {
        outcome("WITHDRAWN");
        plan();
        assertThat(read()).isNull();
        jdbc.update("UPDATE ai_ops_start SET status='STARTING' WHERE session_id='task'");
        assertThat(read()).isNull();
        jdbc.update("UPDATE ai_ops_start SET status='FAILED' WHERE session_id='task'");
        var failed = outcome("FAILED");
        jdbc.update("UPDATE ai_ops_start SET status='CANCELLED' WHERE session_id='task'");
        assertThat(outcome("CANCELLED").key()).isNotEqualTo(failed.key());
        jdbc.update("UPDATE ai_ops_start SET status='INTERRUPTED' WHERE session_id='task'");
        outcome("UNKNOWN");
        jdbc.update("UPDATE ai_ops_plan_submission SET configuration_session_id='manual'");
        outcome("WITHDRAWN");
        jdbc.update("UPDATE ai_ops_plan_submission SET configuration_session_id=NULL");
        outcome("WITHDRAWN");
    }

    @Test
    void planEditCancelsTheOriginalStartWhileItsTurnIsStillRunning() {
        plan();
        start();
        jdbc.update("UPDATE ai_ops_start SET status='CANCELLED',error='AI_OPS_PLAN_CHANGED' WHERE session_id='task'");
        outcome("WITHDRAWN");
        jdbc.update("UPDATE ai_ops_plan SET version=2");
        var cancelled = outcome("CANCELLED");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('next',701,'new',0)");
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status,trigger_kind,requested_by,wake_version)
                VALUES('next',41,2,701,'PENDING','AUTO_CONFIGURE',701,1)
                """);
        finish("COMPLETED");
        assertThat(read()).isEqualTo(cancelled);
        jdbc.update("UPDATE ai_chat_turn SET user_id=702 WHERE id='initial'");
        outcome("WITHDRAWN");
    }

    @Test
    void anInvalidatedWaitCannotOutliveThePlanEdit() {
        plan();
        start();
        waitFor("r1", "q1", false);
        outcome("WAITING_QUESTION");
        jdbc.update("UPDATE ai_ops_plan SET version=2");
        outcome("WITHDRAWN");
        jdbc.update("UPDATE ai_ops_start SET status='CANCELLED',error='AI_OPS_PLAN_CHANGED' WHERE session_id='task'");
        outcome("CANCELLED");
        jdbc.update("UPDATE ai_ops_plan SET deleted=TRUE");
        outcome("WITHDRAWN");
    }

    @Test
    void waitIdentityChangesOnlyWithTheConcreteWaitAndAnAnswerImmediatelySuppressesIt() {
        plan();
        start();
        assertThat(read()).isNull();
        waitFor("r1", "q1", false);
        var initial = outcome("WAITING_QUESTION");
        jdbc.update("UPDATE ai_chat_turn SET version=version+1");
        jdbc.update("UPDATE ai_chat_continuation SET version=version+1");
        assertThat(read()).isEqualTo(initial);
        jdbc.update("UPDATE ai_chat_continuation SET state='READY'");
        assertThat(read()).isNull();
        jdbc.update("UPDATE ai_chat_continuation SET state='WAITING',wait_ref='q2'");
        assertThat(read()).isNull();
        jdbc.update("UPDATE ai_chat_turn SET question_id='q2'");
        var next = outcome("WAITING_QUESTION");
        assertThat(next.key()).isNotEqualTo(initial.key());
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES('r2','initial','task',2,'SUSPENDED')
                """);
        assertThat(read()).isNull();
        jdbc.update("UPDATE ai_chat_turn SET active_run_id='r2'");
        assertThat(read()).isNull();
        jdbc.update("UPDATE ai_chat_continuation SET suspended_run_id='r2'");
        assertThat(outcome("WAITING_QUESTION").key()).isNotEqualTo(next.key());
        jdbc.update("UPDATE ai_chat_continuation SET user_id=702");
        assertThat(read()).isNull();
        jdbc.update("UPDATE ai_chat_continuation SET user_id=701,expires_at=TIMESTAMPADD(HOUR,-1,CURRENT_TIMESTAMP)");
        assertThat(read()).isNull();
    }

    @Test
    void aLaterUserTurnCannotReplaceTheConfigurationResult() {
        plan();
        start();
        finish("COMPLETED");
        assertThat(read()).isNull();
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED' WHERE session_id='task'");
        var done = outcome("COMPLETED");
        laterTurn();
        assertThat(read()).isEqualTo(done);
        jdbc.update("UPDATE ai_chat_turn SET user_id=702 WHERE id='initial'");
        outcome("WITHDRAWN");
    }

    private void laterTurn() {
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id) VALUES('later','task',701,'RUNNING','other')");
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES('other','later','task',1,'RUNNING')
                """);
    }

    @Test
    void scanUsesTheBusinessResultAndChecksTheOriginalActorAndTurn() {
        scan();
        assertThat(read()).isNull();
        jdbc.update("UPDATE host_security_scan SET status='FAILED'");
        outcome("FAILED");
        start();
        waitFor("r1", "approval", true);
        var waiting = outcome("WAITING_APPROVAL");
        jdbc.update("UPDATE host_security_scan SET version=version+1");
        assertThat(read()).isEqualTo(waiting);
        finish("COMPLETED");
        assertThat(read()).isNull();
        jdbc.update("UPDATE host_security_scan SET status='PARTIAL',active_session_id=NULL");
        outcome("PARTIAL");
        jdbc.update("UPDATE host_security_scan SET status='FAILED'");
        outcome("FAILED");
        jdbc.update("UPDATE host_security_scan SET first_ai_turn_id='different'");
        outcome("WITHDRAWN");
        jdbc.update("UPDATE host_security_scan SET first_ai_turn_id='initial',actor_user_id=702");
        outcome("WITHDRAWN");
    }

    @Test
    void rejectsAFalseCompletionAndAnUnrelatedSubmission() {
        plan();
        start();
        finish("UNKNOWN");
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED' WHERE session_id='task'");
        outcome("WITHDRAWN");
        jdbc.update("UPDATE ai_ops_start SET status='UNKNOWN' WHERE session_id='task'");
        outcome("UNKNOWN");
        jdbc.update("UPDATE ai_ops_plan_submission SET key_digest=?", "c".repeat(64));
        outcome("WITHDRAWN");
    }

    @Test
    void manualRetryDoesNotReopenTheOriginalFailedScan() {
        scan();
        start();
        finish("UNKNOWN");
        jdbc.update("UPDATE host_security_scan SET status='FAILED',active_session_id=NULL");
        outcome("UNKNOWN");
        finish("FAILED");
        var failed = outcome("FAILED");
        laterTurn();
        jdbc.update("UPDATE host_security_scan SET status='RUNNING',active_session_id='task',ai_turn_id='later',ai_run_id='other'");
        assertThat(read()).isEqualTo(failed);
        jdbc.update("UPDATE host_security_scan SET status='COMPLETED',active_session_id=NULL");
        assertThat(read()).isEqualTo(failed);
    }
}
