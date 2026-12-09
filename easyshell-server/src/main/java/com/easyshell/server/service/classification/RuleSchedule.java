package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

import static com.easyshell.server.service.classification.RuleModels.Frequency;
import static com.easyshell.server.service.classification.RuleModels.Schedule;

public final class RuleSchedule {
    private RuleSchedule() {}

    public static Instant nextAfter(Schedule schedule, Instant after) {
        if (schedule == null || schedule.frequency() == null || schedule.zone() == null
                || !ZoneId.getAvailableZoneIds().contains(schedule.zone()) && !"UTC".equals(schedule.zone())
                || schedule.time() == null || !schedule.time().matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw new BusinessException(400, "Invalid rule schedule");
        }
        Integer day = schedule.dayOfWeek();
        boolean weekly = schedule.frequency() == Frequency.WEEKLY;
        if (weekly ? day == null || day < 1 || day > 7 : day != null) {
            throw new BusinessException(400, "Invalid rule schedule day");
        }

        ZoneId zone = ZoneId.of(schedule.zone());
        LocalTime time = LocalTime.parse(schedule.time());
        var cron = CronExpression.parse("0 " + time.getMinute() + " " + time.getHour() + " * * "
                + (weekly ? day % 7 : "*"));
        LocalDateTime candidate = cron.next(LocalDateTime.ofInstant(after, zone));
        while (candidate != null) {
            var offsets = zone.getRules().getValidOffsets(candidate);
            // A local schedule has one slot, even in the autumn overlap. Skip nonexistent spring slots.
            if (!offsets.isEmpty()) {
                Instant occurrence = candidate.toInstant(offsets.get(0));
                if (occurrence.isAfter(after)) return occurrence;
            }
            candidate = cron.next(candidate);
        }
        throw new IllegalStateException("Rule schedule has no next occurrence");
    }
}
