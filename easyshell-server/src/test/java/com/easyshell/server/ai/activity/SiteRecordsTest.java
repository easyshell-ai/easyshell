package com.easyshell.server.ai.activity;

import com.easyshell.server.ai.security.SensitiveDataFilter;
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
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SiteRecordsTest {
    private static final String ZONE = "Asia/Shanghai";
    private static final Long BOB = 802L;
    private static final Long ALICE = 801L;
    private static final Instant NOW = Instant.parse("2026-12-15T01:00:00Z");
    private static final String SECRET = "PRIVATE_MATERIAL";
    private static final String SAMPLE = """
            {"probeId":92,"probeVersion":3,"kind":"HTTP","metric":"latency","value":730,"unit":"ms",
             "target":"https://PRIVATE_MATERIAL","comparator":"GT","threshold":550,"sourceKey":"PRIVATE_MATERIAL",
             "observedAt":"2026-12-14T09:00:00.123456+08:00","passive":{"members":["PRIVATE_MATERIAL"]}}
            """;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private Instant instant = NOW;
    private Runnable afterTotals;
    private int lookups;
    private JdbcTemplate db;
    private DataSourceTransactionManager manager;
    private SiteRecords site;
    private OpsHistoryQuery history;
    private LiteUserAccess access;
    private Clock clock;

    @BeforeEach
    void create() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source) {
            @Override
            public <T> List<T> query(PreparedStatementCreator psc, RowMapper<T> mapper) {
                var rows = super.query(psc, mapper);
                if (afterTotals != null) {
                    var action = afterTotals;
                    afterTotals = null;
                    action.run();
                }
                return rows;
            }

            @Override
            public void query(PreparedStatementCreator psc, org.springframework.jdbc.core.RowCallbackHandler handler) {
                lookups++;
                super.query(psc, handler);
            }
        };
        manager = new DataSourceTransactionManager(source);
        db.update("""
                INSERT INTO sys_user(id,username,password,role,status)
                VALUES(801,'alice','PRIVATE_MATERIAL','viewer',1),(802,'bob','PRIVATE_MATERIAL','viewer',1)
                """);
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('h1',1,1)");
        db.update("INSERT INTO agent(id,status,hostname,ip) VALUES('h1',1,'web-east','192.0.2.1')");
        db.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled)
                VALUES(41,801,1,'Gateway','PRIVATE_MATERIAL',TRUE)
                """);
        var users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(call -> {
            Long actor = call.getArgument(0);
            var status = db.queryForObject("SELECT status FROM sys_user WHERE id=?", Integer.class, actor);
            var user = new User();
            user.setId(actor);
            user.setStatus(status);
            return Optional.of(user);
        });
        access = new LiteUserAccess(users);
        clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> instant);
        var evidence = new OpsEvidence(db, new OpsMeasurements(db, json, new SensitiveDataFilter()));
        history = new OpsHistoryQuery(db, evidence);
        site = new SiteRecords(access, manager, List.of(history), clock, ZONE);
    }

    @AfterEach
    void shutdown() { db.execute("SHUTDOWN"); }

    @Test
    void yesterdayHasSevenRecoveriesFiveFailedStartsTwoInterruptionsAndNoRepairs() {
        for (int i = 1; i <= 7; i++) {
            incident(i, "2026-12-14T04:00:00Z", "2026-12-14T05:00:00Z");
            launch(i, i <= 5 ? "FAILED" : "INTERRUPTED");
        }
        var query = Map.<String, Object>of("domains", List.of("OPS_INCIDENT"), "basis", "STARTED_IN_PERIOD",
                "period", Map.of("kind", "YESTERDAY"), "operatorFilter", "ALL", "groupBy", "INVESTIGATION_STATUS",
                "zone", ZONE, "limit", 2);
        var api = new ActivityController(site);
        var page = tree(api.search(query, new ActiveUser(BOB, "bob")).getData());
        assertThat(page.path("asOf").asText()).isEqualTo(NOW.toString());
        assertThat(page.path("from").asText()).isEqualTo("2026-12-13T16:00:00Z");
        assertThat(page.path("toExclusive").asText()).isEqualTo("2026-12-14T16:00:00Z");
        assertThat(page.path("scope").asText()).isEqualTo("SITE");
        assertThat(page.path("coverage").asText()).isEqualTo("COMPLETE");
        assertThat(page.path("items").size()).isEqualTo(2);
        assertThat(page.at("/items/0/ref").asText()).isEqualTo("ops:7");
        assertThat(page.at("/items/0/title").asText()).contains("Gateway", "web-east");
        assertThat(page.path("nextCursor").isTextual()).isTrue();
        count(page, "started", 7);
        count(page, "recoveredInPeriodAmongStarted", 7);
        count(page, "initialInvestigationFailedAsOf", 5);
        count(page, "initialInvestigationInterruptedAsOf", 2);
        count(page, "initialRunsAdmittedAsOf", 0);
        count(page, "linkedRepairAttemptsAsOf", 0);
        count(page, "verifiedIncidentsAsOf", 0);
        var item = tree(api.read("ops:1", new ActiveUser(BOB, "bob")).getData());
        assertThat(item.path("investigationStatus").asText()).isEqualTo("FAILED");
        assertThat(item.path("status").asText()).isEqualTo("RECOVERED");
        assertThat(item.path("planOwner").asText()).isEqualTo("alice");
        assertThat(item.path("repairAttempts").size()).isZero();
        assertThat(item.at("/trigger/observedAt").asText()).isEqualTo("2026-12-14T01:00:00.123456Z");
        assertThat(item.toString()).doesNotContain(SECRET, "session", "192.0.2.1");
        instant = NOW.plus(Duration.ofDays(1));
        var empty = tree(site.search(BOB, query, "UTC"));
        count(empty, "started", 0);
        assertThat(empty.path("items").isEmpty()).isTrue();
        assertThat(empty.path("coverage").asText()).isEqualTo("COMPLETE");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_session", Long.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM task", Long.class)).isZero();
    }

    @Test
    void attemptStatesAreIndependentOfReceiptsAndVerificationDates() {
        incident(1, "2026-12-11T16:00:00Z", "2026-12-12T04:03:00Z");
        int id = 0;
        for (String state : List.of("VERIFIED", "FAILED", "REJECTED", "NOT_VERIFIED", "UNKNOWN", "VERIFIED")) {
            attempt(1, ++id, state, "2026-12-12T04:00:00Z");
        }
        verified(1, "2026-12-12T04:05:00Z");
        verified(6, "2026-12-13T03:00:00Z");
        db.update("""
                INSERT INTO ai_ops_repair_experience(origin_attempt_id,scope_kind,title,summary,created_at)
                VALUES (1,'GENERAL','PRIVATE_MATERIAL','PRIVATE_MATERIAL',?)
                """, at("2026-12-12T05:00:00Z"));
        var activity = search("ACTIVITY_IN_PERIOD", "2026-12-12");
        count(activity, "started", 1);
        count(activity, "repairAttemptsInPeriod", 6);
        count(activity, "attemptsCreatedInPeriodVerifiedAsOf", 2);
        for (var state : List.of("Failed", "Rejected", "NotVerified", "Unknown")) {
            count(activity, "attemptsCreatedInPeriod" + state + "AsOf", 1);
        }
        count(activity, "verifiedAttemptsAsOf", 2);
        count(activity, "verifiedIncidentsAsOf", 1);
        count(activity, "verificationsPassedInPeriod", 1);
        var later = search("ACTIVITY_IN_PERIOD", "2026-12-13");
        count(later, "started", 0);
        count(later, "repairAttemptsInPeriod", 0);
        count(later, "verificationsPassedInPeriod", 1);
        assertThat(later.at("/items/0/ref").asText()).isEqualTo("ops:1");
        var detail = tree(site.read(BOB, "ops:1"));
        assertThat(detail.path("repairAttempts").size()).isEqualTo(6);
        assertThat(detail.at("/repairAttempts/0/verifiedAt").asText()).isEqualTo("2026-12-12T04:05:00Z");
        assertThat(detail.toString()).doesNotContain(SECRET, "authorization", "intent", "checkedAt");
    }

    @Test
    void crossDayTimeEdgesAndUnknownRetirementsAreNotInferredFromUpdatedAt() {
        instant = Instant.parse("2026-12-16T04:00:00Z");
        incident(1, "2026-12-14T15:50:00Z", "2026-12-14T16:15:00Z");
        attempt(1, 1, "VERIFIED", "2026-12-14T16:10:00Z");
        verified(1, "2026-12-14T16:20:00Z");
        var tuesday = search("ACTIVITY_IN_PERIOD", "2026-12-15");
        count(tuesday, "started", 0);
        count(tuesday, "repairAttemptsInPeriod", 1);
        count(tuesday, "recoveredInPeriod", 1);
        count(tuesday, "verificationsPassedInPeriod", 1);
        count(search("AFFECTED_IN_PERIOD", "2026-12-14"), "openAtPeriodEnd", 1);
        count(search("AFFECTED_IN_PERIOD", "2026-12-15"), "crossDayAffected", 1);
        incident(2, "2026-12-14T13:00:00Z", "2026-12-14T16:00:00Z");
        incident(3, "2026-12-14T14:00:00Z", "2026-12-15T16:00:00Z");
        var edges = search("AFFECTED_IN_PERIOD", "2026-12-15");
        count(edges, "affectedInPeriod", 2);
        count(edges, "recoveredInPeriod", 2);
        count(edges, "openAtPeriodEnd", 1);
        assertThat(edges.at("/items").findValuesAsText("ref")).containsExactly("ops:1", "ops:3");
        incident(4, "2026-12-14T11:00:00Z", null);
        db.update("UPDATE ai_ops_incident SET status='RETIRED',updated_at=? WHERE id=4", at("2026-12-14T13:00:00Z"));
        var uncertain = search("AFFECTED_IN_PERIOD", "2026-12-15");
        assertThat(uncertain.path("coverage").asText()).isEqualTo("PARTIAL");
        assertThat(uncertain.at("/counts/openAtPeriodEnd").isNull()).isTrue();
        count(uncertain, "openAtPeriodEndAtLeast", 1);
        count(uncertain, "unknownOverlap", 1);
        count(uncertain, "affectedInPeriodAtLeast", 2);
        count(uncertain, "openAsOf", 0);
        count(uncertain, "recoveredInPeriod", 2);
        attempt(1, 2, "VERIFIED", "2026-12-14T15:58:00Z");
        db.update("UPDATE ai_ops_repair_attempt SET checked_at=? WHERE id=2", at("2026-12-14T16:50:00Z"));
        var partial = search("ACTIVITY_IN_PERIOD", "2026-12-15");
        assertThat(partial.at("/counts/verificationsPassedInPeriod").isNull()).isTrue();
        count(partial, "verificationsPassedInPeriodAtLeast", 1);
        db.update("UPDATE ai_ops_incident SET recovered_at=NULL WHERE id=1");
        var undated = search("STARTED_IN_PERIOD", "2026-12-14");
        assertThat(undated.at("/counts/recoveredInPeriodAmongStarted").isNull()).isTrue();
        assertThat(undated.at("/missing/recoveredInPeriodAmongStarted").asText()).isEqualTo("RECOVERY_TIME_NOT_RECORDED");
    }

    @Test
    void actualTaskDecisionAndSuccessfulReceiptDoNotProveVerification() {
        incident(1, "2026-12-13T12:00:00Z", null);
        attempt(1, 1, "VERIFYING", "2026-12-13T12:01:00Z");
        db.update("UPDATE ai_ops_repair_attempt SET dispatched_task_id='executed',pending_task_id='PRIVATE_MATERIAL'");
        var start = at("2026-12-14T01:00:00Z");
        db.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,
                    created_at,expires_at,decided_at,decided_by,dispatched_task_id)
                VALUES('PRIVATE_MATERIAL','PRIVATE_MATERIAL',801,'alice','ai_ops','shell','PRIVATE_MATERIAL','[]',
                    'PRIVATE_MATERIAL',60,'PRIVATE_MATERIAL','LOW','approved',?,?,?,801,'executed')
                """, start.minusMinutes(1), start.plusMinutes(20), start);
        db.update("""
                INSERT INTO task(id,name,status,timeout_seconds,source,created_by,started_at,script_content)
                VALUES('executed','PRIVATE_MATERIAL',2,30,'ai_ops',801,?,'PRIVATE_MATERIAL')
                """, start);
        db.update("INSERT INTO task_target_snapshot VALUES('executed',1,0)");
        db.update("INSERT INTO task_target_snapshot_item VALUES('executed','h1',1)");
        db.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id='executed'");
        db.update("""
                INSERT INTO job(id,task_id,agent_id,status,target_generation,bound_required,output)
                VALUES('job1','executed','h1',0,1,TRUE,'PRIVATE_MATERIAL')
                """);
        db.update("""
                INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                    state,started_at,lease_until)
                VALUES('job1','PRIVATE_MATERIAL','executed','h1',1,'PRIVATE_MATERIAL','BOUND','SEND_STARTED',?,?)
                """, start, start.plusMinutes(1));
        db.update("""
                UPDATE job_send_attempt SET state='RESULT',finished_at=?,result_status=2,result_exit_code=0,
                    result_output='PRIVATE_MATERIAL' WHERE job_id='job1'
                """, start.plusSeconds(5));
        db.update("UPDATE job SET status=2 WHERE id='job1'");
        var page = search("ACTIVITY_IN_PERIOD", "2026-12-14");
        for (var name : List.of("decisionsInPeriod", "tasksInPeriod", "sendAttemptsInPeriod", "receiptsInPeriod",
                "successfulReceiptsInPeriod")) count(page, name, 1);
        count(page, "repairAttemptsInPeriod", 0);
        count(page, "verificationsPassedInPeriod", 0);
        var detail = tree(site.read(BOB, "ops:1"));
        assertThat(detail.toString()).doesNotContain(SECRET, "authorization");
        assertThat(detail.at("/repairAttempts/0/receiptStatus").asText()).isEqualTo("SUCCEEDED");
        assertThat(detail.at("/repairAttempts/0/receiptAt").asText()).isEqualTo("2026-12-14T01:00:05Z");
        assertThat(detail.at("/repairAttempts/0/verificationStatus").asText()).isEqualTo("VERIFYING");
        assertThat(detail.at("/repairAttempts/0/approvedBy").asText()).isEqualTo("alice");
        assertThat(detail.at("/repairAttempts/0/operatedBy").asText()).isEqualTo("alice");
    }

    @Test
    void identityGenerationAndOriginalRelationshipsArePreservedAfterRetirement() {
        incident(1, "2026-12-14T04:00:00Z", "2026-12-14T04:02:00Z");
        incident(2, "2026-12-14T05:00:00Z", null);
        db.update("UPDATE ai_ops_incident SET previous_session_id='PRIVATE_MATERIAL1',status='RETIRED' WHERE id=2");
        db.update("UPDATE ai_ops_plan SET deleted=TRUE,enabled=FALSE");
        db.update("UPDATE host_identity SET generation=2");
        db.update("UPDATE agent SET hostname='new-system'");
        incident(3, "2026-12-14T07:00:00Z", null);
        db.update("UPDATE ai_ops_incident SET generation=2 WHERE id=3");
        for (int i = 1; i <= 3; i++) {
            db.update("""
                    INSERT INTO ai_ops_fault_signal(incident_id,rule_id,probe_id,probe_version,binding_version,latest_json)
                    VALUES(2,?,?,1,1,?)
                    """, i, i, SAMPLE);
        }
        var query = Map.<String, Object>of("host", "h1", "generation", 1);
        count(tree(site.search(BOB, query, ZONE)), "started", 2);
        count(tree(site.search(BOB, Map.of("operatorFilter", "ME"), ZONE)), "started", 0);
        count(tree(site.search(ALICE, Map.of("operatorFilter", "ME"), ZONE)), "started", 3);
        var detail = tree(site.read(BOB, "ops:2"));
        assertThat(detail.path("planStatusAsOf").asText()).isEqualTo("DELETED");
        assertThat(detail.path("investigationStatus").asText()).isEqualTo("NOT_RECORDED");
        assertThat(detail.at("/relatedIncidents/0/ref").asText()).isEqualTo("ops:1");
        assertThat(detail.at("/relatedIncidents/0/relation").asText()).isEqualTo("PREVIOUS");
        assertThat(detail.path("relatedSignals").size()).isEqualTo(3);
        assertThat(detail.toString()).doesNotContain("new-system", "ops:3", SECRET);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_ops_start", Long.class)).isZero();
    }

    @Test
    void oneSharedSummaryQueryOmitsUnknownInvalidAndContinuationIdsAndRechecksViewer() {
        for (int i = 1; i <= 50; i++) incident(i, "2026-12-14T01:00:00Z", null);
        var refs = IntStream.rangeClosed(1, 51).mapToObj(i -> "ops:" + i).collect(Collectors.toSet());
        refs.addAll(Set.of("ops:1~expired", "ops:01", "ops:9999999999999999999", "bad:1", "ops:2 OR 1=1"));
        var titles = site.visibleTitles(BOB, refs);
        assertThat(lookups).isOne();
        assertThat(titles).hasSize(50).containsEntry("ops:1", "Gateway · web-east #1")
                .doesNotContainKeys("ops:51", "ops:01", "ops:1~expired", "bad:1");
        assertThat(titles.toString()).doesNotContain(SECRET);
        assertThatThrownBy(() -> site.visibleTitles(BOB, IntStream.rangeClosed(0, SiteRecords.LABEL_BATCH_SIZE)
                .mapToObj(i -> "ops:" + i).collect(Collectors.toSet()))).isInstanceOf(BusinessException.class);
        db.update("UPDATE sys_user SET status=0 WHERE id=?", BOB);
        assertThatThrownBy(() -> site.visibleTitles(BOB, refs)).isInstanceOf(BusinessException.class);
    }

    @Test
    void searchReturnsResolvedReplayCriteriaWithoutEchoingAnAliasOrPersonalOperatorId() {
        var scoped = site.search(BOB, Map.of("host", "web-east", "operatorFilter", "SPECIFIC",
                "operatorId", ALICE, "planId", 41, "probeId", 92, "status", "RECOVERED"), ZONE);
        assertThat(scoped).containsEntry("periodKind", "YESTERDAY")
                .containsEntry("host", "h1").containsEntry("generation", 1L)
                .containsEntry("operatorFilter", "SPECIFIC").containsEntry("operatorId", ALICE)
                .containsEntry("planId", 41L).containsEntry("probeId", 92L)
                .containsEntry("statusFilter", "RECOVERED").doesNotContainKey("status");
        assertThat(scoped.toString()).doesNotContain("web-east", SECRET);
        assertThat(site.search(BOB, Map.of("operatorFilter", "ME"), ZONE))
                .containsEntry("operatorFilter", "ME").doesNotContainKeys("operatorId", "host", "generation");
        assertThat(site.search(BOB, Map.of("period", Map.of("kind", "LAST_24_HOURS")), ZONE))
                .containsEntry("periodKind", "LAST_24_HOURS").containsEntry("operatorFilter", "ALL");
    }

    @Test
    void ambiguousHostNamesDoNotWidenResultsOrRetargetAPage() {
        incident(1, "2026-12-14T01:00:00Z", null);
        incident(2, "2026-12-14T02:00:00Z", null);
        var query = new LinkedHashMap<String, Object>();
        query.put("host", "web-east");
        query.put("limit", 1);
        var first = site.search(BOB, query, ZONE);
        assertThat(first).containsEntry("host", "h1").containsEntry("generation", 1L);
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('h2',2,1)");
        db.update("INSERT INTO agent(id,status,hostname,ip) VALUES('h2',1,'web-east','192.0.2.2')");
        var ambiguous = tree(site.search(BOB, query, ZONE));
        assertThat(ambiguous.at("/missing/total").asText()).isEqualTo("AMBIGUOUS_HOST");
        assertThat(ambiguous.path("hostCandidates").findValuesAsText("id")).containsExactly("h1", "h2");
        assertThat(ambiguous.path("items").isEmpty()).isTrue();
        db.update("UPDATE agent SET hostname='renamed' WHERE id='h1'");
        query.put("cursor", first.get("nextCursor"));
        assertThatThrownBy(() -> site.search(BOB, query, ZONE)).isInstanceOf(BusinessException.class);
    }

    @Test
    void boundedAttemptsCanBeContinuedOnlyByTheSameViewerAndRecord() {
        incident(1, "2026-12-14T01:00:00Z", null);
        incident(2, "2026-12-14T02:00:00Z", null);
        for (int id = 1; id <= 13; id++) attempt(1, id, "REJECTED", "2026-12-14T03:00:00Z");
        var page = search("STARTED_IN_PERIOD", "2026-12-14");
        assertThat(page.at("/items/1/repairAttempts").asInt()).isEqualTo(13);
        count(page, "started", 2);
        var detail = tree(site.read(BOB, "ops:1"));
        String more = detail.path("nextRef").asText();
        assertThat(more).startsWith("ops:1~");
        assertThat(detail.path("repairAttempts").size()).isEqualTo(12);
        assertThatThrownBy(() -> site.read(ALICE, more)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.read(BOB, more.replace("ops:1", "ops:2"))).isInstanceOf(BusinessException.class);
        var last = tree(site.read(BOB, more));
        assertThat(last.path("ref").asText()).isEqualTo("ops:1");
        assertThat(last.path("repairAttempts").size()).isEqualTo(1);
        assertThat(last.at("/repairAttempts/0/id").asInt()).isEqualTo(13);
        assertThat(last.has("nextRef")).isFalse();
    }

    @Test
    void trustedSamplesExpireAndNewerFailuresOrReinstallPreventReusingOldSuccess() {
        incident(1, "2026-12-14T01:00:00Z", "2026-12-14T01:02:00Z");
        db.update("""
                INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by,version)
                VALUES(92,'monitor','HTTP','PRIVATE_MATERIAL',60,10,801,3)
                """);
        db.update("""
                INSERT INTO monitor_probe_run(id,probe_id,probe_version,status,started_at,finished_at,trusted)
                VALUES(55,92,3,'HEALTHY',?,?,TRUE)
                """, StorageTime.encode(NOW.minusSeconds(6)), StorageTime.encode(NOW.minusSeconds(5)));
        db.update("""
                INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit,value_text)
                VALUES(92,55,'latency',53,'ms','PRIVATE_MATERIAL')
                """);
        var fresh = tree(site.read(BOB, "ops:1"));
        assertThat(fresh.at("/currentSample/status").asText()).isEqualTo("FRESH");
        assertThat(fresh.at("/currentSample/value").asInt()).isEqualTo(53);
        assertThat(fresh.toString()).doesNotContain(SECRET);
        instant = NOW.plusSeconds(120);
        assertThat(tree(site.read(BOB, "ops:1")).at("/currentSample/status").asText()).isEqualTo("STALE");
        db.update("""
                INSERT INTO monitor_probe_run(id,probe_id,probe_version,status,started_at,finished_at,trusted)
                VALUES(56,92,3,'FAILED',?,?,FALSE)
                """, StorageTime.encode(NOW), StorageTime.encode(NOW.plusSeconds(1)));
        assertThat(tree(site.read(BOB, "ops:1")).at("/currentSample/status").asText()).isEqualTo("UNCONFIRMED");
        db.update("UPDATE host_identity SET generation=2");
        assertThat(tree(site.read(BOB, "ops:1")).at("/currentSample/status").asText()).isEqualTo("UNAVAILABLE");
    }

    @Test
    void aTurnCrossingMidnightRetainsItsCalendarWithoutPretendingTheReadIsStale() {
        var anchor = Instant.parse("2026-12-14T15:59:58Z");
        instant = anchor.plusSeconds(5);
        var prior = site.searchForTurn(BOB, Map.of(), "Asia/Shanghai", anchor);
        var current = site.search(BOB, Map.of(), "Asia/Shanghai");
        assertThat(prior).containsEntry("from", "2026-12-12T16:00:00Z").containsEntry("asOf", instant.toString());
        assertThat(current).containsEntry("from", "2026-12-13T16:00:00Z");
    }

    @Test
    void wholeDayAndRollingWindowsFollowTheViewerClockAndPreserveMicrosecondTies() {
        for (var date : List.of("2026-03-08", "2026-11-01")) {
            var q = Map.<String, Object>of("period", Map.of("kind", "DATE", "date", date));
            var page = site.search(BOB, q, "America/New_York");
            assertThat(hours(page)).isEqualTo(date.contains("-03-") ? 23 : 25);
        }
        instant = Instant.parse("2026-11-01T23:00:00Z");
        var rolling = site.search(BOB, Map.of("period", Map.of("kind", "LAST_24_HOURS")), "America/New_York");
        assertThat(hours(rolling)).isEqualTo(24);
        instant = NOW;
        assertThat(site.search(BOB, Map.of(), "Asia/Kathmandu").get("from")).isEqualTo("2026-12-13T18:15:00Z");
        incident(1, "2026-12-14T01:00:00.123455Z", null);
        incident(2, "2026-12-14T01:00:00.123456Z", null);
        incident(3, "2026-12-14T01:00:00.123456Z", null);
        var query = new LinkedHashMap<String, Object>();
        query.put("limit", 1);
        for (int id = 3; id > 0; id--) {
            var page = site.search(BOB, query, "UTC");
            assertThat(tree(page).at("/items/0/ref").asText()).isEqualTo("ops:" + id);
            query.put("cursor", page.get("nextCursor"));
        }
        assertThat(query.get("cursor")).isNull();
    }

    @Test
    void firstPageIsConsistentAndNextPageRefreshesWhileCursorStaysScoped() {
        incident(1, "2026-12-14T01:00:00Z", null);
        incident(2, "2026-12-14T04:00:00Z", null);
        afterTotals = () -> {
            assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
            assertThat(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                    .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var independent = new TransactionTemplate(manager);
            independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            independent.executeWithoutResult(tx -> db.update("UPDATE ai_ops_incident SET status='RECOVERED',recovered_at=?",
                    at("2026-12-14T07:00:00Z")));
        };
        var page = tree(site.search(BOB, Map.of("limit", 1), ZONE));
        assertThat(afterTotals).isNull();
        count(page, "openAsOf", 2);
        assertThat(page.at("/items/0/status").asText()).isEqualTo("FIRING");
        String cursor = page.get("nextCursor").asText();
        var query = Map.<String, Object>of("cursor", cursor, "limit", 1);
        var next = tree(site.search(BOB, query, ZONE));
        count(next, "openAsOf", 0);
        assertThat(next.at("/items/0/status").asText()).isEqualTo("RECOVERED");
        assertThatThrownBy(() -> site.search(ALICE, query, ZONE)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.search(BOB, query, "UTC")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.search(BOB, Map.of("cursor", cursor, "limit", 1, "host", "h1"), ZONE))
                .isInstanceOf(BusinessException.class);
        instant = NOW.plus(Duration.ofMinutes(11));
        assertThatThrownBy(() -> site.search(BOB, query, ZONE)).isInstanceOf(BusinessException.class);
        db.update("UPDATE sys_user SET status=0 WHERE id=?", BOB);
        assertThatThrownBy(() -> site.read(BOB, "ops:1")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.search(BOB, Map.of(), ZONE)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.read(null, "ops:1")).isInstanceOf(BusinessException.class);
    }

    @Test
    void noUnsupportedRestrictionCanFallBackToAWiderSearch() {
        for (var query : List.<Map<String, Object>>of(Map.of("sql", "SELECT 1"), Map.of("actor", 801),
                Map.of("domains", List.of("OPS_INCIDENT", "ALL")), Map.of("groupBy", "status;"),
                Map.of("period", Map.of("kind", "YESTERDAY", "date", "2026-12-14")),
                Map.of("period", Map.of("kind", "RANGE", "from", "2026-01-01", "toExclusive", "2026-02-02")),
                Map.of("limit", 3.5), Map.of("limit", 51), Map.of("zone", "+08:00"), Map.of("cursor", "forged"),
                Map.of("operatorId", 801), Map.of("status", "RECOVERED OR 1=1"), Map.of("generation", 1))) {
            assertThatThrownBy(() -> site.search(BOB, query, ZONE)).isInstanceOf(BusinessException.class);
        }
        for (String ref : List.of("ops:0", "ops:1 OR 1=1", "ops:1~made-up", "other:1", "ops:9999999999999999999")) {
            assertThatThrownBy(() -> site.read(BOB, ref)).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void secondaryDomainTimeoutIsNotAZeroOrAnOpsFailure() {
        var slow = new SiteRecordReader() {
            public String domain() { return "OTHER"; }
            public String prefix() { return "other"; }
            public Page search(SiteReadContext context, SiteQuery query, SiteQuery.Window window, Position after) {
                throw new QueryTimeoutException(SECRET);
            }
            public Map<String, Object> read(SiteReadContext context, String id) { return null; }
        };
        var multi = new SiteRecords(access, manager, List.of(history, slow), Clock.fixed(NOW, ZoneOffset.UTC), ZONE);
        var partial = tree(multi.search(BOB, Map.of("domains", List.of("OTHER")), ZONE));
        assertThat(partial.at("/counts/total").isNull()).isTrue();
        assertThat(partial.path("coverage").asText()).isEqualTo("PARTIAL");
        assertThat(partial.toString()).doesNotContain(SECRET);
        assertThat(multi.search(BOB, Map.of(), ZONE)).containsEntry("coverage", "COMPLETE");
    }

    private JsonNode search(String basis, String date) {
        return tree(site.search(BOB, Map.of("basis", basis, "period", Map.of("kind", "DATE", "date", date)), ZONE));
    }

    private JsonNode tree(Map<String, Object> map) { return json.valueToTree(map); }

    private static long hours(Map<String, Object> page) {
        return Duration.between(Instant.parse((String) page.get("from")), Instant.parse((String) page.get("toExclusive"))).toHours();
    }

    private static void count(JsonNode page, String name, long expected) {
        assertThat(page.at("/counts/" + name).asLong(-1)).as(name).isEqualTo(expected);
    }

    private static LocalDateTime at(String iso) { return StorageTime.encode(Instant.parse(iso)); }

    private void incident(int id, String start, String end) {
        db.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,
                    agent_id,generation,status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at,recovered_at)
                VALUES(?,41,92,3,1,801,'PRIVATE_MATERIAL','h1',1,?,?,?,?,'PRIVATE_MATERIAL',?,?,?)
                """, id, end == null ? "FIRING" : "RECOVERED", SECRET + id, SAMPLE, SAMPLE, at(start), at(start),
                end == null ? null : at(end));
    }

    private void launch(int id, String status) {
        db.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status,error,created_at)
                VALUES(?,41,1,?,801,?,'PRIVATE_MATERIAL',?)
                """, SECRET + id, id, status, at("2026-12-14T04:00:00Z"));
    }

    private void attempt(int incident, int id, String state, String created) {
        db.update("""
                INSERT INTO ai_ops_repair_attempt(id,incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,
                    generation,scope_revision,state,intent_json,before_json,created_at,authorization_id)
                VALUES(?,?,?,41,?,801,'h1',1,'PRIVATE_MATERIAL',?,'PRIVATE_MATERIAL','PRIVATE_MATERIAL',?,99871)
                """, id, incident, SECRET + id, SECRET + incident, state, at(created));
    }

    private void verified(int id, String when) {
        db.update("""
                INSERT INTO ai_ops_repair_experience(origin_attempt_id,verified_attempt_id,scope_kind,title,summary,created_at)
                VALUES(?,?,'HOST','PRIVATE_MATERIAL','PRIVATE_MATERIAL',?)
                """, id, id, at(when));
    }
}
