package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.service.HostSecurityDispatchEvidence;
import com.easyshell.server.hostsecurity.service.HostSecurityEvidence;
import com.easyshell.server.hostsecurity.service.HostSecurityEvidence.Evidence;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class HostSecurityEvidenceTest {
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 1, 0, 0);
    private static final Target HOST = new Target("host-1", 3);
    private static final HostSecurityScanTarget FROZEN = frozen(HOST);
    private static final List<HostSecurityScanTarget> SCOPE = List.of(FROZEN);

    private static final class CountingJdbc extends JdbcTemplate {
        int statements;

        CountingJdbc(SingleConnectionDataSource source) { super(source); }

        @Override protected void applyStatementSettings(Statement statement) throws SQLException {
            super.applyStatementSettings(statement);
            statements++;
        }
    }

    private final SingleConnectionDataSource source = new SingleConnectionDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "", true);
    private final CountingJdbc db = new CountingJdbc(source);
    private final HostSecurityDispatchEvidence dispatch = new HostSecurityDispatchEvidence(db);
    private final TaskTargetSnapshotRepository snapshots = new TaskTargetSnapshotRepository(db);
    private final DispatchProvenanceCodec codec = new DispatchProvenanceCodec();
    private final HostSecurityEvidence evidence = new HostSecurityEvidence(dispatch, snapshots, codec);
    private final HostSecurityScan scan = new HostSecurityScan();

    @BeforeEach void setup() {
        scan.setId(11L);
        scan.setActorUserId(7L);
        scan.setAiSessionId("session-1");
        scan.setAiRunId("resumed-run");
        db.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,active_session_id,
                        submission_key_digest,request_digest,status,request_snapshot_json,ai_run_id)
                VALUES(11,'MANUAL',7,'session-1','session-1',?,?,'RUNNING','{}','resumed-run')
                """, "a".repeat(64), "b".repeat(64));
    }

    @AfterEach void close() {
        db.execute("SHUTDOWN");
        source.destroy();
    }

    @Test void confirmedDispatchMustBeConsumedByTheRightActorAndResolvedBeforeFilteringOrDeduplication() {
        task("actual", List.of(HOST));
        success("actual", HOST, "job");
        bind("pending", true);
        confirmation("pending", "actual", null);
        assertThat(evidence.evidence(scan, SCOPE)).isEmpty();
        db.update("UPDATE dispatch_confirmation SET consumed_at=?,submitted_by=8", AT);
        assertThat(evidence.evidence(scan, SCOPE)).isEmpty();
        db.update("UPDATE dispatch_confirmation SET submitted_by=7,status='rejected'");
        assertThat(evidence.evidence(scan, SCOPE)).isEmpty();
        db.update("UPDATE dispatch_confirmation SET status='approved'");
        var expected = new Evidence("actual", "job", FROZEN.getId());
        assertThat(evidence.find(scan, SCOPE, FROZEN.getId(), "actual", null)).contains(expected);
        assertThat(evidence.find(scan, SCOPE, FROZEN.getId(), "actual", "job")).contains(expected);
        assertThat(evidence.find(scan, SCOPE, FROZEN.getId(), "pending", "job")).isEmpty();
        assertThat(evidence.find(scan, SCOPE, FROZEN.getId(), "actual", "JOB")).isEmpty();
        assertThat(evidence.find(scan, SCOPE, FROZEN.getId(), "ACTUAL", "job")).isEmpty();
        bind("actual", false);
        assertThat(dispatch.dispatchedTaskIds(11, "session-1", 7, null)).containsExactly("actual");
        assertThat(evidence.evidence(scan, SCOPE)).containsExactly(expected);
    }

    @Test void earlierRunRequiresSameScanActorSessionAndValidTaskProvenance() {
        bind("task", false);
        task("task", List.of(HOST));
        success("task", HOST, "job");
        assertThat(evidence.evidence(scan, SCOPE)).containsExactly(new Evidence("task", "job", FROZEN.getId()));
        scan.setId(12L);
        assertThat(evidence.evidence(scan, List.of(new HostSecurityScanTarget(12L, "host-1", 3)))).isEmpty();
        scan.setId(11L);
        scan.setAiSessionId("other");
        assertThat(evidence.evidence(scan, SCOPE)).isEmpty();
        scan.setAiSessionId("session-1");
        scan.setActorUserId(8L);
        assertThat(evidence.evidence(scan, SCOPE)).isEmpty();
        scan.setActorUserId(7L);
        db.update("UPDATE task SET created_by=8 WHERE id='task'");
        assertThat(evidence.evidence(scan, SCOPE)).isEmpty();
        db.update("UPDATE task SET created_by=7,script_type='other' WHERE id='task'");
        assertThat(evidence.evidence(scan, SCOPE)).isEmpty();
        for (String invalid : List.of("{}", codec.encode(DispatchProvenance.global(7L)),
                proof("SESSION-1", 7, List.of(HOST)), proof("session-1", 8, List.of(HOST)))) {
            db.update("UPDATE task SET script_type='shell',provenance_json=? WHERE id='task'", invalid);
            assertThat(evidence.evidence(scan, SCOPE)).isEmpty();
        }
    }

    @Test void aSingleForeignSnapshotMemberInvalidatesEvenAnExplicitlyRequestedSuccessfulJob() {
        var other = new Target("host-2", 4);
        bind("multi", false);
        task("multi", List.of(HOST, other));
        success("multi", HOST, "job");
        var both = List.of(FROZEN, frozen(other));
        assertThat(evidence.find(scan, both, FROZEN.getId(), "multi", "job")).isPresent();
        for (var foreign : List.of(new HostSecurityScanTarget(12L, "host-2", 4),
                new HostSecurityScanTarget(11L, "host-2", 3), new HostSecurityScanTarget(11L, "HOST-2", 4))) {
            assertThat(evidence.find(scan, List.of(FROZEN, foreign), FROZEN.getId(), "multi", "job")).isEmpty();
        }
        db.update("UPDATE task SET provenance_json=? WHERE id='multi'", proof("session-1", 7, List.of(HOST)));
        assertThat(evidence.find(scan, both, FROZEN.getId(), "multi", "job")).isEmpty();
    }

    @Test void jobAmbiguityIsPerTaskAndAgentAndIncludesFailedAndUnboundJobs() {
        var second = new Target("second", 2);
        var both = List.of(FROZEN, frozen(second));
        bind("first", false);
        task("first", List.of(HOST, second));
        success("first", HOST, "good");
        success("first", second, "second-job");
        db.update("INSERT INTO job(id,task_id,agent_id,status) VALUES('failed','first','host-1',3)");
        assertThat(evidence.find(scan, both, FROZEN.getId(), "first", "good")).isEmpty();
        assertThat(evidence.evidence(scan, both)).containsExactly(new Evidence("first", "second-job", frozen(second).getId()));
        success("first", second, "another-success");
        assertThat(evidence.evidence(scan, both)).isEmpty();
    }

    @Test void jobAndReceiptMustIndependentlySucceed() {
        for (String id : List.of("missing", "unknown", "started", "result-exit", "result-status", "job-unknown",
                "job-exit", "job-null", "valid")) {
            bind(id, false);
            task(id, List.of(HOST));
            job(id, HOST, id);
            if (!id.equals("missing")) claim(id, HOST, id);
            switch (id) {
                case "missing", "started" -> { }
                case "unknown" -> db.update("UPDATE job_send_attempt SET state='UNKNOWN' WHERE job_id=?", id);
                case "result-exit" -> result(id, 2, 1);
                case "result-status" -> result(id, 3, 0);
                default -> result(id, 2, 0);
            }
            Integer exit = switch (id) { case "job-exit" -> 1; case "job-null" -> null; default -> 0; };
            db.update("UPDATE job SET status=?,exit_code=? WHERE id=?", id.equals("job-unknown") ? 6 : 2, exit, id);
        }
        assertThat(evidence.evidence(scan, SCOPE)).containsExactly(new Evidence("valid", "valid", FROZEN.getId()));
    }

    @Test void collatedAliasesWrongGenerationsAndDuplicateResultsCannotQualify() {
        bind("pending", true);
        confirmation("pending", "actual", AT);
        task("actual", List.of(HOST));
        success("actual", HOST, "job");

        // Copy the fixture into an isolated projection without the immutable ledger's PK and FK guards.
        db.execute("CREATE SCHEMA projection");
        db.execute("SET SCHEMA projection");
        for (String table : List.of("ai_resource_tool_call", "host_security_dispatch_evidence", "dispatch_confirmation",
                "task", "task_target_snapshot", "task_target_snapshot_item", "job", "job_send_attempt")) {
            db.execute("CREATE TABLE " + table + " AS SELECT * FROM public." + table);
        }
        for (String column : List.of("host_security_dispatch_evidence ALTER COLUMN session_id",
                "ai_resource_tool_call ALTER COLUMN invocation_id", "dispatch_confirmation ALTER COLUMN pending_task_id",
                "task_target_snapshot ALTER COLUMN task_id", "task_target_snapshot_item ALTER COLUMN task_id",
                "task ALTER COLUMN id", "job ALTER COLUMN task_id", "job_send_attempt ALTER COLUMN job_id",
                "job_send_attempt ALTER COLUMN task_id", "job_send_attempt ALTER COLUMN agent_id")) {
            db.execute("ALTER TABLE " + column + " VARCHAR_IGNORECASE(64)");
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM job_send_attempt WHERE job_id='JOB'", Integer.class)).isOne();
        assertThat(evidence.evidence(scan, SCOPE)).hasSize(1);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.executeWithoutResult(status -> {
            db.update("UPDATE job SET target_generation=4");
            db.update("UPDATE job_send_attempt SET generation=4");
            assertThat(evidence.evidence(scan, SCOPE)).isEmpty();
            status.setRollbackOnly();
        });
        for (String damage : List.of(
                "UPDATE host_security_dispatch_evidence SET session_id='SESSION-1'",
                "UPDATE ai_resource_tool_call SET invocation_id='CALL-PENDING'",
                "UPDATE dispatch_confirmation SET pending_task_id='PENDING'",
                "UPDATE dispatch_confirmation SET dispatched_task_id='ACTUAL'",
                "UPDATE task SET id='ACTUAL'",
                "UPDATE task_target_snapshot SET task_id='ACTUAL'",
                "UPDATE task_target_snapshot_item SET task_id='ACTUAL'",
                "UPDATE job SET task_id='ACTUAL'",
                "UPDATE job SET agent_id='HOST-1'",
                "UPDATE job_send_attempt SET job_id='JOB'",
                "UPDATE job_send_attempt SET task_id='ACTUAL'",
                "UPDATE job_send_attempt SET agent_id='HOST-1'",
                "UPDATE job_send_attempt SET generation=4",
                "INSERT INTO job_send_attempt SELECT * FROM job_send_attempt")) {
            tx.executeWithoutResult(status -> {
                assertThat(db.update(damage)).isOne();
                assertThat(evidence.evidence(scan, SCOPE)).as(damage).isEmpty();
                status.setRollbackOnly();
            });
        }
        assertThat(evidence.evidence(scan, SCOPE)).hasSize(1);
    }

    @Test void readsGrowOnlyAtDispatchedTaskBatchBoundariesIncludingConfirmations() {
        assertBudget(SCOPE, List.of(), 1);
        var expected = new ArrayList<Evidence>();
        for (int i = 1; i <= 501; i++) {
            String id = "task-" + i;
            bind("pending-" + i, true);
            confirmation("pending-" + i, id, AT);
            task(id, List.of(HOST));
            success(id, HOST, "job-" + i);
            expected.add(new Evidence(id, "job-" + i, FROZEN.getId()));
            if (i == 1) bind(id, false);
            if (i == 1 || i == 100 || i == 500 || i == 501) assertBudget(SCOPE, expected, i <= 500 ? 4 : 7);
        }
        db.statements = 0;
        assertThat(evidence.find(scan, SCOPE, FROZEN.getId(), "task-501", null)).contains(expected.get(500));
        assertThat(db.statements).isEqualTo(4);
        assertThat(evidence.find(scan, SCOPE, FROZEN.getId(), "task-1", "job-501")).isEmpty();
    }

    @Test void moreTargetsWithinOneTaskDoNotAddQueries() {
        var hosts = IntStream.rangeClosed(1, 100).mapToObj(i -> new Target("host-" + i, i)).toList();
        bind("wide", false);
        task("wide", hosts);
        var expected = new ArrayList<Evidence>();
        for (var target : hosts) {
            String job = "job-" + target.agentId();
            success("wide", target, job);
            expected.add(new Evidence("wide", job, frozen(target).getId()));
        }
        assertBudget(hosts.stream().map(HostSecurityEvidenceTest::frozen).toList(), expected, 4);
    }

    private void assertBudget(List<HostSecurityScanTarget> frozen, List<Evidence> expected, int statements) {
        db.statements = 0;
        assertThat(evidence.evidence(scan, frozen)).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(db.statements).isEqualTo(statements);
    }

    private static HostSecurityScanTarget frozen(Target host) {
        return new HostSecurityScanTarget(11L, host.agentId(), host.generation());
    }

    private void bind(String id, boolean pending) {
        String call = "call-" + id;
        db.update("INSERT INTO ai_resource_tool_call(invocation_id,intent_digest,state) VALUES(?,?,'STARTED')",
                call, "a".repeat(64));
        dispatch.append(new HostSecurityDispatchEvidence.RunBinding(11, "original-run", "session-1", 7), call, id, pending);
        db.update("UPDATE ai_resource_tool_call SET state='SUCCEEDED',result_text='fixture' WHERE invocation_id=?", call);
    }

    private void confirmation(String pending, String actual, LocalDateTime consumed) {
        db.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                        final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,
                        expires_at,consumed_at,dispatched_task_id)
                VALUES(?,?,7,'actor','chat','shell','private','[]','private',60,?,'MEDIUM','approved',?,?,?,?)
                """, "approval-" + pending, pending, "a".repeat(64), AT.minusSeconds(1), AT.plusMinutes(5), consumed, actual);
    }

    private String proof(String session, long actor, List<Target> targets) {
        var hosts = targets.stream().map(t -> new ResourceScope("agent-" + t.agentId(), ResourceType.HOST,
                t.agentId(), t.generation(), actor, "local", List.of(new ResourceScope.HostTarget(t.agentId(), t.generation())))).toList();
        return codec.encode(new DispatchProvenance(2, DispatchProvenance.Mode.HOST_SELECTION, actor,
                DispatchSource.chatSession(session, "local"), session, null, null, null, null, 0, 0, null, hosts));
    }

    private void task(String id, List<Target> hosts) {
        db.update("""
                INSERT INTO task(id,name,status,timeout_seconds,script_type,created_by,provenance_json)
                VALUES(?,'fixture',2,60,'shell',7,?)
                """, id, proof("session-1", 7, hosts));
        snapshots.create(new TaskTargetSnapshot(id, hosts));
    }

    private void success(String task, Target target, String job) {
        job(task, target, job);
        claim(task, target, job);
        result(job, 2, 0);
        db.update("UPDATE job SET status=2,exit_code=0 WHERE id=?", job);
    }

    private void job(String task, Target target, String job) {
        db.update("INSERT INTO job(id,task_id,agent_id,status,target_generation,bound_required) VALUES(?,?,?,0,?,TRUE)",
                job, task, target.agentId(), target.generation());
    }

    private void claim(String task, Target target, String job) {
        db.update("""
                INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                        state,started_at,lease_until) VALUES(?,?,?,?,?,'connection','BOUND','SEND_STARTED',?,?)
                """, job, "attempt-" + job, task, target.agentId(), target.generation(), AT, AT.plusMinutes(1));
    }

    private void result(String job, int status, int exit) {
        db.update("""
                UPDATE job_send_attempt SET state='RESULT',finished_at=?,result_status=?,result_exit_code=? WHERE job_id=?
                """, AT.plusSeconds(5), status, exit, job);
    }
}
