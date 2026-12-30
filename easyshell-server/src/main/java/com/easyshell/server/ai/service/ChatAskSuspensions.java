package com.easyshell.server.ai.service;

import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/** Shared persistence rules for publishing, deciding and recovering durable questions. */
public final class ChatAskSuspensions {
    private ChatAskSuspensions() {}

    // Older questions have no requested_by. The continuation still identifies their deciding actor.
    static final String ASK_BINDING = """
            q.request_type='ASK' AND c.wait_ref=q.id AND c.session_id=q.session_id
            AND c.suspended_run_id=q.run_id AND (q.requested_by IS NULL OR c.user_id=q.requested_by)
            AND c.expires_at=q.expires_at AND (c.loop_kind='SUBAGENT'
                OR (c.loop_kind='MAIN' AND c.parent_continuation_id IS NULL AND c.parent_link_required=FALSE))
            AND c.wait_kind='QUESTION' AND c.pending_tool_name='askUser'
            """;
    static final String QUESTION_BINDING = "((" + ASK_BINDING + """
            ) OR (q.request_type='SKILL_APPROVAL' AND c.wait_ref=q.id AND c.session_id=q.session_id
                AND c.suspended_run_id=q.run_id AND c.user_id=q.requested_by AND c.expires_at=q.expires_at
                AND c.loop_kind='MAIN' AND c.wait_kind='QUESTION' AND c.pending_tool_name='runSkillScript'
                AND c.payload_version=%d AND q.request_version=1))
            """.formatted(ContinuationPayload.CURRENT_VERSION);
    private static final String ASK_UNANSWERED = """
            q.state='PENDING' AND q.answer_json IS NULL AND q.resolved_at IS NULL AND q.resolved_by IS NULL
            AND c.state='WAITING' AND c.successor_run_id IS NULL AND c.answer_json IS NULL
            AND c.payload_json IS NOT NULL AND c.payload_version IN (1,%d)
            """.formatted(ContinuationPayload.CURRENT_VERSION);
    static final String ASK_LINKED = """
            c.parent_link_required=FALSE AND c.parent_continuation_id IS NULL
            """;
    static final String ASK_WAITING = QUESTION_BINDING + " AND " + ASK_UNANSWERED + " AND " + ASK_LINKED;
    // A participant may answer their question without owning the right to supersede the turn.
    static final String REPLACEABLE_ASK_SCOPE = """
            q.request_type='ASK' AND q.run_id IS NOT NULL AND q.run_id<>''
            AND NOT EXISTS (SELECT 1 FROM ai_ops_start WHERE run_id=q.run_id)
            AND NOT EXISTS (SELECT 1 FROM host_security_scan WHERE ai_run_id=q.run_id)
            AND EXISTS (SELECT 1 FROM ai_chat_session s WHERE s.id=q.session_id AND s.user_id=q.requested_by
                AND s.parent_session_id IS NULL AND s.archived_at IS NULL
            """ + ChatSessionLinks.UNMANAGED + ")";
    static final String ASK_COMMITTED = QUESTION_BINDING + " AND ((" + ASK_UNANSWERED + """
            ) OR (q.state IN ('ANSWERED','SKIPPED','REJECTED') AND q.resolved_by=c.user_id
                AND c.answer_json IS NOT NULL AND (
                    (c.state IN ('READY','RESUMING') AND c.successor_run_id IS NULL AND c.payload_json IS NOT NULL)
                    OR (c.state='RESUMED' AND c.successor_run_id IS NOT NULL))))
            """;
    // A shared root's creator need not be the actor who executed the turn. Only a run
    // predating both projections may fall back to the creator without an attempt binding.
    private static final String MAIN_ASK_EXECUTION = """
            EXISTS (SELECT 1 FROM ai_chat_session s
                WHERE s.id=c.session_id AND s.parent_session_id IS NULL
                  AND (s.user_id=c.user_id OR (q.requested_by=c.user_id
                      AND NOT EXISTS (SELECT 1 FROM ai_ops_start WHERE run_id=c.suspended_run_id)
                      AND NOT EXISTS (SELECT 1 FROM host_security_scan WHERE ai_run_id=c.suspended_run_id)
            """ + ChatSessionLinks.UNMANAGED + """
                  ))
                  AND ((s.user_id=c.user_id
                        AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt a WHERE a.run_id=c.suspended_run_id)
                        AND NOT EXISTS (SELECT 1 FROM ai_chat_turn t WHERE t.active_run_id=c.suspended_run_id))
                    OR EXISTS (
                        SELECT 1 FROM ai_chat_run_attempt a JOIN ai_chat_turn t ON t.id=a.turn_id
                        WHERE a.run_id=c.suspended_run_id AND a.session_id=c.session_id
                          AND t.session_id=c.session_id AND t.user_id=c.user_id AND t.approval_task_id IS NULL
                          AND NOT EXISTS (SELECT 1 FROM ai_chat_turn other_turn
                              WHERE other_turn.active_run_id=a.run_id AND other_turn.id<>t.id)
                          AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt later
                              WHERE later.turn_id=t.id AND later.attempt_no>a.attempt_no)
                          AND ((t.active_run_id=a.run_id AND t.finished_at IS NULL AND a.finished_at IS NULL
                                AND a.last_error IS NULL
                                AND ((t.status='RUNNING' AND a.status='RUNNING' AND t.question_id IS NULL)
                                  OR (t.status='WAITING_QUESTION' AND a.status='SUSPENDED' AND t.question_id=q.id)))
                            OR (c.state='EXPIRED' AND t.status='CANCELLED' AND a.status='CANCELLED'
                                AND t.active_run_id IS NULL AND t.question_id IS NULL
                                AND t.finished_at IS NOT NULL AND a.finished_at IS NOT NULL
                                AND t.last_error IN ('QUESTION_EXPIRED','WAIT_EXPIRED') AND a.last_error=t.last_error)))))
            """;
    private static final String UNIQUE_SUSPENSION = """
            NOT EXISTS (SELECT 1 FROM ai_chat_continuation sibling
                WHERE sibling.session_id=c.session_id AND sibling.suspended_run_id=c.suspended_run_id
                  AND sibling.id<>c.id)
            """;
    static final String EXPIRABLE_ASK = """
            c.user_id>0 AND c.answer_json IS NULL AND c.successor_run_id IS NULL
            AND q.answer_json IS NULL AND q.resolved_by IS NULL AND q.request_version=1
            AND ((c.state='WAITING' AND c.payload_json IS NOT NULL AND c.resolved_at IS NULL)
              OR (c.state='EXPIRED' AND c.resolved_at IS NOT NULL AND q.state='EXPIRED'))
            AND ((q.state='PENDING' AND q.resolved_at IS NULL)
              OR (q.state='EXPIRED' AND q.resolved_at IS NOT NULL))
            AND ((c.loop_kind='MAIN' AND c.suspended_run_id<>'' AND c.wait_ref<>'' AND
            """ + MAIN_ASK_EXECUTION + """
                 )
              OR (c.loop_kind='SUBAGENT'
                  AND EXISTS (SELECT 1 FROM ai_chat_session s JOIN ai_chat_session ps ON ps.id=s.parent_session_id
                      WHERE s.id=c.session_id AND s.user_id=c.user_id AND s.id<>ps.id
                        AND (ps.parent_session_id IS NULL OR ps.user_id=c.user_id))))
            AND
            """ + ASK_BINDING + " AND " + ASK_LINKED + " AND " + UNIQUE_SUSPENSION;
    // A question deadline can commit before the run publishes WAITING_INPUT. Recover the
    // exact suspension so expiry can finish it without interpreting the question as an answer.
    private static final String RECOVERABLE_ASK = "((" + ASK_COMMITTED + ") OR ("
            + "q.state='EXPIRED' AND c.expires_at<=? AND c.payload_version IN (1,?) AND "
            + EXPIRABLE_ASK + "))";

