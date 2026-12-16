package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Request cohorts include undecided approvals. An operator filter refers only to recorded decisions. */
@Component
final class ApprovalSiteReader extends JdbcSiteReader {
    private static final String DOMAIN = "APPROVAL";
    private static final String PREFIX = "approval";
    static final Set<String> STATUSES = Set.of("PENDING", "APPROVED", "REJECTED", "EXPIRED", "TIMEOUT", "CANCELLED");
    private static final String OPERATOR = "CASE WHEN UPPER(a.status) IN ('APPROVED','REJECTED') THEN a.decided_by END";

    // Both sides have one row per approval. A workflow may touch unrelated hosts at other nodes;
    // only a consumed dispatch bound to this exact attempt has a target snapshot for this approval.
    private static final String REQUESTS = """
            (SELECT CONCAT('dispatch.',c.id) AS approval_key, 'DISPATCH' AS approval_kind,
                    c.created_at, c.status, c.decided_by, c.decided_at, c.submitted_by, c.risk_level,
                    UPPER(REPLACE(c.source,'-','_')) AS source_kind, c.pending_task_id AS snapshot_task,
                    CASE WHEN c.status='approved' AND c.consumed_at IS NOT NULL AND c.decided_by=c.submitted_by
                         THEN c.dispatched_task_id END AS dispatched_task, NULL AS workflow_run_id
               FROM dispatch_confirmation c
              UNION ALL
             SELECT CONCAT('workflow.',wa.id), 'WORKFLOW', wa.created_at, wa.status, wa.decided_by, wa.decided_at,
                    NULL, wa.risk_level, 'WORKFLOW', pt.task_id, pt.task_id, r.id
               FROM workflow_approval wa LEFT JOIN workflow_run r ON r.id=wa.run_id
            """ + WorkflowRunSiteReader.PROVENANCE + """
               LEFT JOIN workflow_dispatch_approval_binding b ON b.approval_id=wa.id AND wa.status='approved'
                         AND wa.node_type='script-exec' AND b.dispatch_consumed_at IS NOT NULL
                         AND b.dispatch_user_id=wa.decided_by AND b.dispatch_user_id=r.started_by
               LEFT JOIN workflow_node_run n ON n.id=b.dispatch_node_run_id AND n.attempt=b.dispatch_attempt
                         AND n.approval_id=wa.id AND n.run_id=r.id AND n.task_id=b.dispatch_task_id
                         AND n.node_type=wa.node_type AND n.node_key=wa.node_key
               LEFT JOIN workflow_run_provenance_task pt ON pt.run_id=p.run_id AND p.source_kind='HOST'
                         AND pt.task_id=n.task_id) a
              LEFT JOIN task t ON t.id=a.dispatched_task AND t.created_by=a.decided_by AND
            """ + TaskEvidence.EXECUTION + """
              LEFT JOIN task_target_snapshot s ON s.task_id=a.snapshot_task
                        AND (a.approval_kind='DISPATCH' OR t.id IS NOT NULL) AND
            """ + TaskEvidence.SNAPSHOT;

    ApprovalSiteReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, REQUESTS, reference(jdbc), "a.created_at", OPERATOR + " AS operator_id, " + """
                 a.approval_kind, UPPER(a.status) AS approval_status, a.source_kind, a.submitted_by,
                 a.decided_at, UPPER(a.risk_level) AS risk_level, t.id AS task_id, a.workflow_run_id, s.target_count,
                 a.dispatched_task IS NOT NULL AS has_dispatch,
                 CASE WHEN a.approval_kind='DISPATCH' AND a.status='approved' AND EXISTS (
                     SELECT 1 FROM audit_log l WHERE l.resource_id=a.snapshot_task AND l.resource_type='task'
                       AND l.action='DISPATCH_CONFIRMATION_AUTO_APPROVE' AND l.user_id=a.decided_by
                       AND l.result='success') THEN 1 ELSE 0 END AS automated
                """);
    }

    // Never expose either the confirmation evidence key or the pending task used to act on it.
    private static String reference(JdbcTemplate jdbc) {
        return jdbc.execute((ConnectionCallback<String>) connection ->
                "H2".equals(connection.getMetaData().getDatabaseProductName())
                        ? "LOWER(RAWTOHEX(HASH('SHA-256',STRINGTOUTF8(a.approval_key))))"
                        : "LOWER(SHA2(a.approval_key,256))");
    }

    @Override protected boolean textualId() { return true; }
    @Override protected Set<String> statuses() { return STATUSES; }
    @Override protected Map<String, String> filters() { return Map.of("status", "UPPER(a.status)", "operatorId", OPERATOR); }

    @Override
    protected String hostCondition(boolean generation) {
        return TaskEvidence.snapshotTarget(generation);
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String kind = row.getString("approval_kind");
        String status = code(row.getString("approval_status"), STATUSES);
        item.put("title", ("WORKFLOW".equals(kind) ? "Workflow" : "Dispatch") + " approval #"
                + row.getString("site_id").substring(0, 12));
        item.put("approvalKind", kind);
        item.put("status", status);
        TaskEvidence.source(row, item);
        TaskEvidence.operator(row, item, "DECIDER");
        if (row.getLong("submitted_by") > 0) item.put("submittedBy", row.getLong("submitted_by"));
        if (row.getObject("target_count") != null) item.put("targetCount", row.getInt("target_count"));
        if (row.getString("risk_level") != null) item.put("riskLevel", code(row.getString("risk_level"), TaskEvidence.RISKS));
        var missing = new LinkedHashMap<String, String>();
        if ("APPROVED".equals(status) || "REJECTED".equals(status)) {
            item.put("decidedAt", time(row, "decided_at"));
            if (item.get("decidedAt") == null) missing.put("decidedAt", "DECISION_TIME_NOT_RECORDED");
            if (item.containsKey("operatedBy")) {
                item.put("decidedBy", item.get("operatedBy"));
                if ("APPROVED".equals(status)) item.put("approvedBy", item.get("operatedBy"));
            } else missing.put("decidedBy", "DECISION_ACTOR_NOT_RECORDED");
            if (row.getBoolean("automated")) item.put("decisionSource", "AUTOMATIC");
        }
        if (!detail) return;
        if ("WORKFLOW".equals(kind)) {
            String run = TaskEvidence.key(row.getString("workflow_run_id"));
            if (run == null) missing.put("workflowRunRef", "RUN_UNAVAILABLE");
            else item.put("workflowRunRef", "workflow_run:" + run);
        } else if (!item.containsKey("targetCount")) {
            missing.put("targets", "TARGET_SNAPSHOT_UNAVAILABLE");
        }
        if (row.getBoolean("has_dispatch")) {
            String task = TaskEvidence.key(row.getString("task_id"));
            if (task == null) missing.put("taskRef", "TASK_UNAVAILABLE");
            else item.put("taskRef", "task:" + task);
        }
        TaskEvidence.coverage(item, missing);
    }
}
