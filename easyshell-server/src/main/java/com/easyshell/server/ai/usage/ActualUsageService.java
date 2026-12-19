package com.easyshell.server.ai.usage;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeMap;

/** Read recorded chat observations; never reservations or estimates. */
@Service
public class ActualUsageService {
    static final int MAX_ROWS = 10000;
    static final int MAX_DESCENDANT_SESSIONS = 1000;
    private static final int DESCENDANT_BATCH = 500;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public ActualUsageService(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Metrics(long recordedCalls, long calls, long unknownCalls, long unknownUsageCalls,
                          long pendingCalls, long notSentCalls, long knownInputTokens, long knownOutputTokens,
                          Long inputTokens, Long outputTokens, boolean complete) {}
    public record Bucket(String key, Metrics usage) {}
    public record Report(Instant from, Instant to, String timezone, ActualUsageQuery.GroupBy groupBy,
                         String coverage, boolean legacyChatCovered, Metrics totals, List<Bucket> items,
                         int page, int size, int totalGroups, boolean historicalChatCovered,
                         String chatCoverage, Instant firstRecordedChatAt,
                         Metrics own, Metrics descendants, int descendantSessionCount,
                         boolean includeDescendants) {}
    private record Row(LocalDateTime time, String session, String agent, String status,
                       String usageStatus, String usageJson, String configJson) {}

    @Transactional(readOnly = true)
    public Report read(ActualUsageQuery query) {
        return read(query, Map.of());
    }

    @Transactional(readOnly = true)
    public Report read(ActualUsageQuery query, Map<String, String> params) {
        var match = groupFilters(params);
        var order = groupOrder(params.getOrDefault("grid.sort", "key"));
        // JDBC timestamps are converted to UTC LocalDateTime explicitly, independent of host timezone.
        LinkedHashSet<String> scope = query.sessionId() == null ? null
                : resolveSessionScope(query.sessionId(), query.includeDescendants());
        List<Row> rows = new ArrayList<>();
        String chatSql = "SELECT started_at,session_id,agent_identity_id,outcome,input_tokens,output_tokens,provider,model "
                + "FROM ai_chat_actual_usage WHERE started_at>=? AND started_at<?";
        var chatArgs = new ArrayList<Object>();
        chatArgs.add(LocalDateTime.ofInstant(query.from(), ZoneOffset.UTC));
        chatArgs.add(LocalDateTime.ofInstant(query.to(), ZoneOffset.UTC));
        if (query.agentId() != null) { chatSql += " AND agent_identity_id=?"; chatArgs.add(query.agentId()); }
        if (scope != null) {
            chatSql += " AND session_id IN (" + placeholders(scope.size()) + ")";
            chatArgs.addAll(scope);
        }
        chatSql += " ORDER BY started_at,invocation_id LIMIT " + (MAX_ROWS + 1);
        rows.addAll(jdbc.query(chatSql, (rs, n) -> {
            String outcome = rs.getString(4);
            var usage = json.createObjectNode();
            if (rs.getObject(5) != null) usage.put("inputTokens", rs.getLong(5));
            if (rs.getObject(6) != null) usage.put("outputTokens", rs.getLong(6));
            var config = json.createObjectNode();
            config.put("provider", rs.getString(7));
            config.put("model", rs.getString(8));
            return new Row(rs.getObject(1, LocalDateTime.class), rs.getString(2), rs.getString(3),
                    "RUNNING".equals(outcome) ? "RUNNING" : "REPORTED".equals(outcome) ? "SUCCEEDED" : "UNKNOWN",
                    outcome, usage.toString(), config.toString());
        }, chatArgs.toArray()));
        if (rows.size() > MAX_ROWS) throw new BusinessException(400, "USAGE_RANGE_TOO_DENSE_NARROW_RANGE");
        var groups = new TreeMap<String, Counter>();
        var totals = new Counter();
        var own = new Counter();
        var descendants = new Counter();
        for (Row row : rows) {
            JsonNode config = parse(row.configJson());
            String model = text(config, "model");
            if (query.model() != null && !query.model().equals(model)) continue;
            String key = switch (query.groupBy()) {
                case DAY -> row.time().toLocalDate().toString();
                case MODEL -> model == null ? "UNKNOWN" : (text(config, "provider") == null
                        ? "UNKNOWN" : text(config, "provider")) + "/" + model;
                case AGENT -> row.agent() == null ? "UNKNOWN" : row.agent();
                case SESSION -> row.session();
            };
            totals.add(row);
            if (scope != null) (query.sessionId().equals(row.session()) ? own : descendants).add(row);
            groups.computeIfAbsent(key, ignored -> new Counter()).add(row);
        }
        var visible = groups.entrySet().stream().map(e -> new Bucket(e.getKey(), e.getValue().metrics()))
                .filter(match).sorted(order).toList();
        var items = visible.stream().skip((long) query.page() * query.size()).limit(query.size()).toList();
        LocalDateTime firstChat = jdbc.queryForObject("SELECT MIN(started_at) FROM ai_chat_actual_usage",
                (rs, n) -> rs.getObject(1, LocalDateTime.class));
        return new Report(query.from(), query.to(), "UTC", query.groupBy(), "RECORDED_CHAT_ONLY", false,
                totals.metrics(), items, query.page(), query.size(), visible.size(), false,
                "RECORDED_INVOCATIONS_ONLY", firstChat == null ? null : firstChat.toInstant(ZoneOffset.UTC),
                scope == null ? null : own.metrics(), scope == null ? null : descendants.metrics(),
                scope == null ? 0 : scope.size() - 1, scope != null && query.includeDescendants());
    }

    private static Comparator<Bucket> groupOrder(String key) {
        boolean descending = key.startsWith("-");
        Comparator<Bucket> order = switch (descending ? key.substring(1) : key) {
            case "key" -> Comparator.comparing(Bucket::key);
            case "inputTokens" -> Comparator.comparingLong(b -> b.usage().knownInputTokens());
            case "outputTokens" -> Comparator.comparingLong(b -> b.usage().knownOutputTokens());
            case "calls" -> Comparator.comparingLong(b -> b.usage().recordedCalls());
            case "status" -> Comparator.comparing(b -> b.usage().complete());
            default -> throw BusinessException.coded(400, "USAGE_INVALID_FILTER");
        };
        return (descending ? order.reversed() : order).thenComparing(Bucket::key);
    }

    private static Predicate<Bucket> groupFilters(Map<String, String> params) {
        Predicate<Bucket> match = b -> true;
        for (var entry : params.entrySet()) {
            if (!entry.getKey().startsWith("grid.") || entry.getKey().equals("grid.sort")) continue;
            String value = entry.getValue().strip().toLowerCase(Locale.ROOT);
            if (value.length() > 256) throw BusinessException.coded(400, "USAGE_INVALID_FILTER");
            match = match.and(switch (entry.getKey()) {
                case "grid.key", "grid.search" -> b -> b.key().toLowerCase(Locale.ROOT).contains(value);
                case "grid.key.from" -> b -> b.key().compareTo(value) >= 0;
                case "grid.key.to" -> b -> b.key().compareTo(value) < 0;
                case "grid.calls" -> b -> Long.toString(b.usage().recordedCalls()).equals(value);
                case "grid.inputTokens" -> b -> Long.toString(b.usage().knownInputTokens()).equals(value);
                case "grid.outputTokens" -> b -> Long.toString(b.usage().knownOutputTokens()).equals(value);
                case "grid.status" -> b -> Boolean.toString(b.usage().complete()).equals(value);
                default -> throw BusinessException.coded(400, "USAGE_INVALID_FILTER");
            });
        }
        return match;
    }

    /**
     * Batch-resolve the persisted delegation tree. Cycles are consumed by the visited set and a
     * hard cap prevents an unbounded tree from turning one usage query into a full scan.
     */
    private LinkedHashSet<String> resolveSessionScope(String root, boolean includeDescendants) {
        var scope = new LinkedHashSet<String>();
        scope.add(root);
        if (!includeDescendants) return scope;
        List<String> frontier = List.of(root);
        while (!frontier.isEmpty()) {
            List<String> next = new ArrayList<>();
            for (int start = 0; start < frontier.size(); start += DESCENDANT_BATCH) {
                List<String> batch = frontier.subList(start, Math.min(frontier.size(), start + DESCENDANT_BATCH));
                List<String> children = jdbc.query(
                        "SELECT id FROM ai_chat_session WHERE parent_session_id IN (" + placeholders(batch.size()) + ")",
                        (rs, n) -> rs.getString(1), batch.toArray());
                for (String id : children) {
                    if (id != null && scope.add(id)) next.add(id);
                }
            }
            if (scope.size() > MAX_DESCENDANT_SESSIONS + 1)
                throw new BusinessException(400, "USAGE_DESCENDANT_LIMIT");
            frontier = next;
        }
        return scope;
    }

    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    private JsonNode parse(String value) {
        try { return value == null ? null : json.readTree(value); }
        catch (java.io.IOException invalid) { return null; }
    }
    private static String text(JsonNode node, String field) {
        return node != null && node.path(field).isTextual() && !node.path(field).asText().isBlank()
                ? node.path(field).asText() : null;
    }
    private final class Counter {
        long recorded, calls, unknownCalls, unknownUsage, pending, notSent, input, output;
        void add(Row row) {
            recorded++;
            if ("NOT_SENT".equals(row.usageStatus())) { notSent++; return; }
            if ("QUEUED".equals(row.status()) || "RUNNING".equals(row.status())) { pending++; return; }
            JsonNode usage = parse(row.usageJson());
            boolean reported = "REPORTED".equals(row.usageStatus());
            if (reported || "SUCCEEDED".equals(row.status())) calls++;
            else unknownCalls++;
            if (reported && validTokens(usage, "inputTokens") && validTokens(usage, "outputTokens")) {
                input = Math.addExact(input, usage.path("inputTokens").longValue());
                output = Math.addExact(output, usage.path("outputTokens").longValue());
            } else unknownUsage++;
        }
        Metrics metrics() {
            boolean complete = unknownUsage == 0 && pending == 0;
            return new Metrics(recorded, calls, unknownCalls, unknownUsage, pending, notSent, input, output,
                    complete ? input : null, complete ? output : null, complete);
        }
    }
    private static boolean validTokens(JsonNode usage, String field) {
        return usage != null && usage.path(field).isIntegralNumber() && usage.path(field).canConvertToLong()
                && usage.path(field).longValue() >= 0;
    }
}
