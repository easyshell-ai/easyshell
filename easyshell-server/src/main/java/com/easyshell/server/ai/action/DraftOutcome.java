package com.easyshell.server.ai.action;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;

import static cn.hutool.crypto.digest.DigestUtil.sha256Hex;
import static com.easyshell.server.ai.action.BusinessDrafts.PLAN;
import static com.easyshell.server.ai.action.BusinessDrafts.SCAN;

/** Current decision on the task admitted by a draft. Receipt validity and access are checked separately. */
public record DraftOutcome(String kind, String key, boolean terminal) {
    private static final DraftOutcome WITHDRAWN = new DraftOutcome("WITHDRAWN", null, true);
    private static final Set<String> SCAN_STATES = Set.of("PENDING", "RUNNING", "WAITING", "COMPLETED", "PARTIAL",
            "FAILED", "CANCELLED");
    private static final Set<String> PLAN_STATES = Set.of("PENDING", "STARTING", "RUNNING", "WAITING", "COMPLETED",
            "FAILED", "CANCELLED", "INTERRUPTED", "UNKNOWN");

    // Keep the domain projection, original turn and its latest attempt in one read-committed snapshot.
    private static final String READ = """
            SELECT r.draft_id,r.actor_id,r.step_key,r.business_id,r.business_digest,
                   u.configuration_session_id,o.trigger_kind,o.error AS start_error,p.version>o.plan_version AS superseded,
                   h.scan_type,h.first_ai_turn_id,h.ai_turn_id,h.ai_run_id,
                   COALESCE(u.key_digest,h.submission_key_digest) AS submission_key,
                   COALESCE(u.request_digest,h.request_digest) AS request_digest,
                   COALESCE(o.status,h.status) AS task_status,COALESCE(o.session_id,h.ai_session_id) AS task_session,
                   COALESCE(o.run_id,h.first_ai_run_id) AS first_run,c.id AS owned_session,
                   f.run_id AS registered_run,f.turn_id AS first_turn,t.id AS turn_id,t.status AS turn_status,
                   t.active_run_id,t.question_id,t.approval_task_id,t.last_error,t.finished_at AS turn_end,
                   a.run_id,a.status AS attempt_status,a.finished_at AS attempt_end,
                   w.wait_ref,w.wait_kind,w.suspended_run_id,w.state AS wait_state
            FROM ai_chat_draft_receipt r
            LEFT JOIN ai_ops_plan_submission u ON r.step_key='OPS_PLAN' AND u.plan_id=r.business_id AND u.actor_id=r.actor_id
            LEFT JOIN ai_ops_plan p ON p.id=u.plan_id AND p.actor_id=u.actor_id AND p.deleted=FALSE
              AND p.version>=u.submitted_version
            LEFT JOIN ai_ops_start o ON o.session_id=u.configuration_session_id AND o.plan_id=p.id
              AND o.actor_id=u.actor_id AND o.requested_by=u.actor_id AND o.plan_version=u.submitted_version
              AND o.incident_id IS NULL AND o.wake_version>0
            LEFT JOIN host_security_scan h ON r.step_key='SECURITY_SCAN' AND h.id=r.business_id AND h.actor_user_id=r.actor_id
              AND h.scheduled_task_id IS NULL AND h.occurrence_id IS NULL AND h.active_schedule_key IS NULL
            JOIN ai_chat_session c ON c.id=COALESCE(o.session_id,h.ai_session_id) AND c.user_id=r.actor_id
            LEFT JOIN ai_chat_run_attempt f ON f.run_id=COALESCE(o.run_id,h.first_ai_run_id) AND f.attempt_no=1
              AND CAST(f.session_id AS BINARY(256))=CAST(c.id AS BINARY(256))
            LEFT JOIN ai_chat_turn t ON t.id=f.turn_id AND t.user_id=r.actor_id
              AND CAST(t.session_id AS BINARY(256))=CAST(c.id AS BINARY(256))
            LEFT JOIN ai_chat_run_attempt a ON a.turn_id=t.id
              AND a.attempt_no=(SELECT MAX(x.attempt_no) FROM ai_chat_run_attempt x WHERE x.turn_id=t.id)
              AND CAST(a.turn_id AS BINARY(256))=CAST(t.id AS BINARY(256))
              AND CAST(a.session_id AS BINARY(256))=CAST(c.id AS BINARY(256))
            LEFT JOIN ai_chat_continuation w ON w.wait_ref=COALESCE(t.question_id,t.approval_task_id)
              AND w.user_id=t.user_id AND CAST(w.session_id AS BINARY(256))=CAST(c.id AS BINARY(256))
              AND w.successor_run_id IS NULL AND w.answer_json IS NULL AND w.expires_at>CURRENT_TIMESTAMP(6)
            WHERE r.draft_id=? AND r.state<>'WITHDRAWN' AND r.actor_id>0 AND r.business_id>0
            """;

    /** Null means that observation should continue without announcing any change. */
    public static DraftOutcome read(JdbcTemplate jdbc, String draftId) {
        if (draftId == null || draftId.length() != 36) return WITHDRAWN;
        var rows = jdbc.query(READ, (rs, n) -> project(rs, draftId), draftId);
        return rows.size() == 1 ? rows.get(0) : WITHDRAWN;
    }

