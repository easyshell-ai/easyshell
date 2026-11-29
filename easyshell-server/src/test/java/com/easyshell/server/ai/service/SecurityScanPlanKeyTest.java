package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityScanPlanKeyTest {
    @Test
    void instancesThatFireSecondsApartResolveTheSameCronPlanTime() {
        AiScheduledTask task = task();
        Instant first = SecurityScanPlanKey.scheduledFor(task, false,
                Instant.parse("2026-11-22T03:00:01Z"));
        Instant second = SecurityScanPlanKey.scheduledFor(task, false,
                Instant.parse("2026-11-22T03:00:04Z"));

        assertThat(first).isEqualTo(Instant.parse("2026-11-22T03:00:00Z"));
        assertThat(second).isEqualTo(first);
        assertThat(SecurityScanPlanKey.key(task, first, 1, false, null))
                .isEqualTo(SecurityScanPlanKey.key(task, second, 1, false, null));
    }

    @Test
    void definitionVersionAndTaskIdentityArePartOfTheKey() {
        AiScheduledTask first = task();
        AiScheduledTask second = task();
        second.setId(6L);
        Instant plan = Instant.parse("2026-11-22T03:00:00Z");

        assertThat(SecurityScanPlanKey.key(first, plan, 1, false, null))
                .isNotEqualTo(SecurityScanPlanKey.key(first, plan, 2, false, null))
                .isNotEqualTo(SecurityScanPlanKey.key(second, plan, 1, false, null));
    }

    @Test
    void manualDoubleClickWithinTheSameMinuteUsesOneStableKey() {
        AiScheduledTask task = task();
        Instant first = SecurityScanPlanKey.scheduledFor(task, true,
                Instant.parse("2026-11-22T03:00:05Z"));
        Instant second = SecurityScanPlanKey.scheduledFor(task, true,
                Instant.parse("2026-11-22T03:00:59Z"));

        assertThat(first).isEqualTo(second);
        assertThat(SecurityScanPlanKey.key(task, first, 1, true, 7L))
                .isEqualTo(SecurityScanPlanKey.key(task, second, 1, true, 7L))
                .isNotEqualTo(SecurityScanPlanKey.key(task, first, 1, true, 8L));
    }

    @Test
    void nextRunUsesSpringCronSyntaxAndTheConfiguredZone() {
        AiScheduledTask task = task();
        task.setEnabled(true);
        task.setTimeZone("Asia/Tokyo");
        task.setCronExpression("0 15 9 L * ?");
        Instant now = Instant.parse("2026-11-25T00:00:00Z");

        assertThat(SecurityScanPlanKey.nextRunAt(task, now))
                .isEqualTo(LocalDateTime.parse("2026-11-30T09:15:00"));
        task.setEnabled(false);
        assertThat(SecurityScanPlanKey.nextRunAt(task, now)).isNull();
    }

    private static AiScheduledTask task() {
        AiScheduledTask task = new AiScheduledTask();
        task.setId(5L);
        task.setCronExpression("0 0 3 * * *");
        task.setTimeZone("UTC");
        return task;
    }
}
