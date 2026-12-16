package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.activity.SiteRecordReader;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Typed aggregate projection for one run. Counts and execution evidence must never be
 * reconstructed from the model's prose, snippets or the length of a page.
 */
public final class ReviewFacts {
    private static final Pattern KANA = Pattern.compile("[\\p{IsHiragana}\\p{IsKatakana}]");
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern HANGUL = Pattern.compile("\\p{IsHangul}");
    private static final Pattern CYRILLIC = Pattern.compile("\\p{IsCyrillic}");

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX", Locale.ROOT);
    private static final Pattern LABEL = Pattern.compile("[\\p{L}\\p{M}\\p{N} ._()（）#%-]{1,128}");
    private static final Pattern HOST = Pattern.compile("[\\p{L}\\p{N}._-]{1,128}");
    private static final Pattern REF = Pattern.compile("[a-z][a-z0-9_]{0,31}:[a-zA-Z0-9._-]{1,128}");
    private static final SensitiveDataFilter REDACTION = new SensitiveDataFilter();
    private static final int PREVIEW = 3;
    private static final List<String> HOST_STATES = List.of("online", "offline", "unstable", "unknown");
    private static final Map<String, String> OPERATORS = Map.of(
            "GT", ">", "GTE", "≥", "LT", "<", "LTE", "≤", "EQ", "=", "NE", "≠");

    // Only registered projection names have message keys. Never resolve a key from free text.
    private enum Domain {
        SECURITY_SCAN, SECURITY_FINDING, SECURITY_REPORT, MONITOR_PROBE, MONITOR_RUN, MONITOR_METRIC,
        MONITOR_TRIGGER, MONITOR_DELIVERY, OPS_PLAN, OPS_RULE, OPS_NOTICE, TASK, JOB, APPROVAL, WORKFLOW_RUN,
        SCHEDULE, SCHEDULE_OCCURRENCE, INSPECT_REPORT, HOST, SOFTWARE, SOFTWARE_CHANGE, CLUSTER, CLUSTER_CHANGE,
        SCRIPT, CHAT_TURN, AUDIT, MODEL_USAGE, MODEL, EXTENSION;

        private final String prefix = name().toLowerCase(Locale.ROOT);

        static Domain from(Object value) {
            for (var domain : values()) if (domain.name().equals(value)) return domain;
            return null;
        }

        boolean accepts(Object value) {
            return value instanceof String ref && ref.startsWith(prefix + ":") && REF.matcher(ref).matches()
                    && safe(ref);
        }

        boolean involvesDispatch() {
            return switch (this) {
                case SECURITY_SCAN, MONITOR_RUN, MONITOR_DELIVERY, TASK, JOB, APPROVAL, WORKFLOW_RUN,
                        SCHEDULE, SCHEDULE_OCCURRENCE, INSPECT_REPORT -> true;
                default -> false;
            };
        }
    }

    private enum Missing { VALUE, UNKNOWN }
    private record Fact(String key, List<Object> fields) {}
    private record Section(List<Fact> header, List<List<Fact>> rows) {}
    private final Set<Section> facts = new LinkedHashSet<>();
    final SiteSnapshots snapshots = new SiteSnapshots();
    private boolean hasRecords;
    private boolean partial;
    private boolean unavailable;
    private boolean ambiguous;
    private boolean dispatch;
    private boolean invalidated;

    public synchronized boolean isInvalidated() {
        return invalidated;
    }

    /** Revocation is terminal for this run, including reads that were in flight at the time. */
    public synchronized void invalidateSiteEvidence() {
        invalidated = true;
        facts.clear();
        hasRecords = partial = ambiguous = dispatch = false;
        unavailable = true;
    }

