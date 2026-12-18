package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.ChatTargetRef;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Join the live primary to its immutable submission without giving successors a new submission key. */
final class DraftAdmission {
    private DraftAdmission() {}

    private static final String SOURCE = """
            SELECT h.*,m.content,m.server_target_refs_json,t.active_run_id,
                   w.id AS continuation_id,w.answer_json,w.pending_tool_call_id
            FROM ai_chat_run_attempt a
            JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=a.session_id AND t.active_run_id=a.run_id
            JOIN ai_chat_session s ON s.id=t.session_id AND s.user_id=t.user_id
            JOIN sys_user u ON u.id=s.user_id AND u.status=1
            JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id AND r.session_id=s.id
            JOIN ai_chat_human_turn h ON h.turn_id=t.id AND h.session_id=s.id AND h.actor_id=t.user_id
            JOIN ai_chat_run_snapshot first_run ON first_run.run_id=h.run_id AND first_run.session_id=s.id
                AND first_run.run_order=h.run_order
            JOIN ai_chat_submission k ON k.run_id=h.run_id AND k.session_id=s.id AND k.user_id=h.actor_id
                AND k.state='ASSOCIATED' AND k.created_at<=first_run.created_at
                AND k.key_digest=h.submission_digest AND k.request_digest=h.request_digest
            JOIN ai_chat_message m ON m.session_id=s.id AND m.id=h.message_id
            LEFT JOIN ai_chat_continuation w ON w.successor_run_id=a.run_id
            LEFT JOIN ai_chat_context_state c ON c.session_id=s.id
            WHERE a.run_id=? AND s.id=? AND t.user_id=? AND s.archived_at IS NULL AND s.parent_session_id IS NULL
              AND a.status='RUNNING' AND a.finished_at IS NULL AND r.status='RUNNING' AND r.finished=FALSE
              AND t.status='RUNNING' AND t.finished_at IS NULL
              AND m.role='user' AND m.tool_name IS NULL AND m.tool_call_id IS NULL
              AND m.process_data='{"executionMode":"BUILD"}'
              AND c.branch_source_session_id IS NULL AND c.branch_from_message_id IS NULL AND c.branch_boundary IS NULL
              AND ((c.session_id IS NULL AND h.context_revision IS NULL AND NOT EXISTS (
                    SELECT 1 FROM ai_chat_context_revision v WHERE v.session_id=s.id))
                OR (c.revision=COALESCE(h.context_revision,0) AND EXISTS (
                    SELECT 1 FROM ai_chat_context_entry e WHERE e.session_id=s.id AND e.revision=c.revision
                    AND e.source_session_id=s.id AND e.source_message_id=m.id)))
              AND NOT EXISTS (SELECT 1 FROM ai_chat_submission x WHERE x.run_id=h.run_id
                    AND (x.user_id<>k.user_id OR x.key_digest<>k.key_digest))
              AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot x WHERE x.session_id=s.id
                    AND (x.run_order>r.run_order OR (x.finished=FALSE AND x.run_id<>r.run_id)))
              AND NOT EXISTS (SELECT 1 FROM ai_chat_turn x WHERE x.session_id=s.id AND x.id<>t.id
                    AND (x.status='RUNNING' OR x.created_at>t.created_at OR (x.created_at=t.created_at AND x.id>t.id)))
            """ + DraftLineage.SAME_SCOPE + ChatSessionLinks.UNMANAGED;

    static HumanTurnProof.DraftProof verify(JdbcTemplate jdbc, SensitiveDataFilter filter, OrchestratorRequest request,
                                             List<Long> steers, boolean provisional) {
        String session = request.getSessionId();
        String run = request.getRun().runId();
        long actor = request.getUserId();
        var resume = request.getResume();
        var root = jdbc.query(SOURCE, rs -> {
            if (!rs.next() || !session.equals(rs.getString("session_id")) || !run.equals(rs.getString("active_run_id"))
                    || !Objects.equals(rs.getString("server_target_refs_json"),
                    ChatTargetRef.writeServerColumn(AiChatService.capturedTargetRefs(request.getToolContext())))) return null;
            String content = rs.getString("content");
            if (content == null || !HumanTurnProof.digest(content).equals(rs.getString("message_digest"))) return null;
            if (resume == null ? !run.equals(rs.getString("run_id")) || rs.getString("continuation_id") != null
                    : !resume.continuationId().equals(rs.getString("continuation_id"))
                    || !resume.pendingToolCallId().equals(rs.getString("pending_tool_call_id"))
                    || !resume.pendingAnswer().equals(rs.getString("answer_json"))) return null;
            var proof = new HumanTurnProof.Proof(actor, session, rs.getString("turn_id"), rs.getString("run_id"),
                    rs.getString("submission_digest"), rs.getLong("message_id"), filter.filter(content));
            return rs.next() ? null : proof;
        }, run, session, actor);
        if (root == null) return null;
        var lineage = DraftLineage.verify(jdbc, actor, session, root.turnId(), root.runId(), run, root.messageId(),
                null, provisional);
        if (lineage == null) return null;
        var seen = new ArrayList<Long>();
        if (resume != null) {
            boolean found = false;
            for (var message : resume.messages()) {
                if (!(message instanceof UserMessage user) || user.getMetadata().containsKey(ContinuationPayload.REFERENCE)) continue;
                if (!(user.getMetadata().get(ContinuationPayload.USER_MESSAGE_ID) instanceof Long id)) return null;
                if (found) seen.add(id);
                else if (id == root.messageId() && root.question().equals(user.getText())) found = true;
            }
            if (!found) return null;
        }
        seen.addAll(steers);
        if (!seen.equals(lineage.steers())) return null;
        return new HumanTurnProof.DraftProof(root, run, lineage.inputs());
    }
}
