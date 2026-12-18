package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Read-only progress for a page of known scan launches or a single scan detail. */
public final class HostSecurityProgress {
    public record Step(String kind, String summary, Integer status) {}
    public record Waiting(String kind, String expiresAt) {}
    public record View(Step latestStep, Waiting waiting, int inFlightTasks) {}

    private static final String OBSERVATIONS = """
            SELECT o.scan_id,o.session_id,o.task_id,
                   CASE WHEN CHAR_LENGTH(o.evidence_summary)<=16000 THEN o.evidence_summary END AS summary
            FROM (
                SELECT id,ROW_NUMBER() OVER (PARTITION BY scan_id ORDER BY received_at DESC,id DESC) AS rn
                FROM host_security_observation WHERE scan_id IN (:ids)
            ) ranked JOIN host_security_observation o ON o.id=ranked.id
            WHERE ranked.rn=1
            """;

    // A resumed scan keeps receipts from earlier runs. Deduplicate resolved task IDs before counting.
    private static final String TASKS = """
            SELECT scan_id,session_id,actor_user_id,name,status,in_flight FROM (
                SELECT b.scan_id,b.session_id,b.actor_user_id,b.name,b.status,
                       SUM(CASE WHEN b.status IN (0,1) THEN 1 ELSE 0 END) OVER (PARTITION BY b.scan_id) AS in_flight,
                       ROW_NUMBER() OVER (PARTITION BY b.scan_id ORDER BY b.created_at DESC,b.id DESC) AS rn
                FROM (
                    SELECT DISTINCT e.scan_id,e.session_id,e.actor_user_id,t.id,t.created_at,t.name,t.status
                    FROM host_security_dispatch_evidence e
                    JOIN host_security_scan s ON s.id=e.scan_id AND s.actor_user_id=e.actor_user_id AND %s
                    JOIN ai_resource_tool_call c ON c.invocation_id=e.invocation_id AND %s AND %s
                    LEFT JOIN dispatch_confirmation d ON e.pending_confirmation=TRUE
                         AND d.pending_task_id=e.task_id AND %s AND d.submitted_by=e.actor_user_id
                         AND d.consumed_at IS NOT NULL AND %s
                    JOIN task t ON t.id=CASE WHEN e.pending_confirmation=FALSE THEN e.task_id ELSE d.dispatched_task_id END
                         AND t.created_by=e.actor_user_id AND %s
                         AND ((e.pending_confirmation=FALSE AND %s) OR (e.pending_confirmation=TRUE AND %s))
                    WHERE e.scan_id IN (:ids) AND TRIM(e.run_id)<>'' AND TRIM(e.invocation_id)<>'' AND TRIM(e.task_id)<>''
                         AND TRIM(t.id)<>''
                ) b
            ) ranked WHERE rn=1
            """.formatted(exact("s.ai_session_id", "e.session_id"), exact("c.invocation_id", "e.invocation_id"),
            exact("c.state", "'SUCCEEDED'"), exact("d.pending_task_id", "e.task_id"), exact("d.status", "'approved'"),
            exact("t.script_type", "'shell'"), exact("t.id", "e.task_id"), exact("t.id", "d.dispatched_task_id"));

    // Like findScanWait, choose the latest handoff before checking whether it still needs input.
    private static final String WAITS = """
            SELECT scan_id,session_id,actor_user_id,suspended_run_id,state,wait_kind,expires_at FROM (
                SELECT s.id AS scan_id,c.session_id,c.user_id AS actor_user_id,c.suspended_run_id,
                       c.state,c.wait_kind,c.expires_at,
                       ROW_NUMBER() OVER (PARTITION BY s.id ORDER BY c.created_at DESC,c.id DESC) AS rn
                FROM host_security_scan s JOIN ai_chat_continuation c ON c.session_id=s.ai_session_id
                     AND c.user_id=s.actor_user_id AND c.suspended_run_id=s.ai_run_id AND %s AND %s
                WHERE s.id IN (:ids)
            ) ranked WHERE rn=1
            """.formatted(exact("c.session_id", "s.ai_session_id"), exact("c.suspended_run_id", "s.ai_run_id"));

