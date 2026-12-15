package com.easyshell.server.common.time;

import com.easyshell.server.common.exception.BusinessException;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.TimeZone;

/** The fixed database encoding is independent of calendar schedules and viewer preferences. */
public final class StorageTime {
    private StorageTime() {}

    public static final String SETTING = "EASYSHELL_STORAGE_OFFSET";
    private static final String CONFIGURED = System.getenv(SETTING);
    public static final ZoneOffset OFFSET = parseOffset(CONFIGURED == null ? "+00:00" : CONFIGURED);

    public static boolean explicitlyConfigured() { return CONFIGURED != null; }

    public static String sqlOffset() { return OFFSET.equals(ZoneOffset.UTC) ? "+00:00" : OFFSET.getId(); }

    static ZoneOffset parseOffset(String value) {
        if (value.matches("[+-]\\d\\d:\\d\\d")) {
            try {
                var offset = ZoneOffset.of(value);
                if (offset.getTotalSeconds() > -14 * 3600 && offset.getTotalSeconds() <= 14 * 3600) return offset;
            } catch (DateTimeException invalid) {
                // Report the configuration key, not the supplied text.
            }
        }
        throw new IllegalArgumentException(SETTING + " requires a MySQL fixed offset such as +00:00");
    }

    /** Before Boot, JPA auditing, JDBC and any LocalDateTime clocks initialize. */
    public static void initialize() {
        TimeZone.setDefault(TimeZone.getTimeZone(OFFSET));
    }

    public static LocalDateTime encode(Instant value) { return LocalDateTime.ofInstant(value, OFFSET); }

    public static LocalDateTime now() { return LocalDateTime.now(OFFSET); }

    public static Instant instant(LocalDateTime value) { return value == null ? null : value.toInstant(OFFSET); }

    public static String iso(LocalDateTime value) { return value == null ? null : instant(value).toString(); }

    public static LocalDateTime parse(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return encode(OffsetDateTime.parse(text).toInstant());
        } catch (DateTimeException invalid) {
            throw new BusinessException(400, "TIME_OFFSET_REQUIRED");
        }
    }

    public record Day(LocalDateTime start, LocalDateTime end) {}

    public static Day day(Instant now, ZoneId viewer) {
        var date = now.atZone(viewer).toLocalDate();
        return new Day(encode(date.atStartOfDay(viewer).toInstant()),
                encode(date.plusDays(1).atStartOfDay(viewer).toInstant()));
    }
}
