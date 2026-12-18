package com.easyshell.server.ai.activity;

import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Shared monitor projections never contain a target, address, channel, free-form name or host identifier. */
abstract class MonitorReader extends JdbcSiteReader {
    static final Set<String> KINDS = Set.of("PING", "TCP", "HTTP", "BANDWIDTH", "SHELL", "HEARTBEAT", "CLUSTER");
    static final Set<String> MODES = Set.of("LEGACY", "SHADOW", "ACTIVE");
    static final Set<String> COMPARATORS = Set.of("GT", "GTE", "LT", "LTE", "EQ", "NE");
    static final Set<String> CHANGES = Set.of("CREATE", "UPDATE", "ENABLE", "DISABLE", "DELETE", "LOCK", "UNLOCK",
            "ROLLBACK", "REPLACE_CONDITION", "REBIND", "REACTIVATE", "OUT_OF_SCOPE", "RETIRE", "WAKE_RESTORE",
            "WAKE_SUPPRESS", "WAKE_UNLINK", "ADOPT_SHADOW", "ADOPT_CUTOVER", "ADOPT_ROLLBACK", "ADOPT_FREEZE");
    private static final Set<String> METRICS = Set.of("status_code", "response_ms", "body_bytes", "success_percent",
            "connect_ms_avg", "connect_ms_max", "packet_loss_percent", "rtt_min_ms", "rtt_avg_ms", "rtt_max_ms",
            "mbps", "bytes", "duration_ms", "cpu_percent", "memory_percent", "value");
    private static final Set<String> UNITS = Set.of("%", "code", "ms", "bytes", "Mbps", "GiB", "s", "count", "");
    private static final Pattern ADDRESS = Pattern.compile("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");
    private static final int PREVIEW = 16;
    static final String PREVIEW_LIMIT = " LIMIT " + (PREVIEW + 1);
    private final String eventTime;

    MonitorReader(JdbcTemplate jdbc, String domain, String prefix, String from, String id, String timestamp, String columns) {
        super(jdbc, domain, prefix, from, id, timestamp, columns);
        this.eventTime = timestamp;
    }

    @Override protected String condition() {
        return eventTime == null ? "1=1" : eventTime + "<=:asOf";
    }

    @Override public List<Host> resolveHost(SiteReadContext context, SiteQuery query) {
        String id = query.host();
        if (label(id) == null || id.length() > 64 || ADDRESS.matcher(id).find()) throw SiteQuery.invalid("HOST");
        return List.of(new Host(id, query.generation()));
    }

    /** Compare the recorded identity byte-for-byte even under a case-insensitive site collation. */
    static String host(String agent, String version, boolean generation) {
        return agent + "=:host AND CAST(" + agent + " AS BINARY(256))=CAST(:host AS BINARY(256))"
                + (generation ? " AND " + version + "=:generation" : "");
    }

    static void operator(Map<String, Object> item, Long actor, String role) {
        if (actor != null) {
            item.put("operatedBy", actor);
            item.put("operatorRole", role);
        }
    }

    static void metric(Map<String, Object> item, String key, String unit) {
        item.put("metric", code(key, METRICS));
        if (unit != null && UNITS.contains(unit)) item.put("unit", unit);
    }

    static Double finite(Double number) {
        return number != null && Double.isFinite(number) ? number : null;
    }

    static Double number(JsonNode value) {
        return value.isNumber() ? finite(value.doubleValue()) : null;
    }

    static boolean matches(JsonNode id, Object expected) {
        return id.isIntegralNumber() && id.canConvertToLong() && Long.valueOf(id.longValue()).equals(expected);
    }

    static JsonNode parse(ObjectMapper json, String bounded) {
        if (bounded != null) {
            try {
                var value = json.readTree(bounded);
                if (value != null && value.isObject()) return value;
            } catch (JsonProcessingException malformed) {
                // The exception may contain a fragment of the private source.
            }
        }
        return MissingNode.getInstance();
    }

    static Map<String, Object> change(ResultSet row, int index) throws SQLException {
        return Map.of("version", row.getLong("version"), "action", code(row.getString("action"), CHANGES),
                "operatedBy", row.getLong("actor_id"), "changedAt", time(row, "changed_at"));
    }

    static final class Detail {
        private final Map<String, Object> item;
        private final Map<String, String> gaps = new LinkedHashMap<>();

        Detail(Map<String, Object> item) { this.item = item; }

        void missing(String field, String reason) {
            item.put("coverage", "PARTIAL");
            gaps.put(field, reason);
            item.put("missing", gaps);
        }

        void related(String field, List<?> rows) {
            if (rows.size() > PREVIEW) missing(field, "PREVIEW_LIMIT");
            item.put(field, rows.size() > PREVIEW ? rows.subList(0, PREVIEW) : rows);
        }
    }

    /** Compare the inclusive loss bounds with exactly the event window read in this snapshot. */
    abstract static class Retained extends MonitorReader {
        Retained(JdbcTemplate jdbc, String domain, String prefix, String from, String id, String timestamp, String columns) {
            super(jdbc, domain, prefix, from, id, timestamp, columns);
        }

        @Override public Page search(SiteReadContext context, SiteQuery query, SiteQuery.Window window, Position after) {
            var page = super.search(context, query, window, after);
            var args = new LinkedHashMap<String, Object>();
            args.put("lo", StorageTime.encode(window.from()));
            args.put("hi", StorageTime.encode(window.toExclusive()));
            args.put("now", StorageTime.encode(context.asOf()));
            String probe = "";
            if (query.probeId() != null) {
                probe = " AND p.id=:probe";
                args.put("probe", query.probeId());
            }
            // A current host, operator or status cannot establish the identity of a deleted row.
            String overlap = switch (domain()) {
                case MonitorRunReader.DOMAIN -> "p.raw_run_pruned_through>=:lo AND p.raw_run_pruned_from<:hi"
                        + " AND p.raw_run_pruned_from<=:now";
                case MonitorMetricReader.DOMAIN -> "p.raw_metric_pruned_through>=:lo AND p.raw_metric_pruned_from<:hi"
                        + " AND p.raw_metric_pruned_from<=:now";
                default -> throw new IllegalStateException("No raw monitor history bounds for " + domain());
            };
            var risk = sql.query("SELECT p.id FROM monitor_probe p WHERE " + overlap + probe + " LIMIT 1",
                    args, (rs, n) -> rs.getLong(1));
            if (risk.isEmpty()) return page;
            var counts = new LinkedHashMap<>(page.counts());
            counts.put("totalAtLeast", counts.get("total"));
            counts.put("total", null);
            return new Page(counts, page.items(), page.next(), Map.of("total", "RAW_HISTORY_RETENTION_LIMIT"));
        }
    }
}
