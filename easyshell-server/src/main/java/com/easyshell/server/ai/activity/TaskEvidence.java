package com.easyshell.server.ai.activity;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

import static com.easyshell.server.ai.activity.JdbcSiteReader.code;
import static com.easyshell.server.ai.activity.JdbcSiteReader.label;

/** Historical identities come from completed snapshots, never from the current installation. */
final class TaskEvidence {
    static final int DETAIL_LIMIT = 20;
    static final Set<String> RISKS = Set.of("LOW", "MEDIUM", "HIGH", "BANNED");
    static final Set<String> SOURCES = Set.of("USER", "MANUAL", "AI_AUTO", "AI_CHAT", "AI_DETECT",
            "AI_OPS", "AI_OPS_COLLECTOR", "SCHEDULED", "MONITOR_PROBE", "SECURITY_SCRIPT", "WORKFLOW");

    // A confirmation placeholder is retained even after approval creates a different, real task.
    static final String EXECUTION = """
            t.status<>6 AND NOT EXISTS (SELECT 1 FROM dispatch_confirmation pending WHERE pending.pending_task_id=t.id)
            """;
    static final String SNAPSHOT = """
            s.completed=1 AND s.target_count>0
            AND s.target_count=(SELECT COUNT(*) FROM task_target_snapshot_item si WHERE si.task_id=s.task_id)
            AND NOT EXISTS (SELECT 1 FROM task_target_snapshot_item si
                             WHERE si.task_id=s.task_id AND (si.generation<=0 OR TRIM(si.agent_id)=''))
            """;
    static final String TARGETS = " LEFT JOIN task_target_snapshot s ON s.task_id=t.id AND " + SNAPSHOT;

    private TaskEvidence() {}

    static String snapshotTarget(boolean generation) {
        // Keep the indexed equality and require exact identifiers on case-insensitive MySQL installations.
        return "EXISTS (SELECT 1 FROM task_target_snapshot_item i WHERE i.task_id=s.task_id AND i.agent_id=:host"
                + " AND CAST(i.agent_id AS BINARY(512))=CAST(:host AS BINARY(512))"
                + (generation ? " AND i.generation=:generation" : "") + ")";
    }

    static String key(String id) {
        return id != null && id.matches("[a-zA-Z0-9_.-]{1,64}") ? label(id) : null;
    }

    static void operator(ResultSet row, Map<String, Object> item, String role) throws SQLException {
        Long actor = row.getObject("operator_id", Long.class);
        if (actor == null || actor <= 0) return;
        item.put("operatedBy", actor);
        item.put("operatorRole", role);
        if ("EXECUTION_PRINCIPAL".equals(role)) item.put("executionPrincipal", actor);
    }

    static void source(ResultSet row, Map<String, Object> item) throws SQLException {
        item.put("sourceKind", code(row.getString("source_kind"), SOURCES));
    }

    static void coverage(Map<String, Object> item, Map<String, String> missing) {
        if (!item.containsKey("startedAt")) missing.put("startedAt", "START_NOT_RECORDED");
        if (!item.containsKey("operatedBy") && !item.containsKey("approvalKind")) {
            missing.put("operatedBy", "OPERATOR_NOT_RECORDED");
        }
        if (!missing.isEmpty()) {
            item.put("coverage", "PARTIAL");
            item.put("missing", missing);
        }
    }
}
