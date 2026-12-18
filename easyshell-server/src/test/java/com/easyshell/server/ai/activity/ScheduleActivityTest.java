package com.easyshell.server.ai.activity;

import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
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
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScheduleActivityTest {
    private static final Long OWNER = 801L;
    private static final Long VIEWER = 802L;
    private static final Instant FROM = Instant.parse("2026-11-01T04:00:00Z");
    private static final Instant TO = Instant.parse("2026-11-02T05:00:00Z");
    private static final Instant LAST = TO.minusNanos(1_000);
    private static final String RUN = "SCHEDULE_OCCURRENCE";
    private static final String REPORT = "INSPECT_REPORT";
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private SiteRecords site;
    private int titleQueries;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source) {
            @Override public void query(PreparedStatementCreator statement, RowCallbackHandler handler) {
                titleQueries++;
                super.query(statement, handler);
            }
        };
        db.update("""
                INSERT INTO sys_user(id,username,password,role,status)
                VALUES(801,'owner','PRIVATE_MARK','viewer',1),(802,'viewer','PRIVATE_MARK','viewer',1)
                """);
        var users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            var user = new User();
            user.setId(id);
            user.setStatus(db.queryForObject("SELECT status FROM sys_user WHERE id=?", Integer.class, id));
            return Optional.of(user);
        });
        site = new SiteRecords(new LiteUserAccess(users), new DataSourceTransactionManager(source),
                List.of(new ScheduleReader(db), new ScheduleOccurrenceReader(db), new InspectReportReader(db)),
                Clock.fixed(TO.plusSeconds(3600), ZoneOffset.UTC), "America/New_York");
    }

    @AfterEach
    void close() { db.execute("SHUTDOWN"); }

    @Test
    void sharedSearchDetailAndBatchTitlesUseOnlyTheSamePublicProjection() {
        definitions();
        occurrence("one", 41, "FAILED", FROM, "PRIVATE_MARK", null);
        occurrence("two", 42, "PARTIAL", LAST, null, "PRIVATE_MARK");
        report(71, 41, FROM, "partial");
        report(72, 42, LAST, "PRIVATE_MARK");
        var api = new ActivityController(site);
        var viewer = new ActiveUser(VIEWER, "viewer");
        var expected = new LinkedHashMap<String, String>();
        assertThat(site.domains(VIEWER)).extracting(SiteRecordReader.Domain::domain)
                .containsExactly(REPORT, "SCHEDULE", RUN);
        for (String domain : List.of("SCHEDULE", RUN, REPORT)) {
            var query = criteria(domain, Map.of());
            var chat = site.search(OWNER, query, null);
            var page = api.search(query, viewer).getData();
            assertThat(page.get("items")).isEqualTo(chat.get("items"));
            assertThat(page.get("counts")).isEqualTo(chat.get("counts"));
            assertThat(tree(page).at("/counts/total").asInt()).isEqualTo(2);
            var projections = site.projections(VIEWER, domain, Set.copyOf(tree(page).path("items").findValuesAsText("ref")));
            for (var item : tree(page).path("items")) {
                String ref = item.path("ref").asText();
                assertThat(tree(projections.get(ref))).isEqualTo(item);
                expected.put(ref, item.path("title").asText());
                var detail = api.read(ref, viewer).getData();
                assertThat(detail).isEqualTo(site.read(OWNER, ref));
                assertThat(tree(detail).path("status")).isEqualTo(item.path("status"));
                assertThat(tree(detail).path("title")).isEqualTo(item.path("title"));
            }
        }
        assertThat(expected).hasSize(6);
        var refs = new HashSet<>(expected.keySet());
        refs.addAll(Set.of("schedule:99", "schedule_occurrence:no-such-run", "inspect_report:99",
                "schedule:041", "schedule_occurrence:one~expired"));
        titleQueries = 0;
        assertThat(site.visibleTitles(VIEWER, refs)).isEqualTo(expected);
        assertThat(titleQueries).isEqualTo(3);
        db.update("UPDATE sys_user SET status=0 WHERE id=802");
        assertThatThrownBy(() -> site.visibleTitles(VIEWER, refs)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.read(VIEWER, "inspect_report:71")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> search(RUN, Map.of())).isInstanceOf(BusinessException.class);
    }

    @Test
    void currentDefinitionsReportPauseAndRealScriptCursorWithoutAttributingChangesToTheOwner() {
        definitions();
        var page = search("SCHEDULE", Map.of("status", "PAUSED"));
        assertThat(page.path("periodKind").asText()).isEqualTo("CURRENT");
        assertThat(page.has("from") || page.has("toExclusive")).isFalse();
        assertThat(page.path("items").findValuesAsText("ref")).containsExactly("schedule:42");
        var paused = site.read(VIEWER, "schedule:42");
        assertThat(paused).containsEntry("createdBy", OWNER).containsEntry("status", "PAUSED")
                .containsEntry("creatorReviewRequired", true).doesNotContainKeys("operatedBy", "nextRunAt", "startedAt");
        assertThat(site.read(VIEWER, "schedule:41")).containsEntry("nextRunAt", TO.plusSeconds(7200).toString())
                .containsEntry("lastRunAt", LAST.toString()).containsEntry("taskType", "INSPECT");
        assertThat(search("SCHEDULE", Map.of("planId", 41, "status", "PAUSED")).at("/counts/total").asInt()).isZero();
    }

    @Test
    void occurrenceCohortUsesJournalClockWhilePlannedTimesFollowTheDomainClock() {
        occurrence("before", 41, "SKIPPED", FROM.minusNanos(1_000), null, "MISSED_SLOT");
        occurrence("missed", 41, "SKIPPED", FROM, null, "MISSED_SLOT");
        occurrence("busy", 41, "FAILED", FROM.plusSeconds(1), "SCHEDULE_TARGET_BUSY", null);
        occurrence("full", 41, "FAILED", FROM.plusSeconds(2), "SCHEDULE_CAPACITY_EXHAUSTED", null);
        occurrence("other", 41, "FAILED", FROM.plusSeconds(3), "SCHEDULE_TARGET_BUSY PRIVATE_MARK", null);
        occurrence("partial", 42, "PARTIAL", LAST, null, null);
        occurrence("after", 41, "SKIPPED", TO, null, "MISSED_SLOT");
        var page = search(RUN, Map.of("limit", 1));
        assertThat(page.path("from").asText()).isEqualTo(FROM.toString());
        assertThat(page.path("toExclusive").asText()).isEqualTo(TO.toString());
        assertThat(page.at("/counts/total").asInt()).isEqualTo(5);
        for (String metric : List.of("missedSlots", "targetBusy", "capacityExhausted", "partial")) {
            assertThat(page.at("/counts/" + metric).asInt()).as(metric).isOne();
        }
        assertThat(page.at("/items/0/startedAt").asText()).isEqualTo(LAST.toString());
        assertThat(page.at("/items/0/scheduledFor").asText()).isEqualTo(FROM.plusNanos(123456000).toString());
        var next = search(RUN, Map.of("limit", 1, "cursor", page.path("nextCursor").asText()));
        assertThat(next.at("/items/0/ref").asText()).isEqualTo("schedule_occurrence:other");
        var original = new AiScheduleOccurrenceService(db).list(41, 10).stream()
                .filter(row -> "missed".equals(row.id())).findFirst().orElseThrow();
        var missed = search(RUN, Map.of("status", "MISSED_SLOT", "planId", 41));
        assertThat(missed.at("/counts/total").asInt()).isOne();
        assertThat(missed.at("/items/0/startedAt").asText()).isEqualTo(original.createdAt());
        assertThat(missed.at("/items/0/scheduledFor").asText()).isEqualTo(original.scheduledFor())
                .isEqualTo(FROM.minusSeconds(60).toString());
        assertThat(missed.at("/items/0/state").asText()).isEqualTo("SKIPPED");
        assertThat(search(RUN, Map.of("status", "SCHEDULE_TARGET_BUSY")).path("items").findValuesAsText("ref"))
                .containsExactly("schedule_occurrence:busy");
        assertThat(search(RUN, Map.of("status", "FAILED")).path("items").findValuesAsText("ref"))
                .containsExactly("schedule_occurrence:other");
    }

    @Test
    void exactFrozenTargetsAndExecutionAccountSurviveReinstallWithNoJoinFanout() {
        definitions();
        execution();
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES ('node-a',8,1)");
        for (String domain : List.of(RUN, REPORT)) {
            var match = search(domain, Map.of("host", "node-a", "generation", 7, "operatorFilter", "SPECIFIC",
                    "operatorId", OWNER, "planId", 41));
            assertThat(match.at("/counts/total").asInt()).isOne();
            assertThat(match.at("/items/0/operatedBy").asLong()).isEqualTo(OWNER);
            assertThat(search(domain, Map.of("host", "node-a")).at("/counts/total").asInt()).isOne();
            for (var filter : List.<Map<String, Object>>of(Map.of("host", "node-a", "generation", 8),
                    Map.of("host", "node-a", "generation", 3), Map.of("host", "NODE-A"), Map.of("planId", 42),
                    Map.of("operatorFilter", "ME"))) {
                assertThat(search(domain, filter).at("/counts/total").asInt(-1)).isZero();
            }
        }
        var detail = tree(site.read(VIEWER, "schedule_occurrence:dispatch"));
        assertThat(detail.path("triggerKind").asText()).isEqualTo("MANUAL");
        assertThat(detail.path("reportRef").asText()).isEqualTo("inspect_report:71");
        assertThat(detail.path("waves").size()).isEqualTo(2);
        assertThat(detail.at("/waves/0/generation").asInt()).isEqualTo(7);
        assertThat(detail.at("/waves/0/receiptAt").asText()).isEqualTo(FROM.plusSeconds(5).toString());
        assertThat(detail.at("/waves/0/deadline").asText()).isEqualTo(FROM.plusSeconds(30).toString());
        assertThat(detail.at("/waves/0/receiptStatus").asText()).isEqualTo("SUCCEEDED");
        assertThat(detail.at("/waves/1/released").asBoolean(true)).isFalse();
        assertThat(detail.at("/waves/1/sendStatus").asText()).isEqualTo("NOT_RECORDED");
        assertThat(detail.at("/waves/1/receiptStatus").asText()).isEqualTo("UNCONFIRMED");
        assertThat(detail.at("/currentReservations/globalSlots").asInt()).isOne();
        assertThat(detail.at("/currentReservations/hosts").asInt()).isEqualTo(2);
        assertThat(detail.at("/currentReservations/total").asInt()).isEqualTo(4);
        var report = tree(site.read(VIEWER, "inspect_report:71"));
        assertThat(report.path("status").asText()).isEqualTo("PARTIAL");
        assertThat(report.path("postprocessStatus").asText()).isEqualTo("COMPLETED_NOTIFICATION_PARTIAL");
        db.update("UPDATE ai_inspect_report SET postprocess_state='decision_unknown' WHERE id=71");
        assertThat(site.read(VIEWER, "inspect_report:71")).containsEntry("postprocessStatus", "DECISION_UNKNOWN");
        assertThat(report.path("outcomes").size()).isEqualTo(2);
        assertThat(report.at("/outcomes/0/receiptStatus").asText()).isEqualTo("SUCCEEDED");
        assertThat(report.at("/missing/receipts").asText()).isEqualTo("RESULT_UNCONFIRMED");
        db.update("DELETE FROM ai_schedule_reservation WHERE occurrence_id='dispatch'");
        assertThat(tree(site.read(VIEWER, "schedule_occurrence:dispatch")).at("/currentReservations/total").asInt(-1))
                .isZero();
        db.update("UPDATE ai_inspect_report SET created_by=802 WHERE id=71");
        assertThat(site.read(VIEWER, "inspect_report:71")).containsEntry("coverage", "PARTIAL")
                .doesNotContainKeys("operatedBy", "outcomes");
        assertThat(search(REPORT, Map.of("host", "node-a", "generation", 7)).at("/counts/total").asInt(-1)).isZero();
    }

    @Test
    void overlapDoesNotInheritTheEarlierScansTargetsOrActor() {
        occurrence("scan", 42, "PARTIAL", FROM, "PRIVATE_MARK", null);
        occurrence("overlap", 42, "SKIPPED_OVERLAP", LAST, null, "PRIVATE_MARK");
        db.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,submission_key_digest,
                  request_digest,status,request_snapshot_json,scheduled_task_id,occurrence_id)
                VALUES(91,'SCHEDULED',801,'PRIVATE_MARK',?,?,'PARTIAL','PRIVATE_MARK',42,'scan')
                """, "a".repeat(64), "b".repeat(64));
        db.update("INSERT INTO host_security_scan_target(scan_id,agent_id,generation) VALUES(91,'node-a',2)");
        db.update("UPDATE ai_schedule_occurrence SET scan_id=91");
        var page = search(RUN, Map.of("host", "node-a", "generation", 2));
        assertThat(page.path("items").findValuesAsText("ref")).containsExactly("schedule_occurrence:scan");
        assertThat(page.at("/items/0/scanRef").asText()).isEqualTo("security_scan:91");
        assertThat(page.at("/items/0/operatedBy").asLong()).isEqualTo(OWNER);
        assertThat(search(RUN, Map.of("host", "node-a", "generation", 3)).at("/counts/total").asInt(-1)).isZero();
        assertThat(site.read(VIEWER, "schedule_occurrence:overlap")).containsEntry("status", "SKIPPED_OVERLAP")
                .doesNotContainKeys("scanRef", "operatedBy", "waves");
        assertThat(search(RUN, Map.of()).at("/counts/skippedOverlap").asInt()).isOne();
    }

    @Test
    void missingBindingsAndUnknownOutcomesAreExplicitAndNeverBorrowCurrentValues() {
        definitions();
        report(71, 41, FROM, "partial");
        report(72, 41, LAST, "PRIVATE_MARK");
        report(73, 41, TO, "partial");
        report(74, 41, FROM.minusNanos(1_000), "partial");
        db.update("INSERT INTO ai_inspect_report(id) VALUES(75)");
        db.update("""
                INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,report_id,created_at)
                VALUES('legacy',41,'slot:PRIVATE_MARK','UNKNOWN',72,?)
                """, StorageTime.encode(FROM));
        assertThat(search(REPORT, Map.of("status", "PARTIAL")).path("items").findValuesAsText("ref"))
                .containsExactly("inspect_report:71");
        assertThat(search(REPORT, Map.of()).at("/missing/startedAt").asText()).isEqualTo("CREATION_TIME_NOT_RECORDED");
        assertThat(search(REPORT, Map.of("planId", 41)).path("coverage").asText()).isEqualTo("COMPLETE");
        var report = tree(site.read(VIEWER, "inspect_report:72"));
        assertThat(report.path("coverage").asText()).isEqualTo("PARTIAL");
        assertThat(report.path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(report.path("postprocessStatus").asText()).isEqualTo("UNKNOWN");
        assertThat(report.path("targetCount").isNull()).isTrue();
        assertThat(report.at("/missing/outcomes").asText()).isEqualTo("EXECUTION_BINDING_NOT_RECORDED");
        assertThat(tree(site.read(VIEWER, "inspect_report:75")).at("/missing/startedAt").asText())
                .isEqualTo("CREATION_TIME_NOT_RECORDED");
        var run = tree(site.read(VIEWER, "schedule_occurrence:legacy"));
        assertThat(run.at("/missing/scheduledFor").asText()).isEqualTo("PLANNED_TIME_NOT_RECORDED");
        assertThat(run.has("operatedBy")).isFalse();
        assertThat(run.has("waves")).isFalse();
        assertThatThrownBy(() -> site.read(VIEWER, "schedule_occurrence:missing")).isInstanceOf(BusinessException.class);
    }

    @Test
    void oversizedWaveEvidenceIsMarkedIncompleteAndCountsRemainByOccurrence() {
        occurrence("large", 41, "SENT", FROM, null, null);
        db.update("UPDATE ai_schedule_occurrence SET task_id='big'");
        for (int i = 0; i < 51; i++) {
            db.update("INSERT INTO ai_schedule_wave(job_id,occurrence_id,task_id,wave_no) VALUES(?,'large','big',?)",
                    "job-" + i, i);
        }
        var page = search(RUN, Map.of());
        assertThat(page.at("/counts/total").asInt()).isOne();
        assertThat(page.at("/items/0").has("waves")).isFalse();
        var detail = tree(site.read(VIEWER, "schedule_occurrence:large"));
        assertThat(detail.path("waves").size()).isEqualTo(50);
        assertThat(detail.at("/missing/waves").asText()).isEqualTo("DETAIL_LIMIT");
        assertThat(detail.path("coverage").asText()).isEqualTo("PARTIAL");
    }

    @Test
    void unsupportedCriteriaCannotBroadenAnyDomain() {
        for (String domain : List.of("SCHEDULE", RUN, REPORT)) {
            for (var filter : List.<Map<String, Object>>of(Map.of("probeId", 42), Map.of("groupBy", "INVESTIGATION_STATUS"),
                    Map.of("status", "partial"), Map.of("generation", 2), Map.of("status", "UNKNOWN OR 1=1"),
                    Map.of("basis", "ACTIVITY_IN_PERIOD"))) {
                assertThatThrownBy(() -> search(domain, filter)).isInstanceOf(BusinessException.class);
            }
        }
        for (var filter : List.<Map<String, Object>>of(Map.of("operatorFilter", "ME"), Map.of("host", "node-a"),
                Map.of("period", Map.of("kind", "YESTERDAY")), Map.of("basis", "STARTED_IN_PERIOD"))) {
            assertThatThrownBy(() -> search("SCHEDULE", filter)).isInstanceOf(BusinessException.class);
        }
    }

    private Map<String, Object> criteria(String domain, Map<String, Object> filters) {
        var query = new LinkedHashMap<String, Object>();
        query.put("domain", domain);
        if ("SCHEDULE".equals(domain)) query.put("basis", "CURRENT");
        query.putAll(filters);
        return query;
    }

    private JsonNode search(String domain, Map<String, Object> filters) {
        return tree(site.search(VIEWER, criteria(domain, filters), null));
    }

    private JsonNode tree(Map<String, Object> value) {
        JsonNode node = json.valueToTree(value);
        assertThat(node.toString()).doesNotContain("PRIVATE_MARK", "scriptOutput", "aiAnalysis", "slotKey",
                "resourceKey", "targetSummary", "definitionSnapshot", "targetSnapshotJson", "executionUserId");
        return node;
    }

    private void definitions() {
        db.update("""
                INSERT INTO ai_scheduled_task(id,name,enabled,created_by,execution_user_id,task_type,target_type,
                   target_ids,cron_expression,script_template,ai_prompt,script_due_epoch,last_run_at,next_run_at)
                VALUES(41,'PRIVATE_MARK',TRUE,801,801,'inspect','agent','PRIVATE_MARK','PRIVATE_MARK',
                    'PRIVATE_MARK','PRIVATE_MARK',?,?,?),
                  (42,'PRIVATE_MARK',FALSE,801,802,'SECURITY_SCAN','cluster','PRIVATE_MARK','PRIVATE_MARK',
                    'PRIVATE_MARK','PRIVATE_MARK',NULL,NULL,NULL)
                """, TO.plusSeconds(7200).getEpochSecond(), StorageTime.encode(LAST), StorageTime.encode(FROM));
    }

    private void occurrence(String id, int plan, String state, Instant recorded, String error, String skip) {
        db.update("""
                INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,created_at,planned_epoch,
                  scheduled_for,error,skip_reason,definition_snapshot_json,target_snapshot_json,run_id)
                VALUES(?,?,?,?,?,?,?,?,?,'PRIVATE_MARK','PRIVATE_MARK','PRIVATE_MARK')
                """, id, plan, (plan == 41 ? "cron:" : "security:") + "PRIVATE_MARK-" + id, state,
                StorageTime.encode(recorded), plan == 41 ? FROM.minusSeconds(60).getEpochSecond() : null,
                StorageTime.encode(FROM.plusNanos(123456000)), error, skip);
    }

    private void report(int id, int plan, Instant created, String status) {
        db.update("""
                INSERT INTO ai_inspect_report(id,scheduled_task_id,created_at,created_by,status,task_type,task_name,
                   target_summary,script_output,ai_analysis,postprocess_config_json,postprocess_state)
                VALUES(?,?,?,801,?,'PRIVATE_MARK','PRIVATE_MARK','PRIVATE_MARK','PRIVATE_MARK','PRIVATE_MARK',
                   'PRIVATE_MARK','PRIVATE_MARK')
                """, id, plan, StorageTime.encode(created), status);
    }

    private void execution() {
        occurrence("dispatch", 41, "SENT", FROM, null, null);
        report(71, 41, FROM, "partial");
        db.update("""
                INSERT INTO task(id,name,source,status,timeout_seconds,total_count,created_by,script_content)
                VALUES('exec','PRIVATE_MARK','scheduled',1,60,2,801,'PRIVATE_MARK')
                """);
        db.update("INSERT INTO task_target_snapshot VALUES('exec',2,0)");
        db.update("INSERT INTO task_target_snapshot_item VALUES('exec','node-a',7),('exec','node-b',3)");
        db.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id='exec'");
        db.update("INSERT INTO ai_inspect_report_task_binding(report_id,task_id) VALUES(71,'exec')");
        db.update("UPDATE ai_inspect_report SET execution_task_id='exec',postprocess_state='completed_notification_partial'");
        db.update("UPDATE ai_schedule_occurrence SET slot_key='manual:PRIVATE_MARK',task_id='exec',report_id=71");
        db.update("""
                INSERT INTO job(id,task_id,agent_id,target_generation,status,output)
                VALUES('canary','exec','node-a',7,0,'PRIVATE_MARK'),('held','exec','node-b',3,0,'PRIVATE_MARK')
                """);
        db.update("""
                INSERT INTO ai_schedule_wave(job_id,occurrence_id,task_id,wave_no,released,deadline)
                VALUES('canary','dispatch','exec',0,TRUE,?),('held','dispatch','exec',1,FALSE,NULL),
                      ('unrelated','dispatch','other',2,TRUE,NULL)
                """, StorageTime.encode(FROM.plusSeconds(30)));
        db.update("""
                INSERT INTO ai_schedule_reservation(resource_key,occurrence_id)
                VALUES('global:1','dispatch'),('host:PRIVATE_MARK','dispatch'),('host:node-b','dispatch'),
                      ('tag:PRIVATE_MARK','dispatch'),('global:2','other')
                """);
        db.update("""
                INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                    state,started_at,lease_until)
                VALUES('canary','PRIVATE_MARK','exec','node-a',7,'PRIVATE_MARK','BOUND','SEND_STARTED',?,?)
                """, StorageTime.encode(FROM), StorageTime.encode(FROM.plusSeconds(60)));
        db.update("""
                UPDATE job_send_attempt SET state='RESULT',finished_at=?,result_status=2,result_exit_code=0,
                  result_output='PRIVATE_MARK' WHERE job_id='canary'
                """, StorageTime.encode(FROM.plusSeconds(5)));
        db.update("UPDATE job SET status=2,exit_code=0 WHERE id='canary'");
    }
}