    // Keep indexed equality joins, then exclude collation aliases and fixed-width binary padding matches.
    private static String exact(String left, String right) {
        return "OCTET_LENGTH(%1$s)=OCTET_LENGTH(%2$s) AND CAST(%1$s AS BINARY(512))=CAST(%2$s AS BINARY(512))"
                .formatted(left, right);
    }

    private final HostSecurityScan scan;
    private Step step;
    private Waiting waiting;
    private int inFlight;

    private HostSecurityProgress(HostSecurityScan scan) {
        this.scan = scan;
    }

    public static Map<Long, View> read(List<HostSecurityScan> scans, JdbcTemplate jdbc, SensitiveDataFilter sensitive) {
        var page = new HashMap<Long, HostSecurityProgress>();
        for (var scan : scans) {
            if (scan.getId() != null) page.put(scan.getId(), new HostSecurityProgress(scan));
        }
        if (page.isEmpty()) return Map.of();
        if (jdbc != null) {
            var sql = new NamedParameterJdbcTemplate(jdbc);
            var params = Map.of("ids", page.keySet());
            if (sensitive != null) {
                sql.query(OBSERVATIONS, params, row -> {
                    var progress = page.get(row.getLong("scan_id"));
                    if (!progress.matchesSession(row)) return;
                    String summary = excerpt(row.getString("summary"), sensitive, 200);
                    if (summary == null) return;
                    String task = row.getString("task_id");
                    String kind = task == null || task.isBlank() ? "AI_RECORD" : "TASK_EVIDENCE";
                    progress.step = new Step(kind, summary, null);
                });
            }
            sql.query(TASKS, params, row -> {
                var progress = page.get(row.getLong("scan_id"));
                if (!progress.matchesActorAndSession(row)) return;
                progress.inFlight = row.getInt("in_flight");
                if (progress.step != null || sensitive == null) return;
                String name = excerpt(row.getString("name"), sensitive, 120);
                if (name != null) progress.step = new Step("HOST_TASK", name, row.getInt("status"));
            });
            sql.query(WAITS, params, row -> {
                var progress = page.get(row.getLong("scan_id"));
                String run = progress.scan.getAiRunId();
                if (run == null || run.isBlank() || !run.equals(row.getString("suspended_run_id"))
                        || !progress.matchesActorAndSession(row) || !"WAITING".equals(row.getString("state"))) return;
                String kind = row.getString("wait_kind");
                progress.waiting = new Waiting(switch (kind) {
                    case "QUESTION", "RISK_CONFIRMATION", "PLAN_CONFIRMATION", "REPEATED_CALL" -> kind;
                    default -> "OTHER";
                }, StorageTime.iso(row.getObject("expires_at", LocalDateTime.class)));
            });
        }
        var result = new HashMap<Long, View>();
        page.forEach((id, progress) -> result.put(id, new View(progress.step, progress.waiting, progress.inFlight)));
        return result;
    }

    private boolean matchesSession(ResultSet row) throws SQLException {
        String session = scan.getAiSessionId();
        return session != null && !session.isBlank() && session.equals(row.getString("session_id"));
    }

    private boolean matchesActorAndSession(ResultSet row) throws SQLException {
        return matchesSession(row) && scan.getActorUserId() != null && scan.getActorUserId() == row.getLong("actor_user_id");
    }

    private static String excerpt(String raw, SensitiveDataFilter sensitive, int limit) {
        if (raw == null || raw.isBlank()) return null;
        String filtered = sensitive.filter(raw);
        if (filtered == null || filtered.isBlank()) return null;
        String text = filtered.replaceAll("\\s+", " ").strip();
        if (text.length() <= limit) return text;
        int end = Character.isHighSurrogate(text.charAt(limit - 2)) ? limit - 2 : limit - 1;
        return text.substring(0, end) + "…";
    }
}
