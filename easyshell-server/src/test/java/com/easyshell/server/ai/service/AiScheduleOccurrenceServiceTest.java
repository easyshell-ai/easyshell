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
        jdbc.execute("CREATE TABLE ai_scheduled_task(id bigint primary key)");
        db.support.ScheduleOccurrenceSchema.DDL.forEach(jdbc::execute);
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
}
