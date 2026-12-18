package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static com.easyshell.server.ai.activity.TaskEvidence.DETAIL_LIMIT;

/** One dispatched task, regardless of the number of targets, jobs or receipts. */
@Component
final class TaskSiteReader extends JdbcSiteReader {
    private static final String DOMAIN = "TASK";
    private static final String PREFIX = "task";
    private static final Set<String> STATUSES = Set.of("PENDING", "RUNNING", "SUCCEEDED", "PARTIAL_SUCCESS",
            "FAILED", "CANCELLED", "UNKNOWN");
    private static final String STATUS = """
            CASE t.status WHEN 0 THEN 'PENDING' WHEN 1 THEN 'RUNNING' WHEN 2 THEN 'SUCCEEDED'
              WHEN 3 THEN 'PARTIAL_SUCCESS' WHEN 4 THEN 'FAILED' WHEN 5 THEN 'CANCELLED' ELSE 'UNKNOWN' END
            """;

    TaskSiteReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "task t" + TaskEvidence.TARGETS + """
                 LEFT JOIN dispatch_confirmation c ON c.dispatched_task_id=t.id AND c.status='approved'
                        AND c.consumed_at IS NOT NULL AND c.submitted_by=t.created_by AND c.decided_by=c.submitted_by
                """, "t.id", "t.started_at", STATUS + """
                 AS task_status, t.created_by AS operator_id, UPPER(REPLACE(t.source,'-','_')) AS source_kind,
                 t.finished_at, t.script_id, UPPER(t.risk_level) AS risk_level, s.target_count,
                 c.decided_by, c.decided_at
                """);
    }

    @Override protected boolean textualId() { return true; }
    @Override protected String condition() { return TaskEvidence.EXECUTION; }
    @Override protected Set<String> statuses() { return STATUSES; }
    @Override protected Map<String, String> filters() { return Map.of("status", STATUS, "operatorId", "t.created_by"); }

    @Override
    protected String hostCondition(boolean generation) {
        return TaskEvidence.snapshotTarget(generation);
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String id = row.getString("site_id");
        item.put("title", "Task #" + id);
        item.put("status", code(row.getString("task_status"), STATUSES));
        item.put("finishedAt", time(row, "finished_at"));
        TaskEvidence.operator(row, item, "EXECUTION_PRINCIPAL");
        TaskEvidence.source(row, item);
        Integer targets = row.getObject("target_count", Integer.class);
        item.put("targetCount", targets);
        item.put("targetSnapshot", targets == null ? "UNAVAILABLE" : "COMPLETE");
        if (!detail) return;
        if (row.getLong("script_id") > 0) item.put("scriptId", row.getLong("script_id"));
        if (row.getString("risk_level") != null) item.put("riskLevel", code(row.getString("risk_level"), TaskEvidence.RISKS));
        if (row.getLong("decided_by") > 0) {
            item.put("approvedBy", row.getLong("decided_by"));
            item.put("decidedAt", time(row, "decided_at"));
        }
        var missing = new LinkedHashMap<String, String>();
        if (targets == null) {
            missing.put("targets", "TARGET_SNAPSHOT_UNAVAILABLE");
        } else {
            targets(id, targets, item, missing);
            workflow(id, item, missing);
        }
        TaskEvidence.coverage(item, missing);
    }

    private void targets(String task, int expected, Map<String, Object> item, Map<String, String> missing) {
        var rows = sql.query("""
                SELECT i.agent_id, i.generation, j.id AS job_id, j.started_at AS job_started_at,
                """ + JobSiteReader.RECEIPT_COLUMNS + """
                  FROM task_target_snapshot_item i
                  LEFT JOIN job j ON j.task_id=i.task_id AND j.agent_id=i.agent_id AND j.target_generation=i.generation
                """ + JobSiteReader.RECEIPTS + """
                 WHERE i.task_id=:task ORDER BY i.agent_id, j.id LIMIT :limit
                """, Map.of("task", task, "limit", DETAIL_LIMIT + 1), (rs, n) -> {
            var target = new LinkedHashMap<String, Object>();
            target.put("hostId", TaskEvidence.key(rs.getString("agent_id")));
            target.put("generation", rs.getLong("generation"));
            String job = TaskEvidence.key(rs.getString("job_id"));
            if (job != null) {
                target.put("jobRef", "job:" + job);
                target.put("startedAt", time(rs, "job_started_at"));
                JobSiteReader.receipt(rs, target);
            }
            return target;
        });
        if (rows.size() > DETAIL_LIMIT) missing.put("targets", "LIMIT_REACHED");
        else if (rows.size() != expected) missing.put("targets", "TARGET_COUNT_MISMATCH");
        if (rows.stream().anyMatch(t -> t.get("hostId") == null)) missing.put("hostId", "TARGET_UNAVAILABLE");
        if (rows.stream().anyMatch(t -> !t.containsKey("jobRef"))) missing.put("jobs", "JOB_NOT_RECORDED");
        if (rows.stream().anyMatch(t -> "UNCONFIRMED".equals(t.get("receiptStatus")))) {
            missing.put("receipts", "RESULT_UNCONFIRMED");
        }
        item.put("targets", rows.stream().limit(DETAIL_LIMIT).toList());
    }

    private void workflow(String task, Map<String, Object> item, Map<String, String> missing) {
        sql.query("""
                SELECT p.run_id, r.workflow_id, r.version_id, r.version_no, p.source_kind
                  FROM workflow_run_provenance_task pt JOIN task t ON t.id=pt.task_id
                  LEFT JOIN workflow_run r ON r.id=pt.run_id AND r.started_by=t.created_by
                """ + WorkflowRunSiteReader.PROVENANCE + """
                 WHERE pt.task_id=:task
                """, Map.of("task", task), rs -> {
            String run = TaskEvidence.key(rs.getString("run_id"));
            if (run != null && "HOST".equals(rs.getString("source_kind"))) {
                item.put("triggerKind", "WORKFLOW");
                item.put("workflowRunRef", "workflow_run:" + run);
                item.put("workflowId", rs.getLong("workflow_id"));
                item.put("workflowVersionId", rs.getLong("version_id"));
                item.put("workflowVersion", rs.getInt("version_no"));
            } else {
                missing.put("workflowRunRef", "RUN_PROVENANCE_UNAVAILABLE");
            }
        });
    }
}
