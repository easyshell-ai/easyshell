package com.easyshell.server.ai.activity;

import com.easyshell.server.workflow.model.NodeType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static com.easyshell.server.ai.activity.TaskEvidence.DETAIL_LIMIT;

/** Run history exposes recorded version and attempt relationships, never the definition or node data. */
@Component
final class WorkflowRunSiteReader extends JdbcSiteReader {
    private static final String DOMAIN = "WORKFLOW_RUN";
    private static final String PREFIX = "workflow_run";
    private static final Set<String> STATUSES = Set.of("PENDING", "QUEUED", "RUNNING", "WAITING", "INTERRUPTED",
            "SUCCEEDED", "FAILED", "CANCELLED", "TIMEOUT");
    private static final Set<String> NODE_STATES = Set.of("PENDING", "RUNNING", "WAITING", "SUCCEEDED",
            "FAILED", "SKIPPED", "CANCELLED", "TIMEOUT");
    private static final Set<String> RECOVERY_STATES = Set.of("CLAIMED", "ENTERED", "UNCERTAIN",
            "SUCCEEDED", "FAILED", "CANCELLED");
    private static final Set<String> TRIGGERS = Set.of("MANUAL", "SCHEDULED", "REPLAY");
    private static final Set<String> SOURCES = Set.of("HOST", "PURE", "NON_HOST_V1", "NON_HOST_V2",
            "NON_HOST_V3", "NON_HOST_CODE");

    // Only the stored run version can establish provenance. Do not substitute the workflow's current version.
    static final String PROVENANCE = """
             LEFT JOIN workflow_version v ON v.id=r.version_id AND v.workflow_id=r.workflow_id
                        AND v.version=r.version_no AND v.is_valid=1
             LEFT JOIN workflow_run_provenance p ON p.run_id=r.id AND p.version_id=v.id
                        AND p.definition_sha256=v.definition_sha256 AND p.definition_sha256 REGEXP '^[0-9a-f]{64}$'
                        AND p.completed=1 AND (p.source_kind='HOST' OR p.task_count=0)
                        AND p.task_count=(SELECT COUNT(*) FROM workflow_run_provenance_task links WHERE links.run_id=p.run_id)
            """;

    WorkflowRunSiteReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "workflow_run r " + PROVENANCE, "r.id", "r.started_at", """
                r.workflow_id, r.version_id, r.version_no, r.started_by AS operator_id, r.finished_at,
                UPPER(r.trigger_type) AS trigger_kind, UPPER(r.status) AS run_status, p.source_kind, p.task_count
                """);
    }

    @Override protected boolean textualId() { return true; }
    @Override protected Set<String> statuses() { return STATUSES; }
    @Override protected Map<String, String> filters() { return Map.of("status", "UPPER(r.status)", "operatorId", "r.started_by"); }

    @Override
    protected String hostCondition(boolean generation) {
        return """
                p.source_kind='HOST' AND EXISTS (
                    SELECT 1 FROM workflow_run_provenance_task pt
                      JOIN task t ON t.id=pt.task_id
                      JOIN task_target_snapshot s ON s.task_id=t.id
                     WHERE pt.run_id=p.run_id AND t.created_by=r.started_by AND
                """ + TaskEvidence.EXECUTION + " AND " + TaskEvidence.SNAPSHOT + " AND "
                + TaskEvidence.snapshotTarget(generation) + ")";
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String id = row.getString("site_id");
        item.put("title", "Workflow #" + row.getLong("workflow_id") + " v" + row.getInt("version_no") + " · " + id);
        item.put("status", code(row.getString("run_status"), STATUSES));
        item.put("triggerKind", code(row.getString("trigger_kind"), TRIGGERS));
        TaskEvidence.operator(row, item, "RUN_STARTER");
        item.put("workflowId", row.getLong("workflow_id"));
        item.put("versionId", row.getLong("version_id"));
        item.put("version", row.getInt("version_no"));
        item.put("finishedAt", time(row, "finished_at"));
        String kind = code(row.getString("source_kind"), SOURCES);
        item.put("sourceKind", kind);
        item.put("taskCount", "UNKNOWN".equals(kind) ? null : row.getObject("task_count", Integer.class));
        if (!detail) return;
        var missing = new LinkedHashMap<String, String>();
        if ("UNKNOWN".equals(kind)) missing.put("provenance", "RUN_PROVENANCE_UNAVAILABLE");
        var nodes = sql.query("""
                SELECT n.id, n.node_type, n.attempt, UPPER(n.status) AS node_status, n.started_at, n.finished_at,
                       n.task_id IS NOT NULL AS has_task, s.task_id AS snapshot_task,
                       n.approval_id IS NOT NULL AS has_approval, UPPER(a.status) AS approval_status,
                       a.decided_by, a.decided_at, m.claim_round, m.claim_state
                  FROM workflow_node_run n
                  JOIN workflow_run r ON r.id=n.run_id
                  LEFT JOIN workflow_approval a ON a.id=n.approval_id AND a.run_id=n.run_id
                            AND a.node_key=n.node_key AND a.node_type=n.node_type
                            AND (n.node_type='approval' OR (n.node_type='script-exec' AND EXISTS (
                                SELECT 1 FROM workflow_dispatch_approval_binding b WHERE b.approval_id=a.id
                                  AND b.dispatch_node_run_id=n.id AND b.dispatch_attempt=n.attempt
                                  AND b.dispatch_user_id=r.started_by)))
                  LEFT JOIN workflow_recovery_member m ON m.run_id=n.run_id AND m.node_run_id=n.id
                            AND m.node_key=n.node_key AND m.attempt=n.attempt
                  LEFT JOIN workflow_run_provenance_task pt ON pt.run_id=n.run_id AND pt.task_id=n.task_id
                            AND n.node_type='script-exec'
                  LEFT JOIN task t ON t.id=pt.task_id AND t.created_by=r.started_by AND
                """ + TaskEvidence.EXECUTION + TaskEvidence.TARGETS + """
                 WHERE n.run_id=:run
                 ORDER BY CASE WHEN n.status IN ('failed','timeout','waiting') THEN 0 ELSE 1 END,
                          n.started_at DESC, n.id DESC LIMIT :limit
                """, Map.of("run", id, "limit", DETAIL_LIMIT + 1),
                (rs, n) -> node(rs, "HOST".equals(kind), missing));
        if (nodes.isEmpty()) missing.put("nodes", "NODE_ATTEMPTS_NOT_RECORDED");
        if (nodes.size() > DETAIL_LIMIT) missing.put("nodes", "LIMIT_REACHED");
        item.put("nodes", nodes.stream().limit(DETAIL_LIMIT).toList());
        TaskEvidence.coverage(item, missing);
    }

    private static Map<String, Object> node(ResultSet row, boolean hostRun, Map<String, String> missing) throws SQLException {
        var node = new LinkedHashMap<String, Object>();
        // The node key is authored text. Only expose the generated attempt identity and the known type.
        node.put("nodeRunId", TaskEvidence.key(row.getString("id")));
        NodeType type = NodeType.fromCode(row.getString("node_type"));
        node.put("nodeType", type == null ? "UNKNOWN" : type.name());
        node.put("attempt", row.getInt("attempt"));
        node.put("status", code(row.getString("node_status"), NODE_STATES));
        node.put("startedAt", time(row, "started_at"));
        node.put("finishedAt", time(row, "finished_at"));
        if (row.getBoolean("has_task")) {
            String task = hostRun ? TaskEvidence.key(row.getString("snapshot_task")) : null;
            if (task != null) node.put("taskRef", "task:" + task);
            else missing.put("nodeTask", "TASK_PROVENANCE_UNAVAILABLE");
        }
        if (row.getBoolean("has_approval")) {
            String approval = code(row.getString("approval_status"), ApprovalSiteReader.STATUSES);
            node.put("approvalStatus", approval);
            if ("UNKNOWN".equals(approval)) missing.put("nodeApproval", "APPROVAL_UNAVAILABLE");
            if ("APPROVED".equals(approval) || "REJECTED".equals(approval)) {
                node.put("decidedBy", row.getObject("decided_by", Long.class));
                node.put("decidedAt", time(row, "decided_at"));
            }
        }
        if (row.getObject("claim_round") != null) {
            node.put("recoveryRound", row.getLong("claim_round"));
            node.put("recoveryStatus", code(row.getString("claim_state"), RECOVERY_STATES));
        }
        return node;
    }
}