    /** Lock in session -> question -> continuation order. Check expiry only after acquiring the lock. */
    static void lockQuestion(JdbcTemplate jdbc, String sessionId, Long userId, String runId,
                             String waitKind, String waitRef, String toolName, LocalDateTime expiresAt,
                             String loop, String call, ContinuationPayload payload) {
        boolean skill = SkillScriptTools.NAME.equals(toolName);
        if (!"QUESTION".equals(waitKind) || !skill && !"askUser".equals(toolName)) return;
        var matched = jdbc.query("""
                SELECT id,session_id,run_id,requested_by,request_type,state,expires_at,schema_json,question_text
                FROM ai_chat_question
                WHERE id=? AND request_version=1 AND answer_json IS NULL
                  AND resolved_at IS NULL AND resolved_by IS NULL FOR UPDATE
                """, (rs, n) -> Objects.equals(waitRef, rs.getString("id"))
                && Objects.equals(sessionId, rs.getString("session_id"))
                && Objects.equals(Objects.toString(runId, ""), Objects.toString(rs.getString("run_id"), ""))
                && Objects.equals(userId, rs.getObject("requested_by", Long.class))
                && "PENDING".equals(rs.getString("state"))
                && Objects.equals(expiresAt, rs.getObject("expires_at", LocalDateTime.class))
                && (skill ? AiChatQuestionService.SKILL_APPROVAL.equals(rs.getString("request_type"))
                    && SkillApproval.matches(rs.getString("schema_json"), rs.getString("question_text"),
                            waitRef, sessionId, userId, runId, loop, call, expiresAt, payload)
                    : "ASK".equals(rs.getString("request_type"))), waitRef);
        if (!matched.equals(List.of(true)) || expiresAt == null || !expiresAt.isAfter(StorageTime.now())) {
            throw new BusinessException(409, "QUESTION_RUN_ENDED");
        }
    }

