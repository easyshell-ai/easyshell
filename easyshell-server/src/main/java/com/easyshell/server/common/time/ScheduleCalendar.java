package com.easyshell.server.common.time;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.scheduling.support.CronExpression;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** A calendar belongs to a definition. Neither the viewer nor the target selects its zone at run time. */
public record ScheduleCalendar(CronExpression expression, ZoneId zone, Overlap overlap) {
    public enum Overlap { FIRST, BOTH }

    public record Moment(Instant instant, String local, String offset) {}

    private static final List<String> REGIONS = ZoneId.getAvailableZoneIds().stream().sorted().toList();
    private static final Set<String> ZONES = Set.copyOf(REGIONS);

    public static List<String> regions() { return REGIONS; }

    public static ZoneId region(String value) {
        String name = value == null ? "" : value.trim();
        if (!ZONES.contains(name)) throw new BusinessException(400, "SCHEDULE_TIME_ZONE_INVALID");
        return ZoneId.of(name);
    }

    /** Older security definitions also accepted ZoneId offsets. Never substitute the server zone. */
    public static ZoneId storedZone(String value) {
        try {
            return ZoneId.of(value == null ? "" : value.trim());
        } catch (DateTimeException invalid) {
            throw new BusinessException(400, "SCHEDULE_TIME_ZONE_INVALID");
        }
    }

    private static String syntax(String cron) {
        if (cron == null || cron.isBlank() || cron.length() > 64) throw invalid();
        return cron.trim().replace('?', '*');
    }

    public static String normalize(String cron) {
        String value = syntax(cron);
        if (!CronExpression.isValidExpression(value)) throw invalid();
        return value;
    }

    public static ScheduleCalendar parse(String cron, String zone, Overlap overlap) {
        try {
            return new ScheduleCalendar(CronExpression.parse(syntax(cron)), storedZone(zone),
                    overlap == null ? Overlap.FIRST : overlap);
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    public Instant next(Instant after) {
        // Cron advances calendar fields. Advancing a zoned hour instead can skip valid minutes
        // on either side of a transition that does not occur on an hour boundary.
        var rules = zone.getRules();
        var start = after.atZone(zone);
        var wall = start.toLocalDateTime();
        var candidate = expression.next(wall);
        var fold = rules.getTransition(wall);
        if (fold != null && overlap == Overlap.BOTH && start.getOffset().equals(fold.getOffsetBefore())
                && (candidate == null || !candidate.isBefore(fold.getDateTimeBefore()))) {
            // The first pass is exhausted. The next instant may have an earlier wall time.
            candidate = atOrAfter(fold.getDateTimeAfter());
        }
        // Bound expressions that only ever match gaps (e.g. the second Sunday in March at 02:30).
        for (int skipped = 0; candidate != null && skipped < 400; skipped++) {
            for (var offset : rules.getValidOffsets(candidate)) {
                Instant instant = candidate.toInstant(offset);
                if (instant.isAfter(after)) return instant;
                if (overlap != Overlap.BOTH) break;
            }
            var transition = rules.getTransition(candidate);
            if (transition == null) throw invalid();
            // Skip the whole missing interval or the second pass of a FIRST-only schedule.
            candidate = atOrAfter(transition.isGap() ? transition.getDateTimeAfter() : transition.getDateTimeBefore());
        }
        throw invalid();
    }

    private LocalDateTime atOrAfter(LocalDateTime wall) {
        return expression.next(wall.minusNanos(1));
    }

    public List<Moment> preview(Instant after) {
        var moments = new ArrayList<Moment>(3);
        for (int i = 0; i < 3; i++) {
            after = next(after);
            var local = after.atZone(zone);
            moments.add(new Moment(after, local.toLocalDateTime().toString(), local.getOffset().getId()));
        }
        return moments;
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "CRON_EXPRESSION_INVALID");
    }
}