    synchronized void observe(String kind, Map<String, Object> record, String viewerZone) {
        if (invalidated || !"SITE".equals(kind) && !"DETAIL".equals(kind)) return;
        if ("AMBIGUOUS_REFERENCE".equals(record.get("status"))) {
            ambiguous = true;
            return;
        }
        Domain domain = Domain.from(record.get("domain"));
        if ("UNAVAILABLE".equals(record.get("coverage"))) {
            unavailable = true;
            if (domain != null) add("unavailable", domain);
            return;
        }
        if (domain == null && !"OPS_INCIDENT".equals(record.get("domain"))) {
            unavailable = true;
            return;
        }
        if ("SITE".equals(kind) && domain == null && incidentQueryGap(record)) return;
        partial |= incomplete(record);
        String zone = record.get("zone") instanceof String value ? value : viewerZone;
        if (zone == null) {
            unavailable = true;
            return;
        }
        try {
            var calendar = ZoneId.of(zone);
            if ("DETAIL".equals(kind)) {
                detail(domain, record, calendar);
                return;
            }
            if (domain != null && "CURRENT".equals(record.get("basis"))) {
                var asOf = time(record.get("asOf"), calendar);
                if (asOf == Missing.VALUE) partial = true;
                summary(domain, record, calendar, "snapshot", asOf);
                return;
            }
            var from = Instant.parse(String.valueOf(record.get("from"))).atZone(calendar);
            var to = Instant.parse(String.valueOf(record.get("toExclusive"))).atZone(calendar);
            if (!from.isBefore(to)) {
                unavailable = true;
                return;
            }
            var date = from.toLocalDate();
            boolean day = from.equals(date.atStartOfDay(calendar)) && to.equals(date.plusDays(1).atStartOfDay(calendar));
            var range = day ? date.toString() : "[" + TIME.format(from) + ", " + TIME.format(to) + ")";
            if (domain != null) {
                if ("STARTED_IN_PERIOD".equals(record.get("basis"))) summary(domain, record, calendar, "total", range);
                else unavailable = true;
                return;
            }
            if (!(record.get("counts") instanceof Map<?, ?> counts)) return;
            hasRecords = true;
            switch (String.valueOf(record.get("basis"))) {
                case "STARTED_IN_PERIOD" -> {
                    if (!(counts.get("started") instanceof Number started)
                            || !(counts.get("recoveredInPeriodAmongStarted") instanceof Number recovered)) return;
                    if (day && counts.get("initialInvestigationFailedAsOf") instanceof Number failed
                            && counts.get("initialInvestigationInterruptedAsOf") instanceof Number interrupted
                            && counts.get("linkedRepairAttemptsAsOf") instanceof Number attempts) {
                        scoped(record, "day", range, zone, started, recovered, failed, interrupted, attempts);
                        if (attempts.longValue() == 0 && started.longValue() > 0) add("no_attempts");
                    } else scoped(record, "window", range, zone, started, recovered);
                }
                case "ACTIVITY_IN_PERIOD" -> {
                    if (counts.get("repairAttemptsInPeriod") instanceof Number total
                            && counts.get("attemptsCreatedInPeriodVerifiedAsOf") instanceof Number passed
                            && counts.get("attemptsCreatedInPeriodFailedAsOf") instanceof Number failed
                            && counts.get("attemptsCreatedInPeriodNotVerifiedAsOf") instanceof Number unverified
                            && counts.get("attemptsCreatedInPeriodRejectedAsOf") instanceof Number rejected
                            && counts.get("attemptsCreatedInPeriodUnknownAsOf") instanceof Number unknown) {
                        scoped(record, "activity", range, zone, total, passed, failed, unverified, rejected, unknown);
                    }
                    if (counts.get("verificationsPassedInPeriod") instanceof Number verified
                            && counts.get("verifiedIncidentsInPeriod") instanceof Number incidents) {
                        add("verified", verified, incidents);
                    }
                }
                case "AFFECTED_IN_PERIOD" -> {
                    if (counts.get("affectedInPeriod") instanceof Number affected
                            && counts.get("crossDayAffected") instanceof Number previous
                            && counts.get("recoveredInPeriod") instanceof Number recovered) {
                        scoped(record, "affected", range, zone, affected, previous, recovered);
                    }
                    if (counts.get("openAtPeriodEnd") instanceof Number closing) add("closing", closing);
                }
            }
        } catch (DateTimeException invalid) {
            unavailable = true;
        }
    }

