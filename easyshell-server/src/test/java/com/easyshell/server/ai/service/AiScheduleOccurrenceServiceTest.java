package com.easyshell.server.ai.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AiScheduleOccurrenceServiceTest {
    private AiScheduleOccurrenceService occurrences;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:occurrence-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_scheduled_task(id bigint primary key, task_type varchar(32), enabled bit)");
        db.support.ScheduleOccurrenceSchema.DDL.forEach(jdbc::execute);
        try (var connection = source.getConnection()) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE host_security_scan(id bigint primary key, "
                        + "occurrence_id bigint null, scheduled_task_id bigint null, status varchar(24))");
            }
            db.support.HostSecurityScheduleSchema.install(connection);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        occurrences = new AiScheduleOccurrenceService(jdbc);
        occurrences.setMetrics(metrics);
    }

    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry metrics =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    @Test void aManualClaimIsAlwaysUniqueAndRecordsSentFacts() {
        String first = occurrences.claim(7L, "Asia/Shanghai", true);
        String second = occurrences.claim(7L, "Asia/Shanghai", true);
        assertThat(first).isNotNull();
        assertThat(second).isNotNull().isNotEqualTo(first);
        occurrences.sent(first, 42L, "task_1");
        var row = occurrences.list(7L, 20).stream().filter(item -> item.id().equals(first)).findFirst().orElseThrow();
        assertThat(row.state()).isEqualTo("SENT");
        assertThat(row.reportId()).isEqualTo(42L);
        assertThat(row.taskId()).isEqualTo("task_1");
    }

    @Test void scheduledSlotsAreUniqueAcrossInstances() {
        String first = occurrences.claim(8L, "UTC", false);
        String second = occurrences.claim(8L, "UTC", false);
        assertThat(first).isNotNull();
        assertThat(second).isNull();
        occurrences.failed(first, "boom");
        assertThat(occurrences.list(8L, 20).get(0).state()).isEqualTo("FAILED");
    }

    @Test void updateFailuresAreLoggedAndCounted() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:occurrence-broken-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_scheduled_task(id bigint primary key)");
        db.support.ScheduleOccurrenceSchema.DDL.forEach(jdbc::execute);
        var service = new AiScheduleOccurrenceService(jdbc);
        service.setMetrics(metrics);
        String id = service.claim(9L, "UTC", true);
        jdbc.execute("DROP TABLE ai_schedule_occurrence");

        service.failed(id, "boom");
        service.complete(id, "SUCCESS");

        assertThat(metrics.counter("easyshell.ai.schedule.occurrence.failures", "stage", "update").count())
                .isEqualTo(1.0);
        assertThat(metrics.counter("easyshell.ai.schedule.occurrence.failures", "stage", "complete").count())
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
