package com.easyshell.server.ai.activity;

import com.easyshell.server.service.DispatchProvenanceCodec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** The cohort is admissions, including unstarted investigations. Execution and receipt times are separate. */
@Component
final class SecurityScanReader extends SecurityReader {
    static final String DOMAIN = "SECURITY_SCAN";
    static final String PREFIX = "security_scan";
    static final Set<String> STATES = Set.of("PENDING", "RUNNING", "WAITING", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED");
    private static final Set<String> TYPES = Set.of("MANUAL", "SCHEDULED");
    private static final String PLAN = "CASE WHEN s.scan_type='SCHEDULED' THEN s.scheduled_task_id END";
    private final SecurityScanEvidence evidence;

    SecurityScanReader(JdbcTemplate jdbc, DispatchProvenanceCodec codec) {
        super(jdbc, DOMAIN, PREFIX, "host_security_scan s", "s.id", "s.created_at", """
                s.status,s.scan_type,s.version,s.started_at,s.finished_at,s.actor_user_id,s.scheduled_task_id,
                CASE WHEN s.ai_run_id IS NOT NULL AND s.ai_run_id<>'' THEN 1 ELSE 0 END run_recorded
                """);
        evidence = new SecurityScanEvidence(sql, codec);
    }

    @Override protected Set<String> statuses() { return STATES; }
    @Override protected Map<String, String> filters() {
        return Map.of("operatorId", "s.actor_user_id", "status", "s.status", "planId", PLAN);
    }
    @Override protected String hostCondition(boolean generation) { return targetCondition("s.id", generation); }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        item.put("title", "Security scan #" + id);
        item.put("status", code(row.getString("status"), STATES));
        String type = code(row.getString("scan_type"), TYPES);
        item.put("scanType", type);
        item.put("version", row.getLong("version"));
        item.put("admittedAt", time(row, "site_time"));
        item.put("executionStartedAt", time(row, "started_at"));
        item.put("finishedAt", time(row, "finished_at"));
        item.put("runRecorded", row.getBoolean("run_recorded"));
        // Scheduled admissions store the execution account, which can differ from the person requesting a run.
        item.put("executionPrincipal", row.getLong("actor_user_id"));
        if ("MANUAL".equals(type)) item.put("operatedBy", row.getLong("actor_user_id"));
        if ("SCHEDULED".equals(type) && row.getObject("scheduled_task_id") != null) {
            item.put("planId", row.getLong("scheduled_task_id"));
        }
        if (!detail) return;
        var missing = new LinkedHashMap<String, String>();
        evidence.add(id, item, missing);
        history(id, true, item, missing);
        item.put("reportCount", sql.queryForObject("SELECT COUNT(*) FROM host_security_report WHERE scan_id=:id",
                Map.of("id", id), Long.class));
        related(item, missing, "reports", id, "SELECT r.id,r.created_at," + SecurityReportReader.COLUMNS
                + " FROM host_security_report r WHERE r.scan_id=:id ORDER BY r.report_version DESC", (r, n) -> {
            var report = new LinkedHashMap<String, Object>();
            report.put("ref", SecurityReportReader.PREFIX + ":" + r.getLong("id"));
            report.put("createdAt", time(r, "created_at"));
            SecurityReportReader.metadata(r, report);
            return report;
        });
        incomplete(item, missing);
    }
}
