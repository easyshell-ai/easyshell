package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityScanPlanKeyTest {
    @Test
    void independentTriggersResolveTheSamePlanInstant() {
        AiScheduledTask task = task();
        Instant first = ScheduledScriptCron.calendar(task).next(Instant.parse("2026-11-22T02:59:01Z"));
        Instant second = ScheduledScriptCron.calendar(task).next(Instant.parse("2026-11-22T02:59:56Z"));

        assertThat(first).isEqualTo(Instant.parse("2026-11-22T03:00:00Z"));
        assertThat(second).isEqualTo(first);
        assertThat(SecurityScanPlanKey.scheduled(task, first, 1))
                .isEqualTo("security:5:" + first.getEpochSecond() + ":v1")
                .isEqualTo(SecurityScanPlanKey.scheduled(task, second, 1));
    }

    @Test
    void definitionVersionAndTaskIdentityArePartOfTheKey() {
        AiScheduledTask first = task();
        AiScheduledTask second = task();
        second.setId(6L);
        Instant plan = Instant.parse("2026-11-22T03:00:00Z");

        assertThat(SecurityScanPlanKey.scheduled(first, plan, 1))
                .isNotEqualTo(SecurityScanPlanKey.scheduled(first, plan, 2))
                .isNotEqualTo(SecurityScanPlanKey.scheduled(second, plan, 1));
    }

    @Test
    void manualIdentityIsScopedBoundedAndOpaqueEvenForLongKeys() {
        String key = "single-intent";
        assertThat(SecurityScanPlanKey.manual(5, 7, 1, key))
                .startsWith("security-manual:").doesNotContain(key)
                .isEqualTo(SecurityScanPlanKey.manual(5, 7, 1, key))
                .isNotEqualTo(SecurityScanPlanKey.manual(5, 7, 1, "Single-intent"))
                .isNotEqualTo(SecurityScanPlanKey.manual(5, 8, 1, key))
                .isNotEqualTo(SecurityScanPlanKey.manual(6, 7, 1, key))
                .isNotEqualTo(SecurityScanPlanKey.manual(5, 7, 2, key));
        assertThat(SecurityScanPlanKey.manual(Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE, "k".repeat(128)))
                .hasSizeLessThanOrEqualTo(96);
        assertThat(SecurityScanPlanKey.manual(5, 7, 1, null))
                .isNotEqualTo(SecurityScanPlanKey.manual(5, 7, 1, null));
    }

    @Test
    void invalidManualKeysDoNotSilentlyBecomeFreshIntents() {
        for (var key : new String[]{"", "two words", "x".repeat(129), "é"}) {
            assertThatThrownBy(() -> SecurityScanPlanKey.manual(5, 7, 1, key))
                    .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_RUN_KEY_INVALID");
        }
    }

    @Test
    void nextRunUsesSpringCronSyntaxAndTheConfiguredZone() {
        AiScheduledTask task = task();
        task.setEnabled(true);
        task.setTimeZone("Asia/Tokyo");
        task.setCronExpression("0 15 9 L * ?");
        Instant now = Instant.parse("2026-11-25T00:00:00Z");

        assertThat(ScheduledScriptCron.calendar(task).next(now))
                .isEqualTo(Instant.parse("2026-11-30T00:15:00Z"));
        task.setEnabled(false);
        ScheduledScriptCron.reset(task, now);
        assertThat(task.getScriptDueEpoch()).isNull();
    }

    private static AiScheduledTask task() {
        AiScheduledTask task = new AiScheduledTask();
        task.setId(5L);
        task.setCronExpression("0 0 3 * * *");
        task.setTimeZone("UTC");
        return task;
    }
}
