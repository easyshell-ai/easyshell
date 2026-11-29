package com.easyshell.server.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Projects an approved/rejected/expired/stale risk confirmation back onto the assistant
 * message that rendered the suspended tool call. The model turn already received the tool
 * result on resume; the historical transcript must show the same terminal state instead of
 * an infinite "running" tool row.
 */
@Service
public class ChatApprovalOutcomeService {
    private static final Logger log = LoggerFactory.getLogger(ChatApprovalOutcomeService.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public ChatApprovalOutcomeService(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Best-effort, never fails the approval/dispatch transaction. */
    public void patchPendingToolResult(String pendingTaskId, String answerJson) {
        if (pendingTaskId == null || pendingTaskId.isBlank() || answerJson == null) return;
        try {
            var rows = jdbc.query(
                    "SELECT suspended_run_id,pending_tool_call_id FROM ai_chat_continuation "
                            + "WHERE wait_kind='RISK_CONFIRMATION' AND wait_ref=? "
                            + "ORDER BY created_at DESC LIMIT 1",
                    (rs, n) -> new Anchor(rs.getString(1), rs.getString(2)), pendingTaskId);
            if (rows.isEmpty()) return;
            Anchor anchor = rows.get(0);
            if (anchor.runId() == null || anchor.runId().isBlank()
                    || anchor.toolCallId() == null || anchor.toolCallId().isBlank()) return;
            Long messageId = jdbc.query(
                    "SELECT assistant_message_id FROM ai_chat_run_snapshot WHERE run_id=?",
                    (rs, n) -> {
                        long value = rs.getLong(1);
                        return rs.wasNull() ? null : value;
                    }, anchor.runId()).stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
            if (messageId == null) return;
            String processData = jdbc.queryForObject(
                    "SELECT process_data FROM ai_chat_message WHERE id=?",
                    String.class, messageId);
            if (processData == null || processData.isBlank()) return;
            JsonNode root = json.readTree(processData);
            if (!(root instanceof ObjectNode object)) return;
            JsonNode segments = object.get("serverSegments");
            if (!(segments instanceof ArrayNode array)) return;
            boolean changed = false;
            for (JsonNode node : array) {
                if (!(node instanceof ObjectNode segment)) continue;
                if (!anchor.toolCallId().equals(segment.path("toolCallId").asText())) continue;
                if (!answerJson.equals(segment.path("toolResult").asText())) {
                    // The suspended segment carries a WAITING_CONFIRMATION placeholder; the
                    // historical transcript must show the terminal DISPATCHED/REJECTED answer.
                    segment.put("toolResult", answerJson);
                    changed = true;
                }
                if (!"COMPLETED".equals(segment.path("partStatus").asText())) {
                    segment.put("partStatus", "COMPLETED");
                    changed = true;
                }
            }
            if (changed) {
                jdbc.update("UPDATE ai_chat_message SET process_data=? WHERE id=?",
                        json.writeValueAsString(object), messageId);
            }
        } catch (RuntimeException | java.io.IOException failure) {
            log.warn("CHAT_APPROVAL_TOOL_RESULT_PATCH_FAILED task={} exception={}",
                    pendingTaskId, failure.getClass().getSimpleName());
        }
    }

    /**
     * Fast auto-approval can finish before the suspended run's assistant message is persisted,
     * so the direct patch had no message id to update. Re-apply the decision after the run
     * finalizer has bound its assistant message; the update is idempotent.
     */
    @EventListener
    public void onRunEnded(ChatRunEndedEvent event) {
        if (event == null || event.runId() == null || event.runId().isBlank()) return;
        try {
            var decisions = jdbc.query("SELECT wait_ref,answer_json FROM ai_chat_continuation "
                            + "WHERE suspended_run_id=? AND wait_kind='RISK_CONFIRMATION' "
                            + "AND answer_json IS NOT NULL ORDER BY created_at DESC",
                    (rs, n) -> new Decision(rs.getString(1), rs.getString(2)), event.runId());
            for (Decision decision : decisions) {
                patchPendingToolResult(decision.waitRef(), decision.answerJson());
            }
        } catch (RuntimeException failure) {
            log.warn("CHAT_APPROVAL_RUN_END_REPAIR_FAILED run={} exception={}", event.runId(),
                    failure.getClass().getSimpleName());
        }
    }

    /** A stale suspended run must stop being projected as WAITING_INPUT in the sidebar. */
    public void markSuspendedRunFailed(String runId) {
        if (runId == null || runId.isBlank()) return;
        try {
            int updated = jdbc.update("UPDATE ai_chat_run_snapshot SET status='FAILED' "
                    + "WHERE run_id=? AND status='WAITING_INPUT'", runId);
            if (updated > 0) {
                log.warn("CHAT_SUSPENDED_RUN_MARKED_FAILED runId={}", runId);
            }
        } catch (RuntimeException failure) {
            log.warn("CHAT_SUSPENDED_RUN_MARK_FAILED runId={} exception={}", runId,
                    failure.getClass().getSimpleName());
        }
    }

    private record Anchor(String runId, String toolCallId) { }
    private record Decision(String waitRef, String answerJson) { }
}
