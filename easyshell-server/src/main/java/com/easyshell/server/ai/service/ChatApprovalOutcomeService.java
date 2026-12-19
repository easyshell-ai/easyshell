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

import java.util.ArrayList;
import java.util.List;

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
            var rows = jdbc.query("""
                    SELECT m.id,c.pending_tool_call_id,m.process_data
                    FROM ai_chat_continuation c
                    JOIN ai_chat_run_snapshot r ON r.run_id=c.suspended_run_id AND r.session_id=c.session_id
                    JOIN ai_chat_message m ON m.id=r.assistant_message_id AND m.session_id=c.session_id
                    WHERE c.wait_kind='RISK_CONFIRMATION' AND c.wait_ref=?
                    """, (rs, n) -> new Anchor(rs.getLong(1), rs.getString(2), rs.getString(3)), pendingTaskId);
            if (rows.size() != 1) return;
            Anchor anchor = rows.get(0);
            String processData = anchor.processData();
            if (processData == null || processData.isBlank()) return;
            JsonNode root = json.readTree(processData);
            if (!(root instanceof ObjectNode object)) return;
            JsonNode segments = object.get("serverSegments");
            if (!(segments instanceof ArrayNode array)) return;
            var segment = findToolSegment(array, pendingTaskId, anchor.toolCallId());
            if (segment == null) return;
            // The approval record supersedes the wait. Its decision does not prove execution success.
            boolean waiting = "WAITING".equals(segment.at("/toolOutcome/status").textValue());
            if (!waiting && answerJson.equals(segment.path("toolResult").asText())
                    && "COMPLETED".equals(segment.path("partStatus").asText())) return;
            if (waiting) segment.remove("toolOutcome");
            segment.put("toolResult", answerJson);
            segment.put("partStatus", "COMPLETED");
            ChatMessageServerSegments.protectTrace(object);
            jdbc.update("UPDATE ai_chat_message SET process_data=? WHERE id=? AND process_data=?",
                    json.writeValueAsString(object), anchor.messageId(), processData);
        } catch (RuntimeException | java.io.IOException failure) {
            log.warn("CHAT_APPROVAL_TOOL_RESULT_PATCH_FAILED task={} exception={}",
                    pendingTaskId, failure.getClass().getSimpleName());
        }
    }

    private static ObjectNode findToolSegment(ArrayNode segments, String approvalId, String providerCallId) {
        List<ObjectNode> exact = new ArrayList<>();
        List<ObjectNode> legacy = new ArrayList<>();
        for (JsonNode node : segments) {
            if (!(node instanceof ObjectNode segment) || !"tool".equals(segment.path("kind").asText())) continue;
            String storedApproval = segment.path("approvalTaskId").asText("");
            if (approvalId.equals(storedApproval)) {
                exact.add(segment);
            } else if (storedApproval.isBlank() && providerCallId != null && !providerCallId.isBlank()
                    && providerCallId.equals(segment.path("toolCallId").asText())) {
                legacy.add(segment);
            }
        }
        List<ObjectNode> candidates = exact.isEmpty() ? legacy : exact;
        return candidates.size() == 1 ? candidates.get(0) : null;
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
                            + "WHERE suspended_run_id=? AND session_id=? AND wait_kind='RISK_CONFIRMATION' "
                            + "AND answer_json IS NOT NULL ORDER BY created_at DESC",
                    (rs, n) -> new Decision(rs.getString(1), rs.getString(2)), event.runId(), event.sessionId());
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

    private record Anchor(long messageId, String toolCallId, String processData) { }
    private record Decision(String waitRef, String answerJson) { }
}
