package com.easyshell.server.ai.service;

import com.easyshell.server.ai.service.AiScheduleOccurrenceService.ScriptSlot;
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
        var slot = new ScriptSlot(7, "manual:abc", now.getEpochSecond(), 2);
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
            var slot = new ScriptSlot(7, "cron:" + epoch, epoch, 1);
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
        var first = new ScriptSlot(8, "cron:" + due, due, 1);
        var other = new ScriptSlot(8, "manual:abc", due, 1);
        String id = occurrences.recordScript(first, "CLAIMED", null, "{}", "{}", now);
        assertThatThrownBy(() -> occurrences.recordScript(other, "CLAIMED", null, "{}", "{}", now))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(occurrences.failUnbound(id, "boom")).isTrue();
        assertThat(occurrences.active(8)).isFalse();
        assertThat(jdbc.queryForObject("SELECT next_check_at FROM ai_schedule_occurrence WHERE id=?",
                java.sql.Timestamp.class, id)).isNull();
        var edited = new ScriptSlot(8, first.key(), due, 2);
        assertThatThrownBy(() -> occurrences.recordScript(edited, "CLAIMED", null, "{}", "{}", now))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(occurrences.list(8L, 20).get(0).state()).isEqualTo("FAILED");
    }

    @Test void updateFailuresAreLoggedAndCounted() {
        var unavailable = new AiScheduleOccurrenceService(new JdbcTemplate());
        unavailable.setMetrics(metrics);
        assertThat(unavailable.failUnbound("lost", "boom")).isFalse();
        unavailable.finishScan("lost", "FAILED", null, "boom");
        assertThat(metrics.counter("easyshell.ai.schedule.occurrence.failures", "stage", "failUnbound").count())
                .isEqualTo(1.0);
        assertThat(metrics.counter("easyshell.ai.schedule.occurrence.failures", "stage", "updateSecurity").count())
                .isEqualTo(1.0);
    }

    @Test void securityPlanTimeAndVersionFormOneStableOccurrence() {
        var plan = java.time.Instant.parse("2026-11-22T03:00:00Z");
        String first = occurrences.claimSecurity(10L, "security:10:1795316400:v3", plan, 3,
                "{\"definitionVersion\":3}", "{\"targets\":[{\"agentId\":\"host-1\",\"generation\":7}]}");
        String duplicate = occurrences.claimSecurity(10L, "security:10:1795316400:v3", plan, 3,
                "{\"definitionVersion\":3}", "{\"targets\":[{\"agentId\":\"host-1\",\"generation\":7}]}");

        assertThat(first).isNotNull();
        assertThat(duplicate).isNull();
        var row = occurrences.list(10L, 20).get(0);
        assertThat(row.slotKey()).isEqualTo("security:10:1795316400:v3");
        assertThat(row.state()).isEqualTo("CLAIMED");
        assertThat(row.definitionVersion()).isEqualTo(3);
        assertThat(row.definitionSnapshotJson()).contains("\"definitionVersion\":3");
        assertThat(row.targetSnapshotJson()).contains("\"generation\":7");
        assertThat(row.scheduledFor()).isNotBlank();
    }

    @Test void twoPlansAtTheSameSecondAndTwoDefinitionVersionsDoNotOverwriteEachOther() {
        var plan = java.time.Instant.parse("2026-11-22T03:00:00Z");
        assertThat(occurrences.claimSecurity(11L, "security:11:1795316400:v1", plan, 1,
                "{}", "{}")).isNotNull();
        assertThat(occurrences.claimSecurity(12L, "security:12:1795316400:v1", plan, 1,
                "{}", "{}")).isNotNull();
        assertThat(occurrences.claimSecurity(11L, "security:11:1795316400:v2", plan, 2,
                "{}", "{}")).isNotNull();
        assertThat(occurrences.list(11L, 20)).hasSize(2);
        assertThat(occurrences.list(12L, 20)).hasSize(1);
    }

    @Test void overlapSkipKeepsTheOriginalScanLinkAndNeverClaimsAStartedState() {
        var plan = java.time.Instant.parse("2026-11-22T03:00:00Z");
        String original = occurrences.claimSecurity(13L, "security:13:1795316400:v1", plan, 1,
                "{}", "{}");
        occurrences.sentScan(original, 99L, "run-original");
        String id = occurrences.claimSecurity(13L, "security:13:1795316700:v1", plan.plusSeconds(300), 1,
                "{}", "{}");
        occurrences.skippedOverlap(id, "Another scan of this plan is RUNNING", 99L);
        var row = occurrences.list(13L, 20).stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
        assertThat(row.state()).isEqualTo("SKIPPED_OVERLAP");
        assertThat(row.scanId()).isEqualTo(99L);
        assertThat(row.runId()).isEqualTo("run-original");
        assertThat(row.skipReason()).contains("RUNNING");
    }

    @Test void securityOccurrenceMovesSentWaitingAndTerminal() {
        var plan = java.time.Instant.parse("2026-11-22T03:00:00Z");
        String id = occurrences.claimSecurity(14L, "security:14:1795316400:v1", plan, 1,
                "{}", "{}");
        occurrences.sentScan(id, 88L, null);
        occurrences.attachRun(id, "run-1");
        assertThat(occurrences.list(14L, 20).get(0).state()).isEqualTo("SENT");

        occurrences.waitingScan(id, "run-1");
        var waiting = occurrences.list(14L, 20).get(0);
        assertThat(waiting.state()).isEqualTo("WAITING");
        assertThat(waiting.scanId()).isEqualTo(88L);

        occurrences.finishScan(id, "CANCELLED", "run-1", "chat-run:CANCELLED");
        var ended = occurrences.list(14L, 20).get(0);
        assertThat(ended.state()).isEqualTo("CANCELLED");
        assertThat(ended.error()).contains("chat-run:CANCELLED");
        assertThat(ended.runId()).isEqualTo("run-1");
    }
}
