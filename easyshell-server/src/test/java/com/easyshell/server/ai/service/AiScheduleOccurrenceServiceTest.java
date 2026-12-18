package com.easyshell.server.ai.service;

import com.easyshell.server.ai.service.AiScheduleOccurrenceService.ScanSkip;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService.ScriptSlot;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AiScheduleOccurrenceServiceTest {
    private AiScheduleOccurrenceService occurrences;
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));

    @BeforeEach void setup() {
        jdbc.update("DELETE FROM ai_schedule_occurrence");
        occurrences = new AiScheduleOccurrenceService(jdbc);
        occurrences.setMetrics(metrics);
    }

    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry metrics =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    @Test void newRowsUseThePlannedEpochAndNeverOverwriteCommittedBindings() {
        Instant now = Instant.parse("2026-11-01T06:30:02.123Z");
        var slot = new ScriptSlot(7, "manual:abc", now.getEpochSecond(), 2, ScheduleTrigger.manual(7L));
        String id = occurrences.recordScript(slot, "CLAIMED", null, "{}", "{}", now);
        jdbc.update("""
                UPDATE ai_schedule_occurrence SET state='SENT',report_id=42,task_id='task_1',
                    scheduled_for=TIMESTAMP '2026-11-01 01:30:02' WHERE id=?
                """, id);
        assertThat(occurrences.failUnbound(id, "bookkeeping")).isFalse();
        var row = occurrences.list(7L, 20).get(0);
        assertThat(row.scheduledFor()).isEqualTo("2026-11-01T06:30:02Z");
        assertThat(row.createdAtEpochMs()).isEqualTo(now.toEpochMilli());
        assertThat(row.state()).isEqualTo("SENT");
        assertThat(row.reportId()).isEqualTo(42L);
        assertThat(row.taskId()).isEqualTo("task_1");
        assertThat(occurrences.active(7)).isTrue();
    }

    @Test void sourceLinksFindTheOriginalRunBeyondTheRecentPageButNeverInAnotherSchedule() {
        Instant now = Instant.parse("2026-02-01T00:00:00Z");
        for (int i = 0; i < 35; i++) {
            long epoch = now.plusSeconds(i).getEpochSecond();
            var slot = new ScriptSlot(7, "cron:" + epoch, epoch, 1, ScheduleTrigger.TIMER);
            String id = occurrences.recordScript(slot, "SKIPPED", null, "{}", "{}", now.plusSeconds(i));
            if (i == 0) jdbc.update("UPDATE ai_schedule_occurrence SET state='COMPLETED',report_id=42 WHERE id=?", id);
            if (i == 1) jdbc.update("UPDATE ai_schedule_occurrence SET state='COMPLETED',scan_id=42 WHERE id=?", id);
        }
        assertThat(occurrences.list(7, 30)).hasSize(30).allMatch(row -> row.reportId() == null && row.scanId() == null);
        assertThat(occurrences.list(7, 1, null, 42L)).singleElement().extracting(AiScheduleOccurrenceService.Occurrence::reportId).isEqualTo(42L);
        assertThat(occurrences.list(7, 1, 42L, null)).singleElement().extracting(AiScheduleOccurrenceService.Occurrence::scanId).isEqualTo(42L);
        assertThat(occurrences.list(8, 1, null, 42L)).isEmpty();
        assertThat(occurrences.list(8, 1, 42L, null)).isEmpty();
    }

    @Test void uniqueActiveGuardAndSlotSurviveRacesAndVersionChanges() {
        Instant now = Instant.parse("2026-02-01T00:00:00Z");
        long due = now.getEpochSecond();
        var first = new ScriptSlot(8, "cron:" + due, due, 1, ScheduleTrigger.TIMER);
        var other = new ScriptSlot(8, "manual:abc", due, 1, ScheduleTrigger.manual(7L));
        String id = occurrences.recordScript(first, "CLAIMED", null, "{}", "{}", now);
        assertThatThrownBy(() -> occurrences.recordScript(other, "CLAIMED", null, "{}", "{}", now))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(occurrences.failUnbound(id, "boom")).isTrue();
        assertThat(occurrences.active(8)).isFalse();
        assertThat(jdbc.queryForObject("SELECT next_check_at FROM ai_schedule_occurrence WHERE id=?",
                java.sql.Timestamp.class, id)).isNull();
        var edited = new ScriptSlot(8, first.key(), due, 2, ScheduleTrigger.TIMER);
        assertThatThrownBy(() -> occurrences.recordScript(edited, "CLAIMED", null, "{}", "{}", now))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(occurrences.list(8L, 20).get(0).state()).isEqualTo("FAILED");
    }

    @Test void manualReceiptsUseTheReviewedVersionAndExactIntentEvenWithinTheSameSecond() {
        Instant now = Instant.parse("2026-02-01T00:00:00Z");
        var actor = ScheduleTrigger.manual(81L);
        String firstKey = "first-request-0001";
        String secondKey = "second-request-002";
        assertThat(occurrences.manualReceipt(7, 81, 3, firstKey).status()).isEqualTo("UNKNOWN");
        String first = occurrences.claimSecurity(7, SecurityScanPlanKey.manual(7, 81, 3, firstKey), now, 3, "{}", "{}", actor);
        String second = occurrences.claimSecurity(7, SecurityScanPlanKey.manual(7, 81, 3, secondKey), now, 3, "{}", "{}", actor);
        assertThat(occurrences.manualReceipt(7, 81, 3, firstKey).occurrenceId()).isEqualTo(first);
        assertThat(occurrences.manualReceipt(7, 81, 3, secondKey).occurrenceId()).isEqualTo(second);
        assertThat(occurrences.manualReceipt(7, 81, 4, firstKey).status()).isEqualTo("UNKNOWN");
        assertThat(occurrences.manualReceipt(7, 82, 3, firstKey).status()).isEqualTo("UNKNOWN");

        var script = new ScriptSlot(7, ScheduledScriptClaims.manualKey(firstKey), now.getEpochSecond(), 3, actor);
        String scriptId = occurrences.recordScript(script, "SKIPPED_OVERLAP", "ACTIVE_OCCURRENCE", "{}", null, now);
        assertThatThrownBy(() -> occurrences.manualReceipt(7, 81, 3, firstKey)).hasMessage("SCHEDULE_RUN_KEY_CONFLICT");
        jdbc.update("DELETE FROM ai_schedule_occurrence WHERE id=?", first);
        assertThat(occurrences.manualReceipt(7, 81, 3, firstKey)).isEqualTo(
                new AiScheduleOccurrenceService.ManualReceipt(7, 3, "RECORDED", scriptId, "SKIPPED_OVERLAP"));
        assertThatThrownBy(() -> occurrences.manualReceipt(7, 81, 4, firstKey)).hasMessage("SCHEDULE_RUN_KEY_CONFLICT");
        assertThatThrownBy(() -> occurrences.manualReceipt(7, 82, 3, firstKey)).hasMessage("SCHEDULE_RUN_KEY_CONFLICT");
    }

    @Test void updateFailuresAreLoggedAndCounted() {
        var unavailable = new AiScheduleOccurrenceService(new JdbcTemplate());
        unavailable.setMetrics(metrics);
        assertThat(unavailable.failUnbound("lost", "boom")).isFalse();
        unavailable.failScanClaim("lost", "boom");
        assertThat(metrics.counter("easyshell.ai.schedule.occurrence.failures", "stage", "failUnbound").count())
                .isEqualTo(1.0);
        assertThat(metrics.counter("easyshell.ai.schedule.occurrence.failures", "stage", "updateSecurity").count())
                .isEqualTo(1.0);
    }

    @Test void securityPlanTimeAndVersionFormOneStableOccurrence() {
        var plan = java.time.Instant.parse("2026-11-22T03:00:00Z");
        String first = occurrences.claimSecurity(10L, "security:10:1795316400:v3", plan, 3,
                "{\"definitionVersion\":3}", "{\"targets\":[{\"agentId\":\"host-1\",\"generation\":7}]}", ScheduleTrigger.TIMER);
        String duplicate = occurrences.claimSecurity(10L, "security:10:1795316400:v3", plan, 3,
                "{\"definitionVersion\":3}", "{\"targets\":[{\"agentId\":\"host-1\",\"generation\":7}]}", ScheduleTrigger.manual(8L));

        assertThat(first).isNotNull();
        assertThat(duplicate).isNull();
        var row = occurrences.list(10L, 20).get(0);
        assertThat(row.slotKey()).isEqualTo("security:10:1795316400:v3");
        assertThat(row.state()).isEqualTo("CLAIMED");
        assertThat(row.definitionVersion()).isEqualTo(3);
        assertThat(row.triggerKind()).isEqualTo("TIMER");
        assertThat(row.requestedBy()).isNull();
        assertThat(row.definitionSnapshotJson()).contains("\"definitionVersion\":3");
        assertThat(row.targetSnapshotJson()).contains("\"generation\":7");
        assertThat(row.scheduledFor()).isNotBlank();
    }

    @Test void twoPlansAtTheSameSecondAndTwoDefinitionVersionsDoNotOverwriteEachOther() {
        var plan = java.time.Instant.parse("2026-11-22T03:00:00Z");
        assertThat(occurrences.claimSecurity(11L, "security:11:1795316400:v1", plan, 1,
                "{}", "{}", ScheduleTrigger.TIMER)).isNotNull();
        assertThat(occurrences.claimSecurity(12L, "security:12:1795316400:v1", plan, 1,
                "{}", "{}", ScheduleTrigger.TIMER)).isNotNull();
        assertThat(occurrences.claimSecurity(11L, "security:11:1795316400:v2", plan, 2,
                "{}", "{}", ScheduleTrigger.TIMER)).isNotNull();
        assertThat(occurrences.list(11L, 20)).hasSize(2);
        assertThat(occurrences.list(12L, 20)).hasSize(1);
    }

    @Test void overlapSkipKeepsTheOriginalScanLinkAndNeverClaimsAStartedState() {
        var plan = java.time.Instant.parse("2026-11-22T03:00:00Z");
        String original = occurrences.claimSecurity(13L, "security:13:1795316400:v1", plan, 1,
                "{}", "{}", ScheduleTrigger.TIMER);
        jdbc.update("UPDATE ai_schedule_occurrence SET state='SENT',scan_id=99,run_id='run-original' WHERE id=?", original);
        String id = occurrences.claimSecurity(13L, "security:13:1795316700:v1", plan.plusSeconds(300), 1,
                "{}", "{}", ScheduleTrigger.TIMER);
        occurrences.skippedOverlap(id, 99L);
        jdbc.update("UPDATE ai_schedule_occurrence SET skip_reason='(scan 41)' WHERE id=?", id);
        var row = occurrences.list(13L, 20).stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
        assertThat(row.state()).isEqualTo("SKIPPED_OVERLAP");
        assertThat(row.scanId()).isEqualTo(99L);
        assertThat(row.runId()).isEqualTo("run-original");
        assertThat(row.reasonCode()).isNull();
        assertThat(occurrences.list(13L, 1, 99L, null)).singleElement()
                .extracting(AiScheduleOccurrenceService.Occurrence::id).isEqualTo(original);
    }

    @Test void onlyExactSkipCodesAndFrozenInactiveIdsSupplyReasonFacts() {
        var plan = Instant.parse("2026-11-22T03:00:00Z");
        String targets = """
                {"schemaVersion":1,"inactiveAgentIds":["node,one","node (scan 41)"]}
                """;
        String id = occurrences.claimSecurity(15, "security:15:1795316400:v1", plan, 1,
                "{}", targets, ScheduleTrigger.TIMER);
        occurrences.skipped(id, ScanSkip.TARGET_NOT_ACTIVE);
        var row = occurrences.list(15, 1).get(0);
        assertThat(row.reasonCode()).isEqualTo("TARGET_NOT_ACTIVE");
        assertThat(row.inactiveTargetCount()).isEqualTo(2);
        assertThat(row.scanId()).isNull();

        jdbc.update("UPDATE ai_schedule_occurrence SET skip_reason='EXECUTION_ACCOUNT_DISABLED' WHERE id=?", id);
        row = occurrences.list(15, 1).get(0);
        assertThat(row.reasonCode()).isEqualTo("EXECUTION_ACCOUNT_DISABLED");
        assertThat(row.inactiveTargetCount()).isNull();

        jdbc.update("UPDATE ai_schedule_occurrence SET skip_reason='TARGET_NOT_ACTIVE: a,b (scan 41)' WHERE id=?", id);
        row = occurrences.list(15, 1).get(0);
        assertThat(row.reasonCode()).isNull();
        assertThat(row.inactiveTargetCount()).isNull();
        assertThat(row.scanId()).isNull();

        jdbc.update("UPDATE ai_schedule_occurrence SET skip_reason='TARGET_NOT_ACTIVE',target_snapshot_json=? WHERE id=?",
                "{\"schemaVersion\":1,\"inactiveAgentIds\":[\"host\",null]}", id);
        assertThat(occurrences.list(15, 1).get(0).inactiveTargetCount()).isNull();
    }

    @Test void scriptCodesAreBoundToJournalStateAndNeverExtractedFromDiagnostics() {
        var now = Instant.parse("2026-11-22T03:00:00Z");
        var slot = new ScriptSlot(16, "cron:1795316400", now.getEpochSecond(), 1, ScheduleTrigger.TIMER);
        String id = occurrences.recordScript(slot, "SKIPPED", "MISSED_SLOT", "{}", null, now);
        assertThat(occurrences.list(16, 1).get(0).reasonCode()).isEqualTo("MISSED_SLOT");
        jdbc.update("UPDATE ai_schedule_occurrence SET skip_reason='MISSED_SLOT: private' WHERE id=?", id);
        assertThat(occurrences.list(16, 1).get(0).reasonCode()).isNull();
        jdbc.update("UPDATE ai_schedule_occurrence SET state='FAILED',error='TARGET_COVERAGE_INCOMPLETE' WHERE id=?", id);
        assertThat(occurrences.list(16, 1).get(0).reasonCode()).isEqualTo("TARGET_COVERAGE_INCOMPLETE");
        jdbc.update("UPDATE ai_schedule_occurrence SET state='CANCELLED' WHERE id=?", id);
        assertThat(occurrences.list(16, 1).get(0).reasonCode()).isNull();
    }

    @Test void anOldClaimCanOnlyBeReconciledAndCannotAuthorizeANewTimer() {
        String definition = """
                {"schemaVersion":1,"scanType":"SCHEDULED","scheduledTaskId":14,"occurrenceKey":"slot",
                 "manual":false,"definitionVersion":1,"executionActor":7}
                """;
        jdbc.update("""
                INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,definition_version,definition_snapshot_json)
                VALUES('old',14,'slot','CLAIMED',1,?)
                """, definition);
        var schedule = new ChatLaunch.Schedule(14, "old", 1, ScheduleTrigger.TIMER);
        var start = new ChatLaunch.Investigation(88, 7, "session", null, schedule);
        assertThat(occurrences.lockScanClaim("old", 14, 88L).definition()).isEqualTo(definition);
        assertThatThrownBy(() -> occurrences.bindScan(start, "slot", definition, "new-run"))
                .isInstanceOf(IllegalStateException.class);
        var row = occurrences.list(14, 1).get(0);
        assertThat(row.triggerKind()).isNull();
        assertThat(row.state()).isEqualTo("CLAIMED");
        assertThat(row.runId()).isNull();
    }

    @Test void securityOccurrenceMovesSentWaitingAndTerminal() {
        var plan = java.time.Instant.parse("2026-11-22T03:00:00Z");
        var key = "security:14:1795316400:v1";
        var definition = """
                {"schemaVersion":2,"trigger":{"kind":"TIMER"},"scanType":"SCHEDULED","scheduledTaskId":14,"occurrenceKey":"%s",
                 "manual":false,"definitionVersion":1,"executionActor":7}
                """.formatted(key);
        String id = occurrences.claimSecurity(14L, key, plan, 1, definition, "{}", ScheduleTrigger.TIMER);
        var schedule = new ChatLaunch.Schedule(14, id, 1, ScheduleTrigger.TIMER);
        var start = new ChatLaunch.Investigation(88, 7, "session", null, schedule);
        assertThatThrownBy(() -> occurrences.bindScan(start, "other", definition, "run-1"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> occurrences.bindScan(start, key, "{}", "run-1"))
                .isInstanceOf(IllegalStateException.class);
        var other = new ChatLaunch.Investigation(88, 8, "session", null, schedule);
        assertThatThrownBy(() -> occurrences.bindScan(other, key, definition, "run-1"))
                .isInstanceOf(IllegalStateException.class);
        occurrences.bindScan(start, key, definition, "run-1");
        assertThatThrownBy(() -> occurrences.bindScan(start, key, definition, "run-2"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(occurrences.list(14L, 20).get(0).state()).isEqualTo("SENT");
        assertThat(occurrences.list(14L, 20).get(0).runId()).isEqualTo("run-1");

        jdbc.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,ai_run_id,
                    submission_key_digest,request_digest,status,request_snapshot_json,
                    scheduled_task_id,occurrence_id,definition_snapshot_json)
                VALUES(88,'SCHEDULED',7,'session','run-1','key','digest','RUNNING','{}',14,?,?)
                """, id, definition);
        var scan = new HostSecurityScan();
        scan.setId(88L);
        scan.setActorUserId(7L);
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setScheduledTaskId(14L);
        scan.setOccurrenceId(id);
        scan.setAiRunId("run-1");
        occurrences.failScanClaim(id, "late");
        occurrences.waitingScan(scan);
        var waiting = occurrences.list(14L, 20).get(0);
        assertThat(waiting.state()).isEqualTo("WAITING");
        assertThat(waiting.scanId()).isEqualTo(88L);

        occurrences.finishScan(scan, HostSecurityScanStatus.CANCELLED, "run-1", "chat-run:CANCELLED");
        var ended = occurrences.list(14L, 20).get(0);
        assertThat(ended.state()).isEqualTo("CANCELLED");
        assertThat(ended.error()).contains("chat-run:CANCELLED");
        assertThat(ended.runId()).isEqualTo("run-1");
    }
}