    private static DraftOutcome project(ResultSet rs, String draftId) throws SQLException {
        String session = rs.getString("task_session");
        String step = rs.getString("step_key");
        boolean scan = SCAN.equals(step);
        if (!draftId.equals(rs.getString("draft_id")) || !sha256Hex(draftId).equals(rs.getString("submission_key"))
                || !rs.getString("business_digest").equals(rs.getString("request_digest"))
                || session.isBlank() || !session.equals(rs.getString("owned_session"))) return WITHDRAWN;
        String status = rs.getString("task_status");
        if (scan) {
            if (!"MANUAL".equals(rs.getString("scan_type")) || !SCAN_STATES.contains(status)) return WITHDRAWN;
        } else if (!PLAN.equals(step) || !PLAN_STATES.contains(status)
                || !"AUTO_CONFIGURE".equals(rs.getString("trigger_kind"))
                || !session.equals(rs.getString("configuration_session_id"))) return WITHDRAWN;
        boolean superseded = rs.getBoolean("superseded");
        if (superseded && ("RUNNING".equals(status) || "WAITING".equals(status)
                || "PENDING".equals(status) || "STARTING".equals(status))) return WITHDRAWN;
        boolean planChanged = "AI_OPS_PLAN_CHANGED".equals(rs.getString("start_error"));
        if (planChanged && (!superseded || !"CANCELLED".equals(status))) return WITHDRAWN;

        String first = rs.getString("first_run");
        String turn = rs.getString("turn_id");
        var task = new Task(step, rs.getLong("actor_id"), rs.getLong("business_id"), session, first, turn);
        if (first == null) {
            if (rs.getString("first_ai_turn_id") != null || rs.getString("ai_turn_id") != null
                    || rs.getString("ai_run_id") != null) return WITHDRAWN;
            return switch (status) {
                case "PENDING", "STARTING" -> null;
                case "FAILED", "CANCELLED", "UNKNOWN" -> task.end(status);
                case "INTERRUPTED" -> task.end("UNKNOWN");
                default -> WITHDRAWN;
            };
        }

        String run = rs.getString("run_id");
        if ("PENDING".equals(status) || "STARTING".equals(status) || first.isBlank()
                || !first.equals(rs.getString("registered_run")) || turn == null || turn.isBlank()
                || !turn.equals(rs.getString("first_turn")) || scan && !turn.equals(rs.getString("first_ai_turn_id"))
                || run == null || run.isBlank()) return WITHDRAWN;
        // A plan edit cancels the start in the version transaction. The chat may still drain or remain suspended.
        if (planChanged) return task.end("CANCELLED");
        String state = rs.getString("turn_status");
        boolean finished = rs.getTimestamp("turn_end") != null && rs.getTimestamp("attempt_end") != null
                && rs.getString("active_run_id") == null && state.equals(rs.getString("attempt_status"));
        boolean interrupted = "INTERRUPTED".equals(rs.getString("last_error"));
        if (scan && !turn.equals(rs.getString("ai_turn_id"))) {
            // An explicit retry can replace only a confirmed failed turn. Its result never belongs here.
            return finished && "FAILED".equals(state) && !interrupted ? task.end("FAILED") : WITHDRAWN;
        }
        if (scan && !run.equals(rs.getString("ai_run_id"))) return finished ? WITHDRAWN : null;
        if ("RUNNING".equals(status)) return null;
        if ("WAITING".equals(status)) return task.waiting(rs, state, run);
        if (!finished) return rs.getTimestamp("turn_end") == null ? null : WITHDRAWN;

        // A completed chat may still leave a scan with incomplete or missing evidence.
        return switch (status) {
            case "COMPLETED", "CANCELLED", "UNKNOWN" -> state.equals(status) ? task.end(status) : WITHDRAWN;
            case "PARTIAL" -> "COMPLETED".equals(state) || "CANCELLED".equals(state)
                    ? task.end(status) : WITHDRAWN;
            case "FAILED" -> {
                if (scan && ("UNKNOWN".equals(state) || interrupted)) yield task.end("UNKNOWN");
                yield "FAILED".equals(state) || scan && "COMPLETED".equals(state) ? task.end(status) : WITHDRAWN;
            }
            case "INTERRUPTED" -> "FAILED".equals(state) && interrupted ? task.end("UNKNOWN") : WITHDRAWN;
            default -> WITHDRAWN;
        };
    }

    private record Task(String step, long actor, long id, String session, String first, String turn) {
        DraftOutcome waiting(ResultSet rs, String state, String run) throws SQLException {
            String ref = rs.getString("wait_ref");
            if (ref == null || ref.isBlank() || !"WAITING".equals(rs.getString("wait_state"))
                    || !run.equals(rs.getString("active_run_id")) || !run.equals(rs.getString("suspended_run_id"))
                    || !"SUSPENDED".equals(rs.getString("attempt_status"))
                    || rs.getTimestamp("turn_end") != null || rs.getTimestamp("attempt_end") != null) return null;
            String kind = rs.getString("wait_kind");
            boolean matches = switch (state) {
                case "WAITING_APPROVAL" -> "RISK_CONFIRMATION".equals(kind) && rs.getString("question_id") == null
                        && ref.equals(rs.getString("approval_task_id"));
                case "WAITING_QUESTION" -> ("QUESTION".equals(kind) || "REPEATED_CALL".equals(kind)
                        || "PLAN_CONFIRMATION".equals(kind)) && rs.getString("approval_task_id") == null
                        && ref.equals(rs.getString("question_id"));
                default -> false;
            };
            return matches ? new DraftOutcome(state, sha256Hex(DraftInputs.encode(List.of(this, state, run, kind, ref))), false) : null;
        }

        DraftOutcome end(String state) {
            return new DraftOutcome(state, sha256Hex(DraftInputs.encode(List.of(this, state))), true);
        }
    }

}