    /** The provider consumes the claimed envelope. Verify it against the committed decision under the origin lock. */
    static boolean lockDecision(JdbcTemplate jdbc, ObjectMapper json, AiChatContinuationService.Row claim,
                                ContinuationPayload skillPayload) {
        boolean skill = SkillScriptTools.NAME.equals(claim.pendingToolName());
        String type = skill ? AiChatQuestionService.SKILL_APPROVAL : "ASK";
        if (!"QUESTION".equals(claim.waitKind()) || claim.userId() <= 0 || claim.waitRef().isBlank()
                || !("MAIN".equals(claim.loopKind()) || "SUBAGENT".equals(claim.loopKind()))
                || claim.answerJson() == null) return false;
        var matches = jdbc.query("""
                SELECT q.id,q.session_id,q.run_id,q.request_type,q.requested_by,q.expires_at,q.state,q.answer_json,
                       q.schema_json,q.question_text,
                       i.continuation_id,i.session_id AS input_session,i.run_id AS input_run,i.execution_user_id,
                       i.requested_by AS input_actor,i.input_kind,i.source_ref,i.delivery,i.decision
                FROM ai_chat_question q LEFT JOIN ai_chat_input i ON i.continuation_id=?
                WHERE q.id=? AND q.request_version=1 AND q.resolved_at IS NOT NULL AND q.resolved_by=? FOR UPDATE
                """, (rs, n) -> {
            String state = rs.getString("state");
            Long requester = rs.getObject("requested_by", Long.class);
            if (!claim.waitRef().equals(rs.getString("id")) || !type.equals(rs.getString("request_type"))
                    || !claim.sessionId().equals(rs.getString("session_id"))
                    || !claim.suspendedRunId().equals(Objects.toString(rs.getString("run_id"), ""))
                    || !claim.expiresAt().equals(rs.getObject("expires_at", LocalDateTime.class))
                    || requester != null && !claim.userId().equals(requester)) {
                return false;
            }
            if (skill) {
                String schema = rs.getString("schema_json");
                if (requester == null || !"MAIN".equals(claim.loopKind())
                        || !SkillApproval.matchesDecision(claim, state, rs.getString("answer_json"), schema)
                        || skillPayload != null && !SkillApproval.matches(schema, rs.getString("question_text"),
                                claim.waitRef(), claim.sessionId(), claim.userId(), claim.suspendedRunId(),
                                claim.loopKind(), claim.pendingToolCallId(), claim.expiresAt(), skillPayload)) return false;
            } else if (!matchesDecision(json, claim.waitRef(), state, rs.getString("answer_json"), claim.answerJson())) {
                return false;
            }
            // Before input tracking, ASK had neither a requester nor a decision reference.
            if (rs.getString("continuation_id") == null) return requester == null;
            return claim.id().equals(rs.getString("continuation_id")) && "DECISION".equals(rs.getString("delivery"))
                    && type.equals(rs.getString("input_kind")) && state.equals(rs.getString("decision"))
                    && claim.waitRef().equals(rs.getString("source_ref"))
                    && claim.sessionId().equals(rs.getString("input_session"))
                    && claim.suspendedRunId().equals(Objects.toString(rs.getString("input_run"), ""))
                    && claim.userId().equals(rs.getLong("execution_user_id"))
                    && claim.userId().equals(rs.getObject("input_actor", Long.class));
        }, claim.id(), claim.waitRef(), claim.userId());
        return matches.equals(List.of(true));
    }

