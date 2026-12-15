package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.common.time.ScheduleCalendar;

import java.time.Instant;

/** Adapts stored definitions to the calendar shared by preview, script claims and security scans. */
public final class ScheduledScriptCron {
    private static final String LEGACY_ZONE = "Asia/Shanghai";

    private ScheduledScriptCron() {}

    public static String storedZone(AiScheduledTask task) {
        String value = task.getTimeZone();
        return value == null || value.isBlank() ? LEGACY_ZONE : value;
    }

    public static ScheduleCalendar calendar(AiScheduledTask task) {
        return ScheduleCalendar.parse(task.getCronExpression(), storedZone(task), task.getOverlapPolicy());
    }

    /** Called in the definition write transaction, never from an old timer callback. */
    public static void reset(AiScheduledTask task, Instant now) {
        if (!Boolean.TRUE.equals(task.getEnabled())) {
            task.setScriptDueEpoch(null);
        } else {
            long next = calendar(task).next(now).getEpochSecond();
            task.setScriptDueEpoch(task.isSecurityScan() ? null : next);
        }
    }

    public record Snapshot(String cronExpression, String timeZone, ScheduleCalendar.Overlap overlapPolicy,
                           String local, String offset) {}

    static Snapshot snapshot(AiScheduledTask task, Instant instant) {
        var local = instant.atZone(ScheduleCalendar.storedZone(storedZone(task)));
        return new Snapshot(task.getCronExpression(), local.getZone().getId(), task.getOverlapPolicy(),
                local.toLocalDateTime().toString(), local.getOffset().getId());
    }
}
