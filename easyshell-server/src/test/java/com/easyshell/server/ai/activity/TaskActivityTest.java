package com.easyshell.server.ai.activity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TaskActivityTest {
    private static final long ALICE = 801L;
    private static final long BOB = 802L;
    private static final String ZONE = "Asia/Shanghai";
    private static final Instant NOW = Instant.parse("2026-12-15T01:00:00Z");
    private static final LocalDateTime START = StorageTime.encode(Instant.parse("2026-12-13T16:00:00Z"));
    private static final LocalDateTime END = START.plusDays(1);
    private static final String DIGEST = "a".repeat(64);
    private static final Map<String, String> DOMAINS = Map.of("TASK", "SUCCEEDED", "JOB", "SUCCEEDED",
            "APPROVAL", "APPROVED", "WORKFLOW_RUN", "SUCCEEDED");
    private final ObjectMapper json = new ObjectMapper();
    private final UserRepository users = mock(UserRepository.class);
    private JdbcTemplate db;
    private SiteRecords site;
    private int lookups;

    @BeforeEach
    void create() {
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(data) {
            @Override public void query(PreparedStatementCreator psc, RowCallbackHandler handler) {
                lookups++;
                super.query(psc, handler);
            }
        };
        for (long id : List.of(ALICE, BOB)) {
            User user = new User();
            user.setId(id);
            user.setStatus(1);
            when(users.findById(id)).thenReturn(Optional.of(user));
        }
        site = new SiteRecords(new LiteUserAccess(users), new DataSourceTransactionManager(data),
                List.of(new TaskSiteReader(db), new JobSiteReader(db), new ApprovalSiteReader(db),
                        new WorkflowRunSiteReader(db)), Clock.fixed(NOW, ZoneOffset.UTC), ZONE);
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('h1',9,1)");
        db.update("""
                INSERT INTO workflow_version(id,workflow_id,version,definition_json,definition_sha256,is_valid)
                VALUES(84,42,3,'PRIVATE_MATERIAL',?,1)
                """, DIGEST);
    }

    @AfterEach
    void close() { db.execute("SHUTDOWN"); }

    @Test
    void apiAndChatShareTheSameCohortsAndEvidenceButRecheckTheViewerAndOperator() {
        cohort("before", START.minusSeconds(1), ALICE, 1);
        cohort("first", START, ALICE, 1);
        cohort("last", END.minusSeconds(1), BOB, 2);
        cohort("end", END, ALICE, 1);
        var api = new ActivityController(site);
        var viewer = new ActiveUser(BOB, "bob");
        assertThat(api.domains(viewer).getData()).hasSize(4).allSatisfy(domain -> {
            assertThat(domain.prefix()).isEqualTo(domain.domain().toLowerCase(Locale.ROOT));
            assertThat(domain.bases()).containsExactly("STARTED_IN_PERIOD");
            assertThat(domain.filters()).containsExactlyInAnyOrder("operatorId", "status", "host", "generation");
            assertThat(domain.statuses()).contains(DOMAINS.get(domain.domain()));
        });
        var titles = new LinkedHashMap<String, String>();
        for (var domain : DOMAINS.keySet()) {
            var query = Map.<String, Object>of("domain", domain);
            var shared = site.search(ALICE, query, ZONE);
            var account = api.search(query, viewer).getData();
            var comparison = new LinkedHashMap<>(shared);
            comparison.put("queryRef", account.get("queryRef"));
            assertThat(account).isEqualTo(comparison);
            JsonNode page = safe(shared);
            assertThat(page.at("/counts/total").asLong()).isEqualTo(2);
            assertThat(page.at("/items/0/operatedBy").asLong()).isEqualTo(BOB);
            assertThat(page.at("/items/1/operatedBy").asLong()).isEqualTo(ALICE);
            assertThat(page.at("/items/1/startedAt").asText()).isEqualTo("2026-12-13T16:00:00Z");
            assertThat(page.at("/items/1/status").asText()).isEqualTo(DOMAINS.get(domain));
            for (var row : page.path("items")) {
                String ref = row.path("ref").asText();
                assertThat(ref).startsWith(domain.toLowerCase(Locale.ROOT) + ":");
                var detail = api.read(ref, viewer).getData();
                assertThat(detail).isEqualTo(site.read(ALICE, ref));
                assertThat(safe(detail).path("status")).isEqualTo(row.path("status"));
                assertThat(safe(site.projections(BOB, domain, Set.of(ref))).path(ref)).isEqualTo(row);
                titles.put(ref, row.path("title").asText());
            }
            var mine = search(domain, Map.of("operatorFilter", "ME"));
            assertThat(mine.at("/counts/total").asLong()).isOne();
            assertThat(mine.at("/items/0")).isEqualTo(page.at("/items/0"));
            var filtered = search(domain, Map.of("operatorFilter", "SPECIFIC", "operatorId", ALICE,
                    "host", "h1", "generation", 1, "status", DOMAINS.get(domain)));
            assertThat(filtered.at("/counts/total").asLong()).isOne();
            assertThat(filtered.at("/items/0")).isEqualTo(page.at("/items/1"));
            assertThat(search(domain, Map.of("host", "h1", "generation", 9)).at("/counts/total").asLong()).isZero();
            assertThat(search(domain, Map.of("host", "H1", "generation", 1)).at("/counts/total").asLong()).isZero();
            assertThat(search(domain, Map.of("host", "h1", "generation", 1, "operatorFilter", "ME"))
                    .at("/counts/total").asLong()).isZero();
            assertThat(search(domain, Map.of("status", "PENDING")).at("/counts/total").asLong()).isZero();
            var first = search(domain, Map.of("limit", 1));
            assertThat(first.at("/counts/total").asLong()).isEqualTo(2);
            var next = search(domain, Map.of("limit", 1, "cursor", first.path("nextCursor").asText()));
            assertThat(next.at("/items/0")).isEqualTo(page.at("/items/1"));
        }
        var keys = new java.util.HashSet<>(titles.keySet());
        keys.addAll(Set.of("job:removed", "task:missing", "approval:unknown", "task:first~expired", "workflow_run:gone"));
        lookups = 0;
        assertThat(site.visibleTitles(BOB, keys)).containsExactlyInAnyOrderEntriesOf(titles).hasSize(8);
        assertThat(lookups).isEqualTo(4);
        when(users.findById(BOB)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> site.visibleTitles(BOB, keys)).isInstanceOf(BusinessException.class);
        for (var ref : titles.keySet()) {
            assertThatThrownBy(() -> site.read(BOB, ref)).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void immutableReceiptsAreDistinctFromLocalFailuresUnsentWavesAndLateResults() {
        task("mixed", ALICE, START, 7);
        snapshot("mixed", 1, "h1", "h2", "h3", "h4");
        job("late", "mixed", "h1", 1, START);
        send("late", START);
        db.update("UPDATE job SET status=5,finished_at=? WHERE id='late'", START.plusSeconds(10));
        result("late", END, 2, 0);
        job("uncertain", "mixed", "h2", 1, START);
        send("uncertain", START);
        db.update("UPDATE job_send_attempt SET state='UNKNOWN' WHERE job_id='uncertain'");
        db.update("UPDATE job SET status=6 WHERE id='uncertain'");
        job("held", "mixed", "h3", 1, null);
        db.update("INSERT INTO ai_schedule_wave(job_id,occurrence_id,task_id,wave_no,released) VALUES('held','o','mixed',3,FALSE)");
        db.update("UPDATE job SET status=3,finished_at=? WHERE id='held'", START.plusSeconds(5));
        job("timeout", "mixed", "h4", 1, START);
        send("timeout", START);
        result("timeout", START.plusSeconds(11), 4, 124);
        db.update("UPDATE job SET status=4 WHERE id='timeout'");

        var task = safe(site.read(BOB, "task:mixed"));
        assertThat(task.path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(task.path("targetCount").asInt()).isEqualTo(4);
        assertThat(task.path("targets").findValuesAsText("jobRef"))
                .containsExactly("job:late", "job:uncertain", "job:held", "job:timeout");
        assertThat(task.at("/targets/0/status").asText()).isEqualTo("CANCELLED");
        assertThat(task.at("/targets/0/receiptStatus").asText()).isEqualTo("SUCCEEDED");
        assertThat(task.at("/targets/0/receiptAt").asText()).isEqualTo("2026-12-14T16:00:00Z");
        assertThat(task.at("/targets/1/sendStatus").asText()).isEqualTo("UNKNOWN");
        assertThat(task.at("/targets/1/receiptStatus").asText()).isEqualTo("UNCONFIRMED");
        assertThat(task.at("/targets/2/wave").asInt()).isEqualTo(3);
        assertThat(task.at("/targets/2/waveReleased").asBoolean(true)).isFalse();
        assertThat(task.at("/targets/2/sendStatus").asText()).isEqualTo("NOT_RECORDED");
        assertThat(task.at("/targets/3/receiptStatus").asText()).isEqualTo("TIMEOUT");
        assertThat(task.at("/missing/receipts").asText()).isEqualTo("RESULT_UNCONFIRMED");
        var counts = search("JOB", Map.of("limit", 1)).path("counts");
        assertThat(counts.path("total").asLong()).isEqualTo(3);
        assertThat(counts.path("sendAttemptsAsOf").asLong()).isEqualTo(3);
        assertThat(counts.path("receiptsAsOf").asLong()).isEqualTo(2);
        assertThat(counts.path("successfulReceiptsAsOf").asLong()).isOne();
        var unknown = search("JOB", Map.of("status", "UNKNOWN"));
        assertThat(unknown.at("/items/0/ref").asText()).isEqualTo("job:uncertain");
        assertThat(unknown.at("/counts/receiptsAsOf").asLong()).isZero();
        assertThat(safe(site.read(BOB, "job:held")).at("/missing/startedAt").asText()).isEqualTo("START_NOT_RECORDED");
        assertThat(safe(site.read(BOB, "job:late")).path("receiptExitCode").asInt(-1)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM job_send_attempt", Integer.class)).isEqualTo(3);
    }

    @Test
    void decisionsDoNotExposePersonalHandlesOrConferExecutionAndWorkflowLinksRequireTheExactAttempt() {
        cohort("one", START, ALICE, 1);
        task("pending_private", ALICE, START, 6);
        snapshot("pending_private", 1, "h1");
        confirmation("pending_private", null, ALICE, START.plusSeconds(1));
        db.update("""
                INSERT INTO audit_log(user_id,action,resource_type,resource_id,result,detail)
                VALUES(801,'DISPATCH_CONFIRMATION_AUTO_APPROVE','task','intent_one','success','PRIVATE_MATERIAL')
                """);
        db.update("""
                INSERT INTO workflow_approval(id,run_id,node_key,node_type,title,status,decided_by,decided_at,
                    created_at,detail_json,decision_comment,risk_matches)
                VALUES(501,'r_one','private_key_one','script-exec','PRIVATE_MATERIAL','approved',801,?,?,
                    'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL'),
                    (502,'r_one','other','approval','PRIVATE_MATERIAL','rejected',802,?,?,
                    'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL')
                """, START.plusMinutes(1), START, START.plusMinutes(2), START);
        db.update("UPDATE workflow_node_run SET approval_id=501 WHERE id='n_one'");
        db.update("""
                INSERT INTO workflow_dispatch_approval_binding VALUES
                (501,'shell','n_one',2,801,'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',60,?,'t_one')
                """, START.plusSeconds(5));
        db.update("""
                INSERT INTO workflow_recovery_member(run_id,claim_round,node_run_id,node_key,attempt,claim_state)
                VALUES('r_one',3,'n_one','private_key_one',2,'SUCCEEDED')
                """);

        var pending = search("APPROVAL", Map.of("status", "PENDING")).at("/items/0");
        assertThat(pending.path("ref").asText()).matches("approval:[a-f0-9]{64}");
        assertThat(pending.path("submittedBy").asLong()).isEqualTo(ALICE);
        assertThat(pending.has("operatedBy")).isFalse();
        assertThat(safe(site.read(BOB, pending.path("ref").asText())).has("taskRef")).isFalse();
        assertThat(search("APPROVAL", Map.of("operatorFilter", "SPECIFIC", "operatorId", ALICE,
                "status", "PENDING")).at("/counts/total").asLong()).isZero();
        assertThat(search("APPROVAL", Map.of("operatorFilter", "ME")).at("/items/0/status").asText()).isEqualTo("REJECTED");
        assertThat(search("TASK", Map.of()).at("/counts/total").asLong()).isOne();
        assertThatThrownBy(() -> site.read(BOB, "task:pending_private")).isInstanceOf(BusinessException.class);
        assertThat(site.visibleTitles(BOB, Set.of("task:pending_private", "task:intent_one", "approval:grant_intent_one"))).isEmpty();
        var approvals = search("APPROVAL", Map.of("host", "h1", "generation", 1, "status", "APPROVED"));
        assertThat(approvals.path("items").findValuesAsText("approvalKind")).containsExactlyInAnyOrder("DISPATCH", "WORKFLOW");
        for (var row : approvals.path("items")) {
            var detail = safe(site.read(BOB, row.path("ref").asText()));
            assertThat(detail.path("taskRef").asText()).isEqualTo("task:t_one");
            if ("DISPATCH".equals(detail.path("approvalKind").asText())) {
                assertThat(detail.path("decisionSource").asText()).isEqualTo("AUTOMATIC");
            } else {
                assertThat(detail.path("workflowRunRef").asText()).isEqualTo("workflow_run:r_one");
            }
        }
        var run = safe(site.read(BOB, "workflow_run:r_one"));
        assertThat(run.at("/nodes/0/nodeType").asText()).isEqualTo("SCRIPT_EXEC");
        assertThat(run.at("/nodes/0/taskRef").asText()).isEqualTo("task:t_one");
        assertThat(run.at("/nodes/0/attempt").asInt()).isEqualTo(2);
        assertThat(run.at("/nodes/0/recoveryStatus").asText()).isEqualTo("SUCCEEDED");
        assertThat(run.at("/nodes/0/approvalStatus").asText()).isEqualTo("APPROVED");
        assertThat(safe(site.read(BOB, "task:t_one")).path("workflowVersion").asInt()).isEqualTo(3);
        db.update("UPDATE workflow_dispatch_approval_binding SET dispatch_attempt=1 WHERE approval_id=501");
        assertThat(search("APPROVAL", Map.of("host", "h1", "status", "APPROVED")).at("/counts/total").asLong()).isOne();
        assertThat(safe(site.read(BOB, "workflow_run:r_one")).at("/missing/nodeApproval").asText())
                .isEqualTo("APPROVAL_UNAVAILABLE");
        assertThat(db.queryForObject("SELECT status FROM dispatch_confirmation WHERE pending_task_id='pending_private'",
                String.class)).isEqualTo("pending");
    }

    @Test
    void legacyAndDamagedEvidenceNeverBorrowCurrentIdentityOrUnrelatedProvenance() {
        cohort("one", START, ALICE, 1);
        db.update("UPDATE workflow_run_provenance SET version_id=99 WHERE run_id='r_one'");
        db.update("UPDATE workflow_node_run SET approval_id=999 WHERE id='n_one'");
        var run = safe(site.read(BOB, "workflow_run:r_one"));
        assertThat(run.path("coverage").asText()).isEqualTo("PARTIAL");
        assertThat(run.path("taskCount").isNull()).isTrue();
        assertThat(run.at("/nodes/0").has("taskRef")).isFalse();
        assertThat(run.at("/missing/nodeApproval").asText()).isEqualTo("APPROVAL_UNAVAILABLE");
        assertThat(run.at("/missing/provenance").asText()).isEqualTo("RUN_PROVENANCE_UNAVAILABLE");
        assertThat(search("WORKFLOW_RUN", Map.of("host", "h1")).at("/counts/total").asLong()).isZero();
        var task = safe(site.read(BOB, "task:t_one"));
        assertThat(task.has("workflowRunRef")).isFalse();
        assertThat(task.at("/missing/workflowRunRef").asText()).isEqualTo("RUN_PROVENANCE_UNAVAILABLE");

        task("old", BOB, START, 2);
        db.update("INSERT INTO task_target_snapshot VALUES('old',2,0)");
        db.update("INSERT INTO task_target_snapshot_item VALUES('old','h1',9)");
        db.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id='old'");
        db.update("INSERT INTO job(id,task_id,agent_id,status,output,started_at) VALUES('legacy','old','h1',2,'PRIVATE_MATERIAL',?)", START);
        var old = safe(site.read(BOB, "task:old"));
        assertThat(old.path("targetCount").isNull()).isTrue();
        assertThat(old.at("/missing/targets").asText()).isEqualTo("TARGET_SNAPSHOT_UNAVAILABLE");
        var legacy = safe(site.read(BOB, "job:legacy"));
        assertThat(legacy.path("receiptStatus").asText()).isEqualTo("UNCONFIRMED");
        assertThat(legacy.at("/missing/generation").asText()).isEqualTo("TARGET_GENERATION_NOT_RECORDED");
        assertThat(search("TASK", Map.of("host", "h1", "generation", 9)).at("/counts/total").asLong()).isZero();
        assertThat(search("JOB", Map.of("host", "h1", "generation", 9)).at("/counts/total").asLong()).isZero();
        confirmation("unbound", null, BOB, START);
        var ref = search("APPROVAL", Map.of("status", "PENDING")).at("/items/0/ref").asText();
        assertThat(safe(site.read(BOB, ref)).at("/missing/targets").asText()).isEqualTo("TARGET_SNAPSHOT_UNAVAILABLE");
    }

    @Test
    void boundedDetailsPrioritizeFailedAttemptsAndDiscloseTruncation() {
        cohort("one", START, ALICE, 1);
        task("many", ALICE, START, 1);
        String[] hosts = new String[21];
        for (int i = 0; i < hosts.length; i++) {
            hosts[i] = "h" + i;
            db.update("""
                    INSERT INTO workflow_node_run(id,run_id,node_key,node_type,status,started_at,error_message)
                    VALUES(?,'r_one',?,'transform',?,?,'PRIVATE_MATERIAL')
                    """, "node" + i, "private_key_" + i, i == 0 ? "failed" : "succeeded", START.plusSeconds(i));
        }
        snapshot("many", 1, hosts);
        var task = safe(site.read(BOB, "task:many"));
        assertThat(task.path("targets").size()).isEqualTo(20);
        assertThat(task.at("/missing/targets").asText()).isEqualTo("LIMIT_REACHED");
        assertThat(task.at("/missing/jobs").asText()).isEqualTo("JOB_NOT_RECORDED");
        var run = safe(site.read(BOB, "workflow_run:r_one"));
        assertThat(run.at("/nodes/0/status").asText()).isEqualTo("FAILED");
        assertThat(run.path("nodes").size()).isEqualTo(20);
        assertThat(run.at("/missing/nodes").asText()).isEqualTo("LIMIT_REACHED");
    }

    @Test
    void unsupportedRestrictionsFailBeforeReturningAnyCohort() {
        for (var domain : DOMAINS.keySet()) {
            for (var invalid : List.<Map<String, Object>>of(Map.of("basis", "CURRENT"), Map.of("basis", "ACTIVITY_IN_PERIOD"),
                    Map.of("planId", 1), Map.of("probeId", 1), Map.of("generation", 1), Map.of("status", "NOT_A_STATUS"),
                    Map.of("groupBy", "INVESTIGATION_STATUS"), Map.of("operatorFilter", "SPECIFIC"))) {
                assertThatThrownBy(() -> search(domain, invalid)).isInstanceOf(BusinessException.class);
            }
            String ref = domain.toLowerCase(Locale.ROOT) + ":missing";
            assertThatThrownBy(() -> site.read(BOB, ref)).isInstanceOf(BusinessException.class);
        }
    }

    private JsonNode search(String domain, Map<String, Object> criteria) {
        var query = new LinkedHashMap<>(criteria);
        query.put("domain", domain);
        return safe(site.search(BOB, query, ZONE));
    }

    private JsonNode safe(Object value) {
        JsonNode tree = json.valueToTree(value);
        assertThat(tree.toString()).doesNotContain("PRIVATE_MATERIAL", "private_key_", "grant_", "intent_",
                "pending_private", "final_script", "result_output", "connection_id", "authorization", DIGEST);
        return tree;
    }

    private void cohort(String suffix, LocalDateTime start, long actor, int generation) {
        String task = "t_" + suffix;
        String job = "j_" + suffix;
        String run = "r_" + suffix;
        task(task, actor, start, 2);
        snapshot(task, generation, "h1");
        job(job, task, "h1", generation, start);
        send(job, start);
        result(job, start.plusSeconds(5), 2, 0);
        db.update("UPDATE job SET status=2 WHERE id=?", job);
        String intent = "intent_" + suffix;
        task(intent, actor, start, 0);
        snapshot(intent, generation, "h1");
        confirmation(intent, task, actor, start);
        db.update("""
                INSERT INTO workflow_run(id,workflow_id,version_id,version_no,trigger_type,status,started_by,started_at,
                    input_json,output_json,variables_json,error_message,idempotency_key)
                VALUES(?,42,84,3,'manual','succeeded',?,?,'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',?)
                """, run, actor, start, "PRIVATE_MATERIAL" + suffix);
        db.update("INSERT INTO workflow_run_provenance VALUES(?,84,?,'HOST',1,1)", run, DIGEST);
        db.update("INSERT INTO workflow_run_provenance_task VALUES(?,?)", run, task);
        db.update("""
                INSERT INTO workflow_node_run(id,run_id,node_key,node_type,status,attempt,task_id,started_at,
                    input_json,output_json,raw_params,agent_versions,warning_message)
                VALUES(?,?,?,'script-exec','succeeded',2,?,?,'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',
                    'PRIVATE_MATERIAL','PRIVATE_MATERIAL')
                """, "n_" + suffix, run, "private_key_" + suffix, task, start);
    }

    private void task(String id, long actor, LocalDateTime start, int status) {
        db.update("""
                INSERT INTO task(id,name,created_by,source,started_at,status,timeout_seconds,script_content,target_agent_ids,provenance_json)
                VALUES(?,'PRIVATE_MATERIAL',?,'manual',?,?,60,'PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL')
                """, id, actor, start, status);
    }

    private void snapshot(String task, int generation, String... hosts) {
        db.update("INSERT INTO task_target_snapshot VALUES(?,?,0)", task, hosts.length);
        for (String host : hosts) db.update("INSERT INTO task_target_snapshot_item VALUES(?,?,?)", task, host, generation);
        db.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id=?", task);
    }

    private void job(String id, String task, String host, int generation, LocalDateTime start) {
        db.update("""
                INSERT INTO job(id,task_id,agent_id,status,target_generation,bound_required,started_at,output,result_payload)
                VALUES(?,?,?,0,?,TRUE,?,'PRIVATE_MATERIAL','PRIVATE_MATERIAL')
                """, id, task, host, generation, start);
    }

    private void send(String job, LocalDateTime start) {
        db.update("""
                INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                    state,started_at,lease_until)
                SELECT id,?,task_id,agent_id,target_generation,'PRIVATE_MATERIAL','BOUND','SEND_STARTED',?,?
                  FROM job WHERE id=?
                """, "PRIVATE_MATERIAL" + job, start, start.plusMinutes(1), job);
        db.update("UPDATE job SET status=1 WHERE id=?", job);
    }

    private void result(String job, LocalDateTime at, int status, int exit) {
        db.update("""
                UPDATE job_send_attempt SET state='RESULT',finished_at=?,result_status=?,result_exit_code=?,
                    result_output='PRIVATE_MATERIAL',result_payload='PRIVATE_MATERIAL' WHERE job_id=?
                """, at, status, exit, job);
    }

    private void confirmation(String intent, String executed, long actor, LocalDateTime start) {
        db.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,
                    expires_at,decided_by,decided_at,consumed_at,dispatched_task_id)
                VALUES(?,?,?,'PRIVATE_MATERIAL','manual','shell','PRIVATE_MATERIAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',
                    60,'PRIVATE_MATERIAL','HIGH',?,?,?,?,?,?,?)
                """, "grant_" + intent, intent, actor, executed == null ? "pending" : "approved", start, start.plusMinutes(10),
                executed == null ? null : actor, executed == null ? null : start, executed == null ? null : start, executed);
    }
}
