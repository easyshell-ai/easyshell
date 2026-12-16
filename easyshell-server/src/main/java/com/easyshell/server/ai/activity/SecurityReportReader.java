package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** A report is a versioned artifact. Its scan's operator need not be the account that rendered it. */
@Component
final class SecurityReportReader extends SecurityReader {
    static final String DOMAIN = "SECURITY_REPORT";
    static final String PREFIX = "security_report";
    private static final Set<String> STATES = Set.of("PENDING", "RENDERING", "READY", "FAILED", "UNKNOWN");
    static final String COLUMNS = "r.scan_id,r.report_version,r.status,r.generated_at";

    SecurityReportReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "host_security_report r", "r.id", "r.created_at", COLUMNS);
    }

    @Override protected Set<String> statuses() { return STATES; }
    @Override protected Map<String, String> filters() { return Map.of("status", "r.status"); }
    @Override protected String hostCondition(boolean generation) { return targetCondition("r.scan_id", generation); }

    static void metadata(ResultSet row, Map<String, Object> item) throws SQLException {
        String status = code(row.getString("status"), STATES);
        item.put("scanRef", SecurityScanReader.PREFIX + ":" + row.getLong("scan_id"));
        item.put("reportVersion", row.getInt("report_version"));
        item.put("status", status);
        // A render claim also writes generated_at; only READY confirms generation.
        if ("READY".equals(status)) item.put("generatedAt", time(row, "generated_at"));
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        item.put("title", "Security report #" + id + " · v" + row.getInt("report_version"));
        item.put("createdAt", time(row, "site_time"));
        metadata(row, item);
        if (!detail || !"READY".equals(item.get("status"))) return;
        var missing = new LinkedHashMap<String, String>();
        if (item.get("generatedAt") == null) missing.put("generatedAt", "NOT_RECORDED");
        // Generation audit is best-effort. A download or the original scan is not a render attribution.
        var actors = sql.queryForList("""
                SELECT DISTINCT user_id FROM audit_log WHERE resource_type='host_security_report'
                 AND resource_id=:id AND action='SECURITY_REPORT_GENERATED' AND result='success'
                 AND user_id>0 LIMIT 2
                """, Map.of("id", Long.toString(id)), Long.class);
        if (actors.size() == 1) item.put("generatedById", actors.get(0));
        else missing.put("generatedById", actors.isEmpty() ? "NOT_RECORDED" : "AMBIGUOUS_ACTOR");
        incomplete(item, missing);
    }
}