    // Host resolution and timeouts precede a usable cohort. Even apparent counts cannot establish its scope.
    private boolean incidentQueryGap(Map<String, Object> record) {
        if (!"PARTIAL".equals(record.get("coverage")) || !(record.get("missing") instanceof Map<?, ?> missing)
                || !(missing.get("total") instanceof String reason)) return false;
        switch (reason) {
            case "AMBIGUOUS_HOST" -> add(List.of(fact("ambiguous_host")), candidates(record.get("hostCandidates")));
            case "HOST_NOT_RESOLVED" -> add("unresolved_host");
            case "QUERY_TIMEOUT" -> add("timeout");
            default -> { return false; }
        }
        return true;
    }

    private static List<List<Fact>> candidates(Object value) {
        if (!(value instanceof List<?> hosts)) return List.of();
        return hosts.stream().limit(10)
                .filter(SiteRecordReader.Host.class::isInstance).map(SiteRecordReader.Host.class::cast)
                .filter(host -> positive(host.generation()) && host.id() != null && host.id().length() <= 64
                        && HOST.matcher(host.id()).matches() && safe(host.id()))
                .distinct()
                .map(host -> List.of(fact("installation", host.id(), host.generation().toString())))
                .toList();
    }

    private void detail(Domain domain, Map<String, Object> record, ZoneId zone) {
        if (domain != null && domain.accepts(record.get("ref"))) {
            var header = businessRecord(domain, record, zone, true);
            var rows = targets(domain, record, header);
            add(header, rows);
            dispatch |= domain.involvesDispatch();
        } else if (domain == null && record.get("ref") instanceof String ref && ref.matches("ops:[0-9]+")
                && record.get("repairAttempts") instanceof List<?> attempts) {
            incident(record, ref, attempts, zone);
        } else unavailable = true;
    }

    private void summary(Domain domain, Map<String, Object> record, ZoneId zone, String key, Object period) {
        var counts = record.get("counts") instanceof Map<?, ?> values ? values : Map.of();
        var gaps = record.get("missing") instanceof Map<?, ?> missing ? missing : Map.of();
        Object total = gaps.containsKey("total") ? Missing.UNKNOWN : count(counts.get("total"));
        var header = new ArrayList<Fact>();
        header.add(fact(key, domain, total, period, zone.getId()));
        scope(header, record);
        if ("ME".equals(record.get("operatorFilter"))) header.add(fact("mine"));
        else operator(header, record.get("operatorId"));
        if (positive(record.get("planId"))) header.add(fact("plan", record.get("planId").toString()));
        if (positive(record.get("probeId"))) header.add(fact("probe", record.get("probeId").toString()));
        if (record.get("statusFilter") != null) header.add(fact("filter", state(record.get("statusFilter"))));
        if (total == Missing.UNKNOWN) {
            partial = true;
            if (positive(counts.get("totalAtLeast"))) header.add(fact("at_least", counts.get("totalAtLeast")));
            switch (String.valueOf(gaps.get("total"))) {
                case "RAW_HISTORY_RETENTION_LIMIT" -> header.add(fact("retention"));
                case "HOST_NOT_RESOLVED", "AMBIGUOUS_HOST" -> header.add(fact("unresolved_host"));
                case "QUERY_TIMEOUT" -> header.add(fact("timeout"));
            }
        }
        if (domain == Domain.JOB && counts.containsKey("sendAttemptsAsOf")) {
            header.add(fact("sends", count(counts.get("sendAttemptsAsOf")), count(counts.get("receiptsAsOf")),
                    count(counts.get("successfulReceiptsAsOf"))));
        }
        if (domain == Domain.HOST && HOST_STATES.stream().anyMatch(counts::containsKey)) {
            var states = HOST_STATES.stream().map(k -> gaps.containsKey(k) ? Missing.UNKNOWN : count(counts.get(k))).toList();
            partial |= states.contains(Missing.UNKNOWN);
            header.add(fact("host_states", states.toArray()));
        }
        if (domain == Domain.MODEL_USAGE) usage(header, counts);
        if (incomplete(record)) header.add(fact("incomplete"));
        var rows = new ArrayList<List<Fact>>();
        if (record.get("items") instanceof List<?> items) {
            for (var item : items) {
                if (rows.size() == PREVIEW) break;
                if (item instanceof Map<?, ?> row && domain.accepts(row.get("ref"))
                        && (row.get("domain") == null || domain.name().equals(row.get("domain")))
                        && !"UNAVAILABLE".equals(row.get("coverage"))) {
                    rows.add(businessRecord(domain, row, zone, false));
                } else partial = true;
            }
            if (items.size() > PREVIEW || record.get("nextCursor") != null) header.add(fact("preview"));
        }
        dispatch |= domain.involvesDispatch() && (!rows.isEmpty() || record.get("statusFilter") != null);
        add(header, rows);
    }

