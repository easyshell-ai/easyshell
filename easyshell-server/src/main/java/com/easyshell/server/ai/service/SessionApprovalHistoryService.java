package com.easyshell.server.ai.service;

import com.easyshell.server.ai.ops.AiOpsCollectorApprovals;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService.RepairReuseBlock;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** Session-local task history for the Shell column. A continuation can anchor, but never authorize, a task. */
@Service
public class SessionApprovalHistoryService {
    private static final int MAX_HISTORY = 100;
    private static final int PAGE_SIZE = 64;
    private static final Set<String> APPROVAL_SOURCES = Set.of("ai_auto", "ai-chat",
            AiOpsRepairService.SOURCE, AiOpsCollectorApprovals.SOURCE);
    private static final BeanPropertyRowMapper<DispatchConfirmation> CONFIRMATION =
            BeanPropertyRowMapper.newInstance(DispatchConfirmation.class);

    // Both halves of a dispatch carry the same provenance. Page only the original task, even
    // when the approval is older than its execution. All enrichments have unique join keys.
    private static final String PAGE = """
            SELECT t.id AS task_id,t.name AS task_name,t.status AS task_status,t.approval_status,
                   t.created_at AS task_created,t.source AS task_source,t.risk_level AS task_risk,
                   t.provenance_json AS task_proof,t.script_type AS task_type,t.timeout_seconds AS task_timeout,
                   CASE WHEN c.id IS NOT NULL THEN t.script_content END AS task_script,
                   c.*,e.id AS execution_id,e.status AS execution_status,e.created_by AS execution_actor,
                   e.source AS execution_source,e.risk_level AS execution_risk,e.approval_status AS execution_approval,
                   e.provenance_json AS execution_proof,e.script_content AS execution_script,
                   e.script_type AS execution_type,e.timeout_seconds AS execution_timeout,
                   w.wait_ref,w.wait_kind,w.session_id AS wait_session,w.user_id AS wait_actor,
                   w.suspended_run_id,w.pending_tool_call_id,r.run_id,r.session_id AS run_session,r.assistant_message_id
            FROM task t
            LEFT JOIN dispatch_confirmation c ON c.pending_task_id=t.id
            LEFT JOIN task e ON e.id=c.dispatched_task_id AND e.created_by=t.created_by
            LEFT JOIN ai_chat_continuation w ON w.wait_ref=t.id
            LEFT JOIN ai_chat_run_snapshot r ON r.run_id=w.suspended_run_id
            WHERE %s AND t.created_by=?
              AND (c.id IS NULL OR c.submitted_by=t.created_by)
              AND NOT EXISTS (SELECT 1 FROM dispatch_confirmation linked WHERE linked.dispatched_task_id=t.id)
              AND COALESCE(e.status,t.status) %s IN (0,1,6)
              %s
            ORDER BY t.created_at DESC,t.id DESC LIMIT ?
            """;

    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;
    private final DispatchConfirmationHmac signatures;
    private final DispatchProvenanceCodec provenance;
    private final String sessionPredicate;

