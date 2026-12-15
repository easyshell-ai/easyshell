package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.ScheduleCalendar;

import java.time.Instant;
import java.time.LocalTime;

import static com.easyshell.server.service.classification.RuleModels.Frequency;
import static com.easyshell.server.service.classification.RuleModels.Schedule;

public final class RuleSchedule {
    private RuleSchedule() {}

    public static Instant nextAfter(Schedule schedule, Instant after) {
        if (schedule == null || schedule.frequency() == null || schedule.zone() == null
                || schedule.time() == null || !schedule.time().matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw new BusinessException(400, "Invalid rule schedule");
        }
        Integer day = schedule.dayOfWeek();
        boolean weekly = schedule.frequency() == Frequency.WEEKLY;
        if (weekly ? day == null || day < 1 || day > 7 : day != null) {
            throw new BusinessException(400, "Invalid rule schedule day");
        }

        LocalTime time = LocalTime.parse(schedule.time());
        String cron = "0 " + time.getMinute() + " " + time.getHour() + " * * " + (weekly ? day % 7 : "*");
        String zone = ScheduleCalendar.region(schedule.zone()).getId();
        return ScheduleCalendar.parse(cron, zone, schedule.overlapPolicy()).next(after);
    }
}
