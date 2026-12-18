package com.easyshell.server.common.time;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Instant;
import java.time.ZoneOffset;

/** Request context is consulted only for user-facing calendar aggregates. */
public final class ViewerTime {
    private ViewerTime() {}

    public static StorageTime.Day today() {
        var context = RequestContextHolder.getRequestAttributes();
        String zone = context instanceof ServletRequestAttributes attributes
                ? attributes.getRequest().getHeader("X-Time-Zone") : null;
        return StorageTime.day(Instant.now(), zone == null ? ZoneOffset.UTC : ScheduleCalendar.region(zone));
    }
}
