package com.easyshell.server.ai.activity;

import com.easyshell.server.common.exception.BusinessException;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Canonical criteria are also the identity of a paging request. */
public record SiteQuery(String domain, Basis basis, Period period, ZoneId zone, Operator operatorFilter,
                        Long operatorId, String host, Long generation, Long planId, Long probeId,
                        String status, Group groupBy, int limit) {
    public enum Basis { STARTED_IN_PERIOD, ACTIVITY_IN_PERIOD, AFFECTED_IN_PERIOD, CURRENT }
    public enum Operator { ALL, SELF, SPECIFIC }
    public enum Group { NONE, INVESTIGATION_STATUS }
    public enum Kind { TODAY, YESTERDAY, DATE, RANGE, LAST_24_HOURS }
    public record Period(Kind kind, LocalDate start, LocalDate endExclusive) {}
    public record Window(Instant from, Instant toExclusive) {}

    private static final Set<String> FIELDS = Set.of("domains", "domain", "basis", "period", "zone", "operatorFilter",
            "operatorId", "host", "generation", "planId", "probeId", "status", "groupBy", "limit", "cursor");
    private static final Set<String> ZONES = ZoneId.getAvailableZoneIds();

    static SiteQuery parse(Map<String, Object> input, String viewerZone, long actor) {
        if (input == null || !FIELDS.containsAll(input.keySet()) || input.values().stream().anyMatch(v -> v == null)) {
            throw invalid("FIELDS");
        }
        String domain = text(input.getOrDefault("domain", "OPS_INCIDENT"));
        if (input.containsKey("domains")) {
            if (input.containsKey("domain") || !(input.get("domains") instanceof List<?> list) || list.size() != 1) {
                throw invalid("DOMAIN");
            }
            domain = text(list.get(0));
        }
        String zone = text(input.getOrDefault("zone", viewerZone));
        if (!ZONES.contains(zone)) throw invalid("ZONE");
        var basis = value(Basis.class, input.getOrDefault("basis", "STARTED_IN_PERIOD"));
        var group = value(Group.class, input.getOrDefault("groupBy", "NONE"));
        var filter = input.getOrDefault("operatorFilter", "ALL");
        var operator = "ME".equals(filter) ? Operator.SELF : value(Operator.class, filter);
        Long operatorId = number(input.get("operatorId"));
        if ((operator == Operator.SPECIFIC) != (operatorId != null)) throw invalid("OPERATOR");
        if (operator == Operator.SELF) operatorId = actor;
        String host = optional(input.get("host"));
        if (host != null && !host.matches("[\\p{L}\\p{N}._-]{1,128}")) throw invalid("HOST");
        Long generation = number(input.get("generation"));
        if (host == null && generation != null) throw invalid("GENERATION");
        long limit = number(input.getOrDefault("limit", 10));
        if (limit > 50) throw invalid("LIMIT");
        if (basis == Basis.CURRENT && input.containsKey("period")) throw invalid("PERIOD");
        var period = basis == Basis.CURRENT ? null : period(input.getOrDefault("period", Map.of("kind", "YESTERDAY")));
        return new SiteQuery(domain, basis, period,
                ZoneId.of(zone), operator, operatorId, host, generation, number(input.get("planId")),
                number(input.get("probeId")), optional(input.get("status")), group, (int) limit);
    }

    SiteQuery resolved(SiteRecordReader.Host target) {
        return new SiteQuery(domain, basis, period, zone, operatorFilter, operatorId, target.id(), target.generation(),
                planId, probeId, status, groupBy, limit);
    }

    private static Period period(Object input) {
        if (!(input instanceof Map<?, ?> p)) throw invalid("PERIOD");
        var kind = value(Kind.class, p.get("kind"));
        try {
            if (kind == Kind.DATE && p.size() == 2) {
                LocalDate start = date(p.get("date"));
                return new Period(kind, start, start.plusDays(1));
            }
            if (kind == Kind.RANGE && p.size() == 3) {
                var start = date(p.get("from"));
                var end = date(p.get("toExclusive"));
                if (start.isBefore(end) && ChronoUnit.DAYS.between(start, end) <= 31) return new Period(kind, start, end);
            }
            if (kind != Kind.RANGE && kind != Kind.DATE && p.size() == 1) return new Period(kind, null, null);
        } catch (DateTimeException ignored) {
            // Do not echo arbitrary input in validation errors.
        }
        throw invalid("PERIOD");
    }

    private static LocalDate date(Object raw) {
        String date = text(raw);
        if (!date.matches("[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}")) throw invalid("DATE");
        return LocalDate.parse(date);
    }

    Window resolve(Instant now) {
        if (basis == Basis.CURRENT) return null;
        if (period.kind == Kind.LAST_24_HOURS) return new Window(now.minus(Duration.ofHours(24)), now);
        var today = now.atZone(zone).toLocalDate();
        var start = switch (period.kind) {
            case TODAY -> today;
            case YESTERDAY -> today.minusDays(1);
            default -> period.start;
        };
        var end = period.endExclusive == null ? start.plusDays(1) : period.endExclusive;
        var window = new Window(start.atStartOfDay(zone).toInstant(), end.atStartOfDay(zone).toInstant());
        if (!window.from.isBefore(window.toExclusive) || window.from.isAfter(now)) throw invalid("PERIOD");
        return window;
    }

    private static Long number(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Integer || raw instanceof Long) {
            long value = ((Number) raw).longValue();
            if (value > 0) return value;
        }
        throw invalid("NUMBER");
    }

    private static <E extends Enum<E>> E value(Class<E> type, Object raw) {
        try {
            return Enum.valueOf(type, text(raw));
        } catch (IllegalArgumentException ignored) {
            throw invalid(type.getSimpleName());
        }
    }

    private static String optional(Object value) { return value == null ? null : text(value); }

    static String text(Object value) {
        if (value instanceof String s && !s.isBlank() && s.length() <= 128 && s.equals(s.strip())
                && s.chars().noneMatch(Character::isISOControl)) return s;
        throw invalid("VALUE");
    }

    public static BusinessException invalid(String field) {
        return new BusinessException(400, "INVALID_SITE_QUERY_" + field);
    }
}
