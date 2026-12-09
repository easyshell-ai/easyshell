package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.service.DispatchProvenanceCodec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Task approvals referenced by this session's tool trace, for the Shell column. */
@Service
public class SessionApprovalHistoryService {
    private static final Pattern TASK_ID = Pattern.compile("task_[a-f0-9]{16}");
    private static final int MAX_TASKS = 100;

    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;
    private final DispatchProvenanceCodec provenance = new DispatchProvenanceCodec();

    public SessionApprovalHistoryService(JdbcTemplate jdbc, AiSessionAccess sessions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
    }

    public record ApprovalView(String taskId, String name, String state, String approvalStatus,
                               String riskLevel, String createdAt, String runId, String toolCallId,
                               Long assistantMessageId, String dispatchedTaskId, String confirmationStatus) {
        public ApprovalView(String taskId, String name, String state, String approvalStatus,
                            String riskLevel, String createdAt) {
            this(taskId, name, state, approvalStatus, riskLevel, createdAt, null, null, null, null, null);
        }
    }

    private record ContinuationAnchor(String runId, String toolCallId, Long assistantMessageId) { }
    private record ConfirmationFact(String status, String dispatchedTaskId, Integer executionStatus) { }

    public List<ApprovalView> list(String sessionId, Long userId) {
        sessions.requireReadable(sessionId, userId);
        Set<String> ids = new LinkedHashSet<>();
        Map<String, ContinuationAnchor> anchors = new HashMap<>();
        try {
            jdbc.query("SELECT c.wait_ref, c.suspended_run_id, c.pending_tool_call_id, r.assistant_message_id "
                    + "FROM ai_chat_continuation c "
                    + "LEFT JOIN ai_chat_run_snapshot r ON r.run_id = c.suspended_run_id AND r.session_id = c.session_id "
                    + "WHERE c.session_id=? AND c.user_id=? AND c.wait_kind='RISK_CONFIRMATION' AND c.wait_ref IS NOT NULL "
                    + "ORDER BY c.created_at DESC LIMIT " + MAX_TASKS, rs -> {
                String taskId = rs.getString(1);
                if (taskId == null || taskId.isBlank()) return;
                if (ids.size() < MAX_TASKS) ids.add(taskId);
                String runId = rs.getString(2);
                String callId = rs.getString(3);
                long rawMsgId = rs.getLong(4);
                Long assistantMessageId = rs.wasNull() ? null : rawMsgId;
                anchors.putIfAbsent(taskId, new ContinuationAnchor(
                        runId == null || runId.isBlank() ? null : runId,
                        callId == null || callId.isBlank() ? null : callId,
                        assistantMessageId));
            }, sessionId, userId);
        } catch (RuntimeException ignored) {
            // Optional read enrichment for schemas without continuation/run tables in isolated unit tests.
        }
        jdbc.query("SELECT tool_result FROM ai_iteration_message WHERE session_id=? AND tool_result IS NOT NULL "
                + "ORDER BY id DESC LIMIT 500", rs -> {
            String value = rs.getString(1);
            Matcher matcher = TASK_ID.matcher(value == null ? "" : value);
            while (matcher.find() && ids.size() < MAX_TASKS) ids.add(matcher.group());
        }, sessionId);
        if (ids.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> scopedIds = new ArrayList<>(ids);
        scopedIds.add(userId);
        Map<String, ConfirmationFact> confirmations = new HashMap<>();
        try {
            jdbc.query("SELECT c.pending_task_id, c.status, c.dispatched_task_id, dispatched.status "
                    + "FROM dispatch_confirmation c LEFT JOIN task dispatched ON c.dispatched_task_id=dispatched.id "
                    + "AND dispatched.created_by=c.submitted_by "
                    + "WHERE c.pending_task_id IN (" + placeholders + ") AND c.submitted_by=?", rs -> {
                String taskId = rs.getString(1);
                if (taskId != null) {
                    confirmations.putIfAbsent(taskId, new ConfirmationFact(rs.getString(2), rs.getString(3),
                            rs.getObject(4, Integer.class)));
                }
            }, scopedIds.toArray());
        } catch (RuntimeException ignored) {
            // Keep basic task history when dispatch_confirmation is absent in minimal test fixtures.
        }
        return jdbc.query("SELECT id,name,status,approval_status,risk_level,created_at,provenance_json FROM task WHERE id IN ("
                         + placeholders + ") AND created_by=? ORDER BY created_at DESC LIMIT " + MAX_TASKS,
                (rs, n) -> {
                    String taskId = rs.getString(1);
                    ContinuationAnchor anchor = anchors.get(taskId);
                    // A legacy trace can mention unrelated task IDs.
                    if (anchor == null && !belongsToSession(rs.getString(7), sessionId)) return null;
                    ConfirmationFact confirmation = confirmations.get(taskId);
                    String state = taskState(rs.getObject(3, Integer.class));
                    if (confirmation != null && confirmation.dispatchedTaskId() != null) {
                        state = taskState(confirmation.executionStatus());
                    }
                    return new ApprovalView(taskId, rs.getString(2),
                            state, rs.getString(4), rs.getString(5),
                            ChatTimestamps.toOffsetIso(rs.getObject(6, LocalDateTime.class)),
                            anchor == null ? null : anchor.runId(),
                            anchor == null ? null : anchor.toolCallId(),
                            anchor == null ? null : anchor.assistantMessageId(),
                            confirmation == null ? null : confirmation.dispatchedTaskId(),
                            confirmation == null ? null : confirmation.status());
                },
                scopedIds.toArray()).stream().filter(Objects::nonNull).toList();
    }

    private boolean belongsToSession(String encoded, String sessionId) {
        try {
            var saved = provenance.decode(encoded);
            return saved.source() != null && saved.source().type() == DispatchSource.Type.CHAT_SESSION
                    && sessionId.equals(saved.sessionId());
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static String taskState(Integer status) {
        if (status == null) return "UNKNOWN";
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