    private List<Fact> businessRecord(Domain domain, Map<?, ?> row, ZoneId zone, boolean detail) {
        var line = new ArrayList<Fact>();
        if (detail) line.add(fact("record", domain, row.get("ref"), state(row.get("status"))));
        else line.add(fact("row", row.get("ref"), state(row.get("status"))));
        scope(line, row);
        Object id = row.get("operatedById");
        if (id == null) id = row.get("operatorId");
        operator(line, id == null ? row.get("operatedBy") : id);
        // The cohort timestamp can be admission or creation, not necessarily execution start.
        if (row.get("startedAt") != null) line.add(fact("record_time", time(row.get("startedAt"), zone)));
        else if (detail) line.add(fact("as_of", time(row.get("asOf"), zone), zone.getId()));
        if (detail) {
            if (row.containsKey("executionStartedAt")) line.add(fact("execution", time(row.get("executionStartedAt"), zone)));
            if (row.get("finishedAt") != null) line.add(fact("finished", time(row.get("finishedAt"), zone)));
            if (row.get("decidedAt") != null) line.add(fact("decision", time(row.get("decidedAt"), zone)));
            if (domain == Domain.SECURITY_SCAN && row.containsKey("targetsWithSuccessfulReceipt")) {
                line.add(fact("scan_receipts", count(row.get("targetsWithSuccessfulReceipt")), count(row.get("targetCount"))));
            }
            if (domain == Domain.MODEL_USAGE) usage(line, row);
            if (domain == Domain.HOST && row.containsKey("heartbeatState")) {
                line.add(fact("heartbeat", time(row.get("lastHeartbeatAt"), zone), state(row.get("heartbeatState"))));
            }
        }
        delivery(line, row);
        if (incomplete(row)) {
            line.add(fact("incomplete"));
            partial = true;
        }
        return line;
    }

    private static void usage(List<Fact> line, Map<?, ?> values) {
        // Known subtotals cannot substitute for complete usage when a call has no report.
        line.add(fact("tokens", count(values.get("inputTokens")), count(values.get("outputTokens"))));
    }

    private static List<List<Fact>> targets(Domain domain, Map<?, ?> record, List<Fact> header) {
        Object targets = switch (domain) {
            case TASK, SECURITY_SCAN -> record.get("targets");
            case SCHEDULE_OCCURRENCE -> record.get("waves");
            case INSPECT_REPORT -> record.get("outcomes");
            default -> null;
        };
        if (!(targets instanceof List<?> items)) return List.of();
        if (items.size() > PREVIEW) header.add(fact("preview"));
        var rows = new ArrayList<List<Fact>>();
        for (var item : items) {
            if (rows.size() == PREVIEW) break;
            if (!(item instanceof Map<?, ?> target)) continue;
            var line = new ArrayList<Fact>();
            scope(line, target);
            if (line.isEmpty()) continue;
            if (domain == Domain.TASK && Domain.JOB.accepts(target.get("jobRef"))) {
                line.add(fact("row", target.get("jobRef"), state(target.get("status"))));
            } else if (domain == Domain.SECURITY_SCAN) {
                line.add(fact("stored", state(target.get("state"))));
            } else if (target.containsKey("jobStatus")) {
                line.add(fact("stored", state(target.get("jobStatus"))));
            }
            delivery(line, target);
            rows.add(line);
        }
        return rows;
    }

