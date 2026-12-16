package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** A finding is counted once at first sight. Dispositions and script attempts are finding-wide, not scan-wide. */
@Component
final class SecurityFindingReader extends SecurityReader {
    static final String DOMAIN = "SECURITY_FINDING";
    static final String PREFIX = "security_finding";
    private static final Set<String> DISPOSITIONS = Set.of("OPEN", "ACKNOWLEDGED", "ACCEPTED", "FALSE_POSITIVE",
            "RESOLVED", "REOPENED", "NEEDS_REVIEW");
    private static final Set<String> SEVERITIES = Set.of("HIGH", "MEDIUM", "LOW");
    private static final Set<String> TYPES = Set.of("VULNERABILITY", "CONFIGURATION", "SUSPICIOUS_BEHAVIOR",
            "EXPOSURE", "INFORMATION");
    private static final Set<String> CONFIDENCE = Set.of("CONFIRMED", "LIKELY", "NEEDS_REVIEW");
    private static final Set<String> KINDS = Set.of("VERIFY", "REMEDIATE");
    private static final Set<String> EXECUTION = Set.of("PREPARED", "DISPATCHED", "UNKNOWN", "COMPLETED", "FAILED");
    private static final Set<String> APPLICATION = Set.of("PENDING", "APPLIED", "LATE", "CONFLICT", "REJECTED");
    private static final Set<String> SEND = Set.of("SEND_STARTED", "UNKNOWN", "RESULT");

    SecurityFindingReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "host_security_finding f", "f.id", "f.first_seen_at", """
                f.agent_id,f.generation,f.severity,f.type,f.confidence,f.disposition,f.last_seen_at,
                f.resolved_at,f.accepted_until,f.version,f.created_by
                """);
    }

    @Override protected Set<String> statuses() { return DISPOSITIONS; }
    @Override protected String hostCondition(boolean generation) { return hostMatch("f", generation); }

    @Override
    protected Map<String, String> filters() {
        return Map.of("operatorId", "f.created_by", "status", "f.disposition");
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        item.put("title", "Security finding #" + id);
        item.put("status", code(row.getString("disposition"), DISPOSITIONS));
        item.put("severity", code(row.getString("severity"), SEVERITIES));
        item.put("type", code(row.getString("type"), TYPES));
        item.put("confidence", code(row.getString("confidence"), CONFIDENCE));
        item.put("hostId", hostLabel(row.getString("agent_id")));
        item.put("generation", row.getLong("generation"));
        item.put("firstSeenAt", time(row, "site_time"));
        item.put("lastSeenAt", time(row, "last_seen_at"));
        item.put("version", row.getLong("version"));
        item.put("operatedBy", row.getLong("created_by"));
        item.put("createdBy", row.getLong("created_by"));
        if (!detail) return;
        var missing = new LinkedHashMap<String, String>();
        if (item.get("hostId") == null) missing.put("hostId", "UNAVAILABLE");
        item.put("resolvedAt", time(row, "resolved_at"));
        item.put("acceptedUntil", time(row, "accepted_until"));
        history(id, false, item, missing);
        related(item, missing, "dispositionEvents", id, """
                SELECT from_disposition,to_disposition,actor_user_id,source,expected_version,created_at
                  FROM host_security_state_event WHERE finding_id=:id ORDER BY created_at DESC,id DESC
                """, (r, n) -> {
            var event = new LinkedHashMap<String, Object>();
            event.put("from", code(r.getString("from_disposition"), DISPOSITIONS));
            event.put("to", code(r.getString("to_disposition"), DISPOSITIONS));
            event.put("source", code(r.getString("source"), SOURCES));
            event.put("operatedBy", r.getObject("actor_user_id", Long.class));
            event.put("expectedVersion", r.getObject("expected_version", Long.class));
            event.put("eventAt", time(r, "created_at"));
            return event;
        });
        related(item, missing, "scriptVersions", id, """
                SELECT kind,version,active,created_by,created_at FROM host_security_script_version
                 WHERE finding_id=:id ORDER BY id DESC
                """, (r, n) -> Map.of("kind", code(r.getString("kind"), KINDS),
                "version", r.getInt("version"), "active", r.getBoolean("active"),
                "createdBy", r.getLong("created_by"), "createdAt", time(r, "created_at")));
        related(item, missing, "attempts", id, ATTEMPTS, (r, n) -> attempt(r, missing));
        incomplete(item, missing);
    }

    // A pending confirmation may still be the attempt's task ID when a consumed dispatch has a receipt.
    // The polling service's received_at can also mean rejection or UNKNOWN; only the send ledger proves receipt.
    private static final String ATTEMPTS = """
            SELECT a.id,a.created_at,a.execution_state,a.apply_state,a.applied_at,a.finding_revision,a.result_code,
                   v.kind,v.version,d.status decision,d.decided_at,d.decided_by,d.consumed_at,
                   CASE WHEN i.task_id IS NOT NULL THEN t.created_by END execution_principal,
                   CASE WHEN i.task_id IS NOT NULL THEN t.started_at END task_started_at,j.status job_status,j.exit_code,
                   l.state send_state,l.started_at sent_at,l.finished_at receipt_at,l.result_status,l.result_exit_code
              FROM host_security_script_attempt a
              JOIN host_security_finding f ON f.id=a.finding_id AND f.agent_id=a.agent_id AND f.generation=a.generation
                   AND CAST(f.agent_id AS BINARY(256))=CAST(a.agent_id AS BINARY(256))
              JOIN host_security_script_version v ON v.id=a.script_version_id AND v.finding_id=f.id AND v.sha256=a.script_sha256
              LEFT JOIN dispatch_confirmation d ON d.source='security_script' AND d.script_type='shell'
                   AND (d.id=a.confirmation_id OR (a.confirmation_id IS NULL AND d.pending_task_id=a.task_id))
                   AND (d.pending_task_id=a.task_id OR d.dispatched_task_id=a.task_id)
              LEFT JOIN task t ON t.id=CASE WHEN d.id IS NULL AND a.confirmation_id IS NULL
                        AND NOT EXISTS (SELECT 1 FROM dispatch_confirmation linked
                                         WHERE linked.pending_task_id=a.task_id OR linked.dispatched_task_id=a.task_id)
                        THEN a.task_id
                        WHEN d.status='approved' AND d.consumed_at IS NOT NULL THEN d.dispatched_task_id END
                   AND t.status<>6 AND t.script_type='shell' AND (d.id IS NULL OR t.created_by=d.submitted_by)
              LEFT JOIN task_target_snapshot h ON h.task_id=t.id AND h.completed=1 AND h.target_count=1
              LEFT JOIN task_target_snapshot_item i ON i.task_id=h.task_id AND i.agent_id=f.agent_id AND i.generation=f.generation
                   AND CAST(i.agent_id AS BINARY(256))=CAST(f.agent_id AS BINARY(256))
              LEFT JOIN job j ON j.task_id=i.task_id AND j.agent_id=i.agent_id AND j.target_generation=i.generation
                   AND (j.id=a.job_id OR (a.job_id IS NULL AND NOT EXISTS
                        (SELECT 1 FROM job dup WHERE dup.task_id=t.id AND dup.id<>j.id)))
              LEFT JOIN job_send_attempt l ON l.job_id=j.id AND l.task_id=t.id
                   AND l.agent_id=i.agent_id AND l.generation=i.generation
             WHERE a.finding_id=:id ORDER BY a.id DESC
            """;

    private static Map<String, Object> attempt(ResultSet row, Map<String, String> missing) throws SQLException {
        var view = new LinkedHashMap<String, Object>();
        view.put("id", row.getLong("id"));
        view.put("createdAt", time(row, "created_at"));
        view.put("kind", code(row.getString("kind"), KINDS));
        view.put("scriptVersion", row.getInt("version"));
        view.put("findingRevision", row.getLong("finding_revision"));
        String status = code(row.getString("execution_state"), EXECUTION);
        view.put("status", status);
        view.put("applyState", code(row.getString("apply_state"), APPLICATION));
        view.put("appliedAt", time(row, "applied_at"));
        approval(row, view);
        view.put("executionPrincipal", row.getObject("execution_principal", Long.class));
        view.put("taskStartedAt", time(row, "task_started_at"));
        String send = row.getString("send_state");
        view.put("sendStatus", send == null ? "NOT_RECORDED" : code(send, SEND));
        view.put("sendStartedAt", time(row, "sent_at"));
        if ("RESULT".equals(send) && row.getObject("receipt_at") != null) {
            view.put("receiptAt", time(row, "receipt_at"));
            int result = row.getInt("result_status");
            Integer exit = row.getObject("result_exit_code", Integer.class);
            if (row.getInt("job_status") != result || !Objects.equals(row.getObject("exit_code", Integer.class), exit)
                    || (result == 2 && exit == null)) {
                view.put("receiptStatus", "UNCONFIRMED");
                missing.put("receipts", "RECEIPT_CONFLICT");
                return view;
            }
            view.put("receiptStatus", result == 2 && exit == 0 ? "SUCCEEDED" : "FAILED");
            // This is a reported business code, never a new disposition or an inferred successful repair.
            view.put("reportedResultCode", row.getObject("result_code", Integer.class));
        } else {
            view.put("receiptStatus", "UNCONFIRMED");
            if ("COMPLETED".equals(status)) missing.put("receipts", "RECEIPT_UNAVAILABLE");
        }
        return view;
    }
}