    static boolean matchesDecision(ObjectMapper json, String id, String state, String stored, String envelope) {
        var reader = json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        try {
            var result = reader.readTree(envelope);
            if (result == null || !id.equals(result.path("questionId").textValue())
                    || !state.equals(result.path("status").textValue())) return false;
            if ("SKIPPED".equals(state) || "REJECTED".equals(state)) return stored == null && result.size() == 2;
            if (!"ANSWERED".equals(state) || stored == null || result.size() != 3) return false;
            var answer = result.path("answer");
            var values = answer.path("values");
            String text = answer.path("text").textValue();
            if (answer.size() != 2 || !values.isArray() || values.size() > 10 || text == null || text.length() > 4000
                    || values.isEmpty() && text.isBlank()) return false;
            for (var value : values) {
                if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > 200) return false;
            }
            return answer.equals(reader.readTree(stored));
        } catch (JsonProcessingException malformed) {
            return false;
        }
    }

    enum Interruption { NO_QUESTION, MATCHED, CONFLICT }

    /** Historical plan confirmations and synthetic delegate waits have no user question. */
    static Interruption lockForInterruption(JdbcTemplate jdbc, AiChatContinuationService.Row wait) {
        boolean repeated = "REPEATED_CALL".equals(wait.waitKind());
        if (!repeated && (!"QUESTION".equals(wait.waitKind()) || "delegateTask".equals(wait.pendingToolName()))) {
            return Interruption.NO_QUESTION;
        }
        String type = !repeated && wait.pendingToolName().startsWith("mcpLookup_")
                ? AiChatQuestionService.MCP_APPROVAL : !repeated && SkillScriptTools.NAME.equals(wait.pendingToolName())
                ? AiChatQuestionService.SKILL_APPROVAL : "ASK";
        var matches = jdbc.query("""
                SELECT id,session_id,run_id,request_type,requested_by,request_version,expires_at,
                       state,answer_json,resolved_at,resolved_by
                FROM ai_chat_question WHERE id=? FOR UPDATE
                """, (rs, n) -> wait.waitRef().equals(rs.getString("id"))
                && wait.sessionId().equals(rs.getString("session_id"))
                && wait.suspendedRunId().equals(Objects.toString(rs.getString("run_id"), ""))
                && type.equals(rs.getString("request_type")) && rs.getLong("request_version") == 1
                && (rs.getObject("requested_by") == null || wait.userId().equals(rs.getLong("requested_by")))
                && wait.expiresAt().equals(rs.getObject("expires_at", LocalDateTime.class))
                && (rs.getObject("resolved_by") == null || wait.userId().equals(rs.getLong("resolved_by")))
                && (!"PENDING".equals(rs.getString("state")) || rs.getString("answer_json") == null
                    && rs.getObject("resolved_at") == null && rs.getObject("resolved_by") == null), wait.waitRef());
        if (matches.isEmpty()) return Interruption.NO_QUESTION;
        return matches.equals(List.of(true)) ? Interruption.MATCHED : Interruption.CONFLICT;
    }

    /** Run in the startup transaction before interrupting other unfinished snapshots.
     * A fast answer may already have committed with READY or even handed off to a successor. */
    public static void recover(JdbcTemplate jdbc) {
        var now = StorageTime.now();
        jdbc.update("""
                UPDATE ai_chat_run_snapshot r SET status='WAITING_INPUT',finished=TRUE
                WHERE r.finished=FALSE AND r.status='RUNNING' AND EXISTS (
                    SELECT 1 FROM ai_chat_continuation c JOIN ai_chat_question q ON q.id=c.wait_ref
                    WHERE c.session_id=r.session_id AND c.suspended_run_id=r.run_id AND
                """ + RECOVERABLE_ASK + " AND " + ASK_LINKED + ")", now, ContinuationPayload.CURRENT_VERSION);
        repairReplacedAsks(jdbc);
    }

    /** Older admissions recorded the explicit decision and closed the turn but left its snapshot waiting. */
    static void repairReplacedAsks(JdbcTemplate jdbc) {
        jdbc.update("""
                UPDATE ai_chat_run_snapshot r SET status='CANCELLED'
                WHERE r.finished=TRUE AND r.status='WAITING_INPUT' AND EXISTS (
                    SELECT 1 FROM ai_chat_continuation c
                    JOIN ai_chat_question q ON q.id=c.wait_ref
                    JOIN ai_chat_input i ON i.continuation_id=c.id
                    JOIN ai_chat_run_attempt a ON a.run_id=c.suspended_run_id AND a.session_id=c.session_id
                    JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=c.session_id AND t.user_id=c.user_id
                    JOIN ai_chat_session s ON s.id=c.session_id AND s.user_id=c.user_id AND s.parent_session_id IS NULL
                    WHERE c.session_id=r.session_id AND c.suspended_run_id=r.run_id AND c.loop_kind='MAIN'
                      AND c.state='CANCELLED' AND c.successor_run_id IS NULL AND c.answer_json IS NULL
                      AND c.payload_version IN (1,?) AND c.payload_json IS NULL AND c.resolved_at IS NOT NULL
                      AND q.state='CANCELLED' AND q.requested_by=c.user_id AND q.resolved_by=c.user_id
                      AND q.answer_json IS NULL AND q.resolved_at=c.resolved_at
                      AND i.delivery='DECISION' AND i.input_kind='ASK' AND i.decision='CANCELLED'
                      AND i.source_ref=q.id AND i.session_id=c.session_id AND i.run_id=a.run_id
                      AND i.requested_by=c.user_id AND i.execution_user_id=c.user_id
                      AND a.status='CANCELLED' AND t.status='CANCELLED' AND t.active_run_id IS NULL
                      AND t.question_id IS NULL AND t.approval_task_id IS NULL
                      AND a.finished_at IS NOT NULL AND t.finished_at IS NOT NULL
                      AND a.last_error='SUPERSEDED_BY_USER_MESSAGE' AND t.last_error=a.last_error AND
                """ + ASK_BINDING + " AND " + UNIQUE_SUSPENSION + ")", ContinuationPayload.CURRENT_VERSION);
    }
}