    private static void delivery(List<Fact> line, Map<?, ?> row) {
        if (row.containsKey("dispatchStatus")) line.add(fact("dispatch", state(row.get("dispatchStatus"))));
        if (row.containsKey("sendStatus")) line.add(fact("send", state(row.get("sendStatus"))));
        if (row.containsKey("receiptStatus")) line.add(fact("receipt", state(row.get("receiptStatus"))));
    }

    private static boolean incomplete(Map<?, ?> row) {
        return "PARTIAL".equals(row.get("coverage")) || row.get("missing") instanceof Map<?, ?> gaps && !gaps.isEmpty();
    }

    private static boolean safe(String id) {
        return !REDACTION.isSensitiveField(id) && id.equals(REDACTION.filter(id));
    }

    private static void scope(List<Fact> line, Map<?, ?> record) {
        Object host = record.get("hostId") != null ? record.get("hostId") : record.get("host");
        if (host instanceof String id && HOST.matcher(id).matches() && safe(id)) {
            var generation = record.get("generation");
            line.add(positive(generation) ? fact("installation", id, generation.toString()) : fact("host", id));
        }
    }

    private static void operator(List<Fact> line, Object id) {
        if (positive(id)) line.add(fact("operator", id.toString()));
    }

    private static Object count(Object value) {
        if (!(value instanceof Long || value instanceof Integer)) return Missing.UNKNOWN;
        return ((Number) value).longValue() >= 0 ? value : Missing.UNKNOWN;
    }

    private static boolean positive(Object value) {
        return count(value) instanceof Number number && number.longValue() > 0;
    }

    private static Object state(Object value) {
        var code = status(value);
        return "UNKNOWN".equals(code) ? Missing.UNKNOWN : code;
    }

    private void incident(Map<String, Object> record, String ref, List<?> attempts, ZoneId zone) {
        long verified = attempts.stream().filter(a -> a instanceof Map<?, ?> attempt
                && "VERIFIED".equals(attempt.get("state"))).count();
        scoped(record, "detail", ref, status(record.get("status")), status(record.get("investigationStatus")),
                attempts.size(), verified);
        add("timeline", time(record.get("startedAt"), zone), time(record.get("recoveredAt"), zone));
        if (record.get("trigger") instanceof Map<?, ?> trigger) sample("trigger", trigger, zone);
        for (var item : attempts) {
            if (!(item instanceof Map<?, ?> attempt) || !(attempt.get("id") instanceof Number id)) continue;
            add("attempt", Long.toString(id.longValue()), time(attempt.get("createdAt"), zone),
                    label(attempt.get("operatedBy")), status(attempt.get("approvalStatus")),
                    label(attempt.get("decidedBy")), label(attempt.get("executionPrincipal")),
                    status(attempt.get("receiptStatus")), status(attempt.get("verificationStatus")));
        }
        if (record.get("currentSample") instanceof Map<?, ?> recent
                && ("FRESH".equals(recent.get("status")) || "STALE".equals(recent.get("status")))) {
            sample("latest", recent, zone);
            if ("STALE".equals(recent.get("status"))) add("stale");
        } else add("stale");
        if (record.get("relatedIncidents") instanceof List<?> related) {
            var refs = related.stream().filter(Map.class::isInstance).map(Map.class::cast)
                    .map(row -> String.valueOf(row.get("ref"))).filter(s -> s.matches("ops:[0-9]+")).limit(10).toList();
            if (!refs.isEmpty()) add("related", String.join(", ", refs));
        }
    }