    public SessionApprovalHistoryService(JdbcTemplate jdbc, AiSessionAccess sessions, SessionApprovalQuery query,
                                         DispatchConfirmationHmac signatures, DispatchProvenanceCodec provenance) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.signatures = signatures;
        this.provenance = provenance;
        this.sessionPredicate = query.sessionPredicate(1);
    }

    public record ApprovalView(String taskId, String name, String state, String approvalStatus,
                               String riskLevel, String createdAt, String runId, String toolCallId,
                               Long assistantMessageId, String dispatchedTaskId, String confirmationStatus, String source,
                               @JsonInclude(JsonInclude.Include.NON_NULL) RepairReuseBlock repairReuseBlock) { }

    private record Candidate(LocalDateTime created, String id, ApprovalView view) { }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ApprovalView> list(String sessionId, Long userId) {
        if (!sessionId.equals(sessions.requireReadable(sessionId, userId).getId())) {
            throw new BusinessException(409, "SESSION_BINDING_CONFLICT");
        }
        var result = new ArrayList<Candidate>();
        collect(sessionId, userId, true, result);
        collect(sessionId, userId, false, result);
        result.sort(Comparator.comparing(Candidate::created, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Candidate::id, Comparator.reverseOrder()));
        return result.stream().map(Candidate::view).toList();
    }

    private void collect(String session, Long actor, boolean outstanding, List<Candidate> result) {
        Candidate cursor = null;
        int accepted = 0;
        while (true) {
            var args = new ArrayList<Object>();
            args.add(session);
            args.add(actor);
            String seek = "";
            if (cursor != null) {
                if (cursor.created() == null) {
                    seek = "AND t.created_at IS NULL AND t.id<?";
                } else {
                    seek = "AND (t.created_at IS NULL OR t.created_at<? OR (t.created_at=? AND t.id<?))";
                    args.add(cursor.created());
                    args.add(cursor.created());
                }
                args.add(cursor.id());
            }
            args.add(PAGE_SIZE);
            String sql = PAGE.formatted(sessionPredicate, outstanding ? "" : "NOT", seek);
            var page = jdbc.query(sql, (rs, row) -> {
                String id = rs.getString("task_id");
                var created = rs.getObject("task_created", LocalDateTime.class);
                return new Candidate(created, id, project(rs, session, actor, id, created));
            }, args.toArray());
            for (var candidate : page) {
                if (candidate.view() == null) continue;
                result.add(candidate);
                if (!outstanding && ++accepted == MAX_HISTORY) return;
            }
            if (page.size() < PAGE_SIZE) return;
            // Advance past rejected rows too, including a full page of invalid evidence.
            cursor = page.get(page.size() - 1);
        }
    }

    private ApprovalView project(ResultSet rs, String session, Long actor, String id, LocalDateTime created)
            throws SQLException {
        String proof = rs.getString("task_proof");
        if (!belongsToSession(proof, session, actor)) return null;
        String run = rs.getString("suspended_run_id");
        String call = rs.getString("pending_tool_call_id");
        if (rs.getString("wait_ref") != null && (!id.equals(rs.getString("wait_ref"))
                || !"RISK_CONFIRMATION".equals(rs.getString("wait_kind"))
                || !session.equals(rs.getString("wait_session")) || !actor.equals(rs.getObject("wait_actor", Long.class))
                || run == null || run.isBlank() || call == null || call.isBlank())) return null;
        if (rs.getString("run_id") != null && (!rs.getString("run_id").equals(run)
                || !session.equals(rs.getString("run_session")))) return null;

        String source = rs.getString("task_source");
        String approval = rs.getString("approval_status");
        int status = rs.getInt("task_status");
        RepairReuseBlock block = null;
        if (source == null || id.isBlank()) return null;
        if (rs.getString("id") == null) {
            // A detached high-risk execution cannot become a direct task if its link is lost.
            if (approval != null || status == 6 || run != null || !direct(source, rs.getString("task_risk"))) return null;
        } else {
            var confirmation = CONFIRMATION.mapRow(rs, 0);
            if (!APPROVAL_SOURCES.contains(source) || confirmation.getId().isBlank()
                    || !id.equals(confirmation.getPendingTaskId())
                    || !actor.equals(confirmation.getSubmittedBy()) || !confirmation.getStatus().equals(approval)
                    || !matchesIntent(rs, "task_", confirmation) || !signatures.valid(confirmation)
                    || !matchesDecision(rs, confirmation, status)) return null;
            block = RepairReuseBlock.forHistory(confirmation.getSource(), confirmation.getRiskLevel());
            if (confirmation.getDispatchedTaskId() != null) status = rs.getInt("execution_status");
        }
        return new ApprovalView(id, rs.getString("task_name"), taskState(status), approval, rs.getString("task_risk"),
                ChatTimestamps.toOffsetIso(created), run, call, rs.getObject("assistant_message_id", Long.class),
                rs.getString("dispatched_task_id"), rs.getString("status"), source, block);
    }

    private static boolean direct(String source, String risk) {
        return switch (source) {
            case "user", AiOpsRepairService.SOURCE -> risk == null;
            case "ai_auto" -> "LOW".equals(risk);
            default -> false;
        };
    }

    private static boolean matchesIntent(ResultSet rs, String prefix, DispatchConfirmation c) throws SQLException {
        return c.getSource().equals(rs.getString(prefix + "source")) && c.getRiskLevel().equals(rs.getString(prefix + "risk"))
                && c.getProvenanceJson() != null && c.getProvenanceJson().equals(rs.getString(prefix + "proof"))
                && c.getScriptType().equals(rs.getString(prefix + "type"))
                && c.getTimeoutSeconds().equals(rs.getObject(prefix + "timeout", Integer.class))
                && c.getFinalScript().equals(rs.getString(prefix + "script"));
    }

    private static boolean matchesDecision(ResultSet rs, DispatchConfirmation c, int status) throws SQLException {
        boolean decided = c.getSubmittedBy().equals(c.getDecidedBy()) && c.getDecidedAt() != null;
        if (c.getDispatchedTaskId() != null) {
            return status == 0 && "approved".equals(c.getStatus()) && decided && c.getConsumedAt() != null
                    && !c.getConsumedAt().isAfter(c.getExpiresAt()) && c.getApprovedCollectorRuleId() == null
                    && !AiOpsCollectorApprovals.SOURCE.equals(c.getSource()) && !c.getDispatchedTaskId().isBlank()
                    && c.getDispatchedTaskId().equals(rs.getString("execution_id"))
                    && c.getSubmittedBy().equals(rs.getObject("execution_actor", Long.class))
                    && rs.getString("execution_approval") == null && rs.getInt("execution_status") != 6
                    && matchesIntent(rs, "execution_", c);
        }
        if (c.getConsumedAt() != null) return false;
        if (c.getApprovedCollectorRuleId() != null) {
            return status == 2 && "approved".equals(c.getStatus()) && decided && c.getApprovedCollectorRuleId() > 0
                    && AiOpsCollectorApprovals.SOURCE.equals(c.getSource());
        }
        boolean undecided = c.getDecidedBy() == null && c.getDecidedAt() == null;
        return switch (c.getStatus()) {
            case "pending" -> status == 6 && undecided;
            case "expired" -> status == 5 && undecided;
            case "rejected" -> status == 5 && decided;
            default -> false;
        };
    }

    private boolean belongsToSession(String encoded, String session, Long actor) {
        try {
            var saved = provenance.decode(encoded);
            return actor.equals(saved.actorUserId()) && session.equals(saved.sessionId())
                    && saved.source() != null && saved.source().type() == DispatchSource.Type.CHAT_SESSION
                    && session.equals(saved.source().id());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static String taskState(int status) {
        return switch (status) {
            case 0 -> "PENDING";
            case 1 -> "RUNNING";
            case 2 -> "SUCCESS";
            case 3 -> "PARTIAL";
            case 4 -> "FAILED";
            case 5 -> "CANCELLED";
            case 6 -> "PENDING_CONFIRMATION";
            default -> "UNKNOWN";
        };
    }
}
