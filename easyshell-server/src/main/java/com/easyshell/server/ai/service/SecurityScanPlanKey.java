package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;

/**
 * Stable security occurrence identity: scheduled task + plan time + definition version.
 * A 5-second epoch slot or a random manual key would let a double click or a second instance
 * create a second occurrence for the same cron plan time.
 */
public final class SecurityScanPlanKey {
    private static final int LOOKBACK_MINUTES = 5;
    private static final int MAX_ITERATIONS = 400;

    private SecurityScanPlanKey() {
    }

    public static Instant scheduledFor(AiScheduledTask task, boolean manualRun, Instant now) {
        if (manualRun) return now.truncatedTo(ChronoUnit.MINUTES);
        try {
            String cron = task.getCronExpression().replace('?', '*');
            ZoneId zone = zone(task.getTimeZone());
            ZonedDateTime zonedNow = now.atZone(zone);
            ZonedDateTime cursor = zonedNow.minusMinutes(LOOKBACK_MINUTES);
            ZonedDateTime latest = null;
            CronExpression expression = CronExpression.parse(cron);
            for (int i = 0; i < MAX_ITERATIONS; i++) {
                ZonedDateTime next = expression.next(cursor);
                if (next == null || next.isAfter(zonedNow)) break;
                latest = next;
                cursor = next;
            }
            return latest == null ? zonedNow.truncatedTo(ChronoUnit.SECONDS).toInstant()
                    : latest.toInstant();
        } catch (RuntimeException invalid) {
            return now.truncatedTo(ChronoUnit.SECONDS);
        }
    }

    public static LocalDateTime nextRunAt(AiScheduledTask task, Instant now) {
        if (!Boolean.TRUE.equals(task.getEnabled()) || task.getCronExpression() == null) return null;
        try {
            ZonedDateTime next = CronExpression.parse(task.getCronExpression().replace('?', '*'))
                    .next(now.atZone(zone(task.getTimeZone())));
            return next == null ? null : next.toLocalDateTime();
        } catch (IllegalArgumentException invalidCron) {
            return null;
        }
    }

    public static String key(AiScheduledTask task, Instant scheduledFor, int definitionVersion,
                             boolean manualRun, Long triggerActor) {
        if (manualRun) {
            return "security-manual:" + task.getId() + ":" + triggerActor + ":"
                    + scheduledFor.getEpochSecond() + ":v" + definitionVersion;
        }
        return "security:" + task.getId() + ":" + scheduledFor.getEpochSecond()
                + ":v" + definitionVersion;
    }

    public static int definitionVersion(AiScheduledTask task) {
        return task.getDefinitionVersion() == null || task.getDefinitionVersion() < 1
                ? 1 : task.getDefinitionVersion();
    }

    private static ZoneId zone(String value) {
        try { return ZoneId.of(value == null || value.isBlank() ? "Asia/Shanghai" : value.trim()); }
        catch (RuntimeException invalid) { return ZoneId.of("Asia/Shanghai"); }
    }
}