    private void sample(String key, Map<?, ?> sample, ZoneId zone) {
        if (!(label(sample.get("metric")) instanceof String name)
                || !(sample.get("value") instanceof Number value) || !Double.isFinite(value.doubleValue())) return;
        String unit = label(sample.get("unit")) instanceof String text ? " " + text : "";
        var expression = name + " " + value + unit;
        String operator = OPERATORS.get(String.valueOf(sample.get("comparator")));
        if (operator != null && sample.get("threshold") instanceof Number threshold) {
            expression += " " + operator + " " + threshold + unit;
        }
        add(key, expression, time(sample.get("observedAt"), zone));
    }

    private static Object time(Object value, ZoneId zone) {
        if (value instanceof String iso) {
            try {
                return TIME.format(Instant.parse(iso).atZone(zone));
            } catch (DateTimeException ignored) {
                // Old rows without a provable offset do not establish an instant.
            }
        }
        return Missing.VALUE;
    }

    private static Object label(Object value) {
        return value instanceof String text && LABEL.matcher(text).matches() ? text : Missing.VALUE;
    }

    private static String status(Object value) {
        return value instanceof String code && code.matches("[A-Z_]{1,32}") ? code : "UNKNOWN";
    }

    private static Fact fact(String key, Object... fields) {
        return new Fact("ai.review." + key, List.of(fields));
    }

    private void scoped(Map<?, ?> record, String key, Object... fields) {
        var header = new ArrayList<Fact>();
        scope(header, record);
        header.add(fact(key, fields));
        add(header, List.of());
    }

    private void add(String key, Object... fields) {
        add(List.of(fact(key, fields)), List.of());
    }

    private void add(List<Fact> header, List<List<Fact>> rows) {
        hasRecords = true;
        if (facts.size() < 28) facts.add(new Section(header, rows));
        else partial = true;
    }

    synchronized String render(MessageSource messages, String input) {
        Locale locale = language(input);
        if (ambiguous) return messages.getMessage("ai.review.ambiguous", null, locale);
        if (!hasRecords) return messages.getMessage("ai.review.unknown", null, locale);
        var lines = new ArrayList<String>();
        for (var section : facts) {
            var text = new StringBuilder(format(section.header(), messages, locale));
            for (var row : section.rows()) text.append("\n- ").append(format(row, messages, locale));
            lines.add(text.toString());
        }
        if (dispatch) lines.add(messages.getMessage("ai.review.not_dispatch", null, locale));
        if (partial || unavailable) lines.add(messages.getMessage("ai.review.partial", null, locale));
        // A free-text outcome cannot be authenticated by screening it for numbers or success verbs.
        if (lines.isEmpty()) return messages.getMessage("ai.review.cards", null, locale);
        return String.join("\n\n", lines);
    }

    private static String format(List<Fact> line, MessageSource messages, Locale locale) {
        var parts = new ArrayList<String>();
        for (var fact : line) {
            Object[] fields = fact.fields().toArray();
            for (int i = 0; i < fields.length; i++) {
                if (fields[i] instanceof Domain d) {
                    fields[i] = messages.getMessage("ai.review.domain." + d.prefix, null, locale);
                } else if (fields[i] instanceof Missing missing) {
                    fields[i] = messages.getMessage(missing == Missing.VALUE ? "ai.review.missing"
                            : "ai.review.unknown_value", null, locale);
                }
            }
            parts.add(messages.getMessage(fact.key(), fields, locale));
        }
        return String.join(" · ", parts);
    }

    public static Locale language(String input) {
        Locale locale = LocaleContextHolder.getLocale();
        if (input == null) return locale;
        if (KANA.matcher(input).find()) return Locale.JAPANESE;
        if (HANGUL.matcher(input).find()) return Locale.KOREAN;
        if (CYRILLIC.matcher(input).find()) return Locale.forLanguageTag("ru");
        if (HAN.matcher(input).find() && !locale.getLanguage().equals("zh")) return Locale.SIMPLIFIED_CHINESE;
        return locale;
    }
}
