package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Shared report metadata. Execution, postprocessing and per-target receipts have independent outcomes. */
@Component
final class InspectReportReader extends JdbcSiteReader {
    static final String DOMAIN = "INSPECT_REPORT";
    static final String PREFIX = "inspect_report";
    static final Set<String> STATUSES = Set.of("PENDING_CONFIRMATION", "RUNNING", "UNKNOWN", "REJECTED", "EXPIRED",
            "BLOCKED", "INVALID", "FAILED", "SUCCESS", "PARTIAL");
    private static final Set<String> POSTPROCESS = Set.of("PENDING", "PROCESSING_UNKNOWN", "NOTIFICATION_UNKNOWN",
            "FAILED_UNKNOWN", "DECISION_UNKNOWN", "COMPLETED_DELIVERED", "COMPLETED_NOTIFICATION_PARTIAL", "COMPLETED_NOTIFICATION_FAILED",
            "COMPLETED_SKIPPED", "ANALYSIS_FAILED_NOTIFY_DELIVERED", "ANALYSIS_FAILED_NOTIFY_PARTIAL",
            "ANALYSIS_FAILED_NOTIFY_FAILED", "ANALYSIS_FAILED_NOTIFY_SKIPPED", "ANALYSIS_FAILED_NOTIFY_UNKNOWN");
    private static final String STATUS = "CASE WHEN UPPER(r.status) IN ('" + String.join("','", STATUSES)
            + "') THEN UPPER(r.status) ELSE 'UNKNOWN' END";
    private static final String FROM = """
            ai_inspect_report r
            LEFT JOIN ai_inspect_report_task_binding b ON b.report_id=r.id
              AND b.task_id=COALESCE(r.execution_task_id,r.pending_task_id)
            LEFT JOIN task t ON t.id=b.task_id AND t.created_by=r.created_by AND t.source='scheduled'
            LEFT JOIN task_target_snapshot s ON s.task_id=t.id AND
            """ + ScheduleOutcomes.SNAPSHOT;

    InspectReportReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, FROM, "r.id", "r.created_at", """
                r.scheduled_task_id, r.created_by, UPPER(r.task_type) AS task_kind,
                UPPER(r.postprocess_state) AS postprocess, s.task_id AS bound_task, s.target_count,
                t.created_by AS principal_id, CASE WHEN r.execution_task_id IS NULL THEN FALSE ELSE TRUE END AS execution_bound,
                """ + STATUS + " AS report_status");
    }

    @Override protected Set<String> statuses() { return STATUSES; }
    @Override protected String condition() { return "r.created_at IS NULL OR r.created_at<=:asOf"; }

    @Override
    protected Map<String, String> filters() {
        return Map.of("planId", "r.scheduled_task_id", "operatorId", "t.created_by", "status", STATUS);
    }

    @Override protected String hostCondition(boolean generation) { return ScheduleOutcomes.hostCondition(generation); }

    @Override
    protected Map<String, String> missing(SiteQuery query) {
        // Undated legacy reports can be read by ID but cannot be assigned to a calendar window.
        String scope = " WHERE r.created_at IS NULL";
        var args = new MapSqlParameterSource();
        if (query.planId() != null) {
            scope += " AND r.scheduled_task_id=:planId";
            args.addValue("planId", query.planId());
        }
        if (query.status() != null) {
            scope += " AND (" + STATUS + ")=:status";
            args.addValue("status", query.status());
        }
        if (query.operatorId() != null) {
            scope += " AND t.created_by=:operatorId";
            args.addValue("operatorId", query.operatorId());
        }
        if (query.host() != null) {
            scope += " AND " + hostCondition(query.generation() != null);
            args.addValue("host", query.host()).addValue("generation", query.generation());
        }
        String source = query.operatorId() == null && query.host() == null ? "ai_inspect_report r" : FROM;
        return sql.queryForList("SELECT r.id FROM " + source + scope + " LIMIT 1", args, Long.class).isEmpty()
                ? Map.of() : Map.of("startedAt", "CREATION_TIME_NOT_RECORDED");
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String postprocess = row.getString("postprocess");
        String status = code(row.getString("report_status"), STATUSES);
        item.put("title", "Inspection report #" + row.getLong("site_id"));
        item.put("planId", row.getObject("scheduled_task_id", Long.class));
        item.put("status", status);
        item.put("taskType", code(row.getString("task_kind"), ScheduleReader.TASK_TYPES));
        item.put("createdBy", row.getObject("created_by", Long.class));
        ScheduleOutcomes.principal(row, item);
        item.put("postprocessStatus", postprocess == null ? "NOT_RECORDED" : code(postprocess, POSTPROCESS));
        item.put("targetCount", row.getObject("target_count", Integer.class));
        if (!detail) return;
        var missing = new LinkedHashMap<String, String>();
        if (!item.containsKey("startedAt")) missing.put("startedAt", "CREATION_TIME_NOT_RECORDED");
        if ("UNKNOWN".equals(status)) missing.put("status", "REPORT_OUTCOME_UNKNOWN");
        if (!item.containsKey("executionPrincipal")) missing.put("executionPrincipal", "EXECUTION_BINDING_NOT_RECORDED");
        String task = row.getString("bound_task");
        if (task == null) {
            missing.put("targetCount", "TARGET_SNAPSHOT_NOT_RECORDED");
            missing.put("outcomes", "EXECUTION_BINDING_NOT_RECORDED");
        } else if (row.getBoolean("execution_bound")) {
            item.put("targetBasis", "EXECUTION");
            ScheduleOutcomes.report(sql, task, row.getInt("target_count"), item, missing);
        } else {
            item.put("targetBasis", "PENDING_CONFIRMATION");
        }
        ScheduleOutcomes.partial(item, missing);
    }
}
