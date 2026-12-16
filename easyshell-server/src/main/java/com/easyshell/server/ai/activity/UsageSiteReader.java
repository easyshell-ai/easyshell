package com.easyshell.server.ai.activity;

import com.easyshell.server.common.time.StorageTime;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Counts recorded chat observations, including pending and not-sent rows, never reservations. */
@Component
final class UsageSiteReader extends JdbcSiteReader {
    private static final String DOMAIN = "MODEL_USAGE";
    private static final String PREFIX = "model_usage";
    private static final Set<String> STATES = Set.of("REPORTED", "UNKNOWN", "RUNNING", "NOT_SENT");
    // JdbcActualUsageRecorder always writes UTC DATETIME, even with a non-UTC storage clock.
    private static final String START = StorageTime.OFFSET.getTotalSeconds() == 0 ? "u.started_at"
            : "TIMESTAMPADD(SECOND," + StorageTime.OFFSET.getTotalSeconds() + ",u.started_at)";

    UsageSiteReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "ai_chat_actual_usage u", invocationRef(jdbc), START,
                "u.outcome, u.input_tokens, u.output_tokens");
    }

    // Invocation IDs are arbitrary strings, including legacy values and "chat:<uuid>".
    private static String invocationRef(JdbcTemplate jdbc) {
        return jdbc.execute((ConnectionCallback<String>) connection ->
                "H2".equals(connection.getMetaData().getDatabaseProductName())
                        ? "LOWER(RAWTOHEX(HASH('SHA-256',STRINGTOUTF8(u.invocation_id))))"
                        : "LOWER(SHA2(u.invocation_id,256))");
    }

    @Override protected boolean textualId() { return true; }
    @Override protected String condition() { return START + "<=:asOf"; }
    @Override protected Set<String> statuses() { return STATES; }
    @Override protected Map<String, String> filters() { return Map.of("status", "u.outcome"); }

    @Override
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return sql.queryForObject("""
                SELECT COUNT(*) AS total,
                       COUNT(CASE WHEN u.outcome='REPORTED' THEN 1 END) AS reported,
                       COUNT(CASE WHEN u.outcome='RUNNING' THEN 1 END) AS running,
                       COUNT(CASE WHEN u.outcome='UNKNOWN' THEN 1 END) AS unknown_calls,
                       COUNT(CASE WHEN u.outcome='NOT_SENT' THEN 1 END) AS not_sent,
                       COALESCE(SUM(u.input_tokens),0) AS input_sum,
                       COALESCE(SUM(u.output_tokens),0) AS output_sum
                """ + scopedFrom, params, (rs, index) -> {
            var totals = new LinkedHashMap<String, Long>();
            totals.put("total", rs.getLong("total"));
            totals.put("reported", rs.getLong("reported"));
            totals.put("running", rs.getLong("running"));
            totals.put("unknown", rs.getLong("unknown_calls"));
            totals.put("notSent", rs.getLong("not_sent"));
            boolean complete = totals.get("running") == 0 && totals.get("unknown") == 0;
            Long input = sum(rs, "input_sum");
            Long output = sum(rs, "output_sum");
            totals.put("knownInputTokens", input);
            totals.put("knownOutputTokens", output);
            totals.put("inputTokens", complete ? input : null);
            totals.put("outputTokens", complete ? output : null);
            return totals;
        });
    }

    private static Long sum(ResultSet row, String column) throws SQLException {
        try {
            return row.getBigDecimal(column).longValueExact();
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    @Override
    public Page search(SiteReadContext context, SiteQuery query, SiteQuery.Window window, Position after) {
        // Counting the calls used to answer this question would invalidate every same-day review.
        // Re-read earlier calls live so that late reports and withdrawals still change the evidence.
        if (context.turnAnchor() != null && context.turnAnchor().isBefore(window.toExclusive())) {
            window = new SiteQuery.Window(window.from(), context.turnAnchor());
        }
        Page page = super.search(context, query, window, after);
        var missing = new LinkedHashMap<String, String>();
        missing.put("history", "RECORDED_CHAT_ONLY");
        coverage(page.counts(), missing, "inputTokens", "knownInputTokens");
        coverage(page.counts(), missing, "outputTokens", "knownOutputTokens");
        return new Page(page.counts(), page.items(), page.next(), missing);
    }

    private static void coverage(Map<String, Long> counts, Map<String, String> missing, String total, String known) {
        if (counts.get(known) == null) {
            missing.put(known, "OVERFLOW");
            missing.put(total, "OVERFLOW");
        } else if (counts.get(total) == null) {
            missing.put(total, "USAGE_NOT_REPORTED");
        }
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String outcome = code(row.getString("outcome"), STATES);
        item.put("title", "Chat usage #" + row.getString("site_id").substring(0, 12));
        item.put("status", outcome);
        if ("REPORTED".equals(outcome)) {
            item.put("inputTokens", row.getLong("input_tokens"));
            item.put("outputTokens", row.getLong("output_tokens"));
        } else {
            String reason = "NOT_SENT".equals(outcome) ? "NOT_SENT" : "USAGE_NOT_REPORTED";
            item.put("coverage", "PARTIAL");
            item.put("missing", Map.of("inputTokens", reason, "outputTokens", reason));
        }
    }
}
