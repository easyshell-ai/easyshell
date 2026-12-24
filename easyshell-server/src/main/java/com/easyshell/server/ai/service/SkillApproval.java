package com.easyshell.server.ai.service;

import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.service.AiChatQuestionService.SkillExecution;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Private invocation envelope in the question row. Only the review is exposed to the client. */
record SkillApproval(String questionId, String sessionId, long actor, String runId, String callId,
                     String invocationId, String argumentsDigest, String catalogRevision, String expiresAt, SkillExecution review,
                     List<String> resources) {
    static final String OPTION = "APPROVE_SKILL";
    private static final ObjectMapper JSON = new ObjectMapper();

    ObjectNode schema() {
        var schema = JSON.createObjectNode().put("allowText", false);
        schema.putArray("options").add(OPTION);
        schema.set("invocation", JSON.valueToTree(this));
        return schema;
    }

    static SkillApproval read(String schema) {
        try {
            var approval = JSON.treeToValue(JSON.readTree(schema).path("invocation"), SkillApproval.class);
            if (approval != null && approval.review() != null) return approval;
        } catch (JsonProcessingException invalid) {
            // A malformed private envelope has no authority.
        }
        return null;
    }

    static SkillApproval unclaimed(String schema, String question, String id, String session, Long user,
                                   String run, String call, String invocation, LocalDateTime deadline) {
        var approval = read(schema);
        if (approval == null || !approval.schema().toString().equals(schema)
                || !id.equals(approval.questionId()) || !session.equals(approval.sessionId())
                || !user.equals(approval.actor()) || !run.equals(approval.runId()) || !call.equals(approval.callId())
                || !deadline.toString().equals(approval.expiresAt()) || !question.equals(approval.review().path())
                || !invocation.equals(approval.invocationId())) return null;
        return approval;
    }

    /** SuspendedToolBatch has validated the primary BUILD turn and the script capability's origin. */
    static boolean matches(String schema, String question, String id, String session, Long user, String run,
                           String loop, String call, LocalDateTime deadline, ContinuationPayload payload) {
        if (!"MAIN".equals(loop) || !payload.matchesApprovalCall(call, SkillScriptTools.NAME, session, user)) return false;
        var approval = unclaimed(schema, question, id, session, user, run, call, payload.pendingInvocationId(), deadline);
        if (approval == null) return false;
        var turn = payload.turnState();
        var args = payload.turnToolCalls().get(payload.completedResponses().size()).arguments();
        return JSON.createObjectNode().put("sha256", approval.argumentsDigest()).toString().equals(args)
                && turn.tools().batch().stream().anyMatch(tool -> SkillScriptTools.NAME.equals(tool.capabilityKey())
                        && tool.revision().equals(approval.catalogRevision()));
    }

    /** Commit the exact review and wait identity to the human decision before the payload is cleared. */
    static String answer(String schema, String continuationId) {
        var answer = JSON.createObjectNode().put("source", "HUMAN").put("text", "")
                .put("approvalDigest", HumanTurnProof.digest(continuationId + "\n" + schema));
        answer.putArray("values").add(OPTION);
        return answer.toString();
    }

    static boolean matchesDecision(AiChatContinuationService.Row wait, String state, String stored, String schema) {
        String receipt = JSON.createObjectNode().put("status", state).put("questionId", wait.waitRef()).toString();
        return receipt.equals(wait.answerJson()) && ("REJECTED".equals(state) && stored == null
                || "ANSWERED".equals(state) && answer(schema, wait.id()).equals(stored));
    }

    /** A live primary attempt must still own the session. A successor must immediately follow this origin. */
    static boolean lockAttempt(JdbcTemplate jdbc, AiToolContext context, String run, String origin) {
        var matches = jdbc.query("""
                SELECT s.id,r.run_id,p.run_id AS origin_id FROM ai_chat_session s
                JOIN sys_user u ON u.id=s.user_id AND u.status=1
                JOIN ai_chat_run_snapshot r ON r.session_id=s.id AND r.run_id=? AND r.status='RUNNING' AND r.finished=FALSE
                JOIN ai_chat_turn t ON t.session_id=s.id AND t.active_run_id=r.run_id AND t.user_id=u.id
                    AND t.status='RUNNING' AND t.finished_at IS NULL
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.run_id=r.run_id AND a.session_id=s.id
                    AND a.status='RUNNING' AND a.finished_at IS NULL
                LEFT JOIN ai_chat_run_attempt p ON p.turn_id=t.id AND p.session_id=s.id AND p.attempt_no=a.attempt_no-1
                    AND p.status='SUSPENDED' AND p.last_error='SUPERSEDED_BY_RESUME'
                WHERE s.id=? AND s.user_id=? AND s.archived_at IS NULL AND s.parent_session_id IS NULL
                    AND s.resource_agent_id IS NULL AND s.workspace_cluster_id IS NULL
                """ + ChatSessionLinks.UNMANAGED + " FOR UPDATE",
                (rs, n) -> context.sessionId().equals(rs.getString("id")) && run.equals(rs.getString("run_id"))
                        && (origin == null || origin.equals(rs.getString("origin_id"))),
                run, context.sessionId(), context.userId());
        return matches.equals(List.of(true));
    }

    /** The worker probes cancellation after its health check, before POST and while waiting for the result.
     * Read only indexed authority metadata; never hold a database lock across a worker call. */
    BooleanSupplier withdrawalGuard(JdbcTemplate jdbc, String successor, LocalDateTime deadline) {
        var withdrawn = new AtomicBoolean();
        return () -> {
            if (withdrawn.get() || !deadline.isAfter(StorageTime.now())) return true;
            try {
                var active = jdbc.query("""
                        SELECT s.id,r.run_id,e.id FROM ai_chat_session s
                        JOIN sys_user u ON u.id=s.user_id AND u.status=1
                        JOIN ai_chat_run_snapshot r ON r.session_id=s.id AND r.run_id=? AND r.finished=FALSE AND r.status='RUNNING'
                        JOIN ai_extension e ON e.id=? AND e.kind='SKILL' AND e.enabled=TRUE AND e.approval_mode='AUTO'
                            AND e.revision=?
                        WHERE s.id=? AND s.user_id=? AND s.archived_at IS NULL AND s.parent_session_id IS NULL
                            AND s.resource_agent_id IS NULL AND s.workspace_cluster_id IS NULL
                        """ + ChatSessionLinks.UNMANAGED, (rs, n) -> sessionId.equals(rs.getString(1))
                        && successor.equals(rs.getString(2)) && review.skillId().equals(rs.getString(3)),
                        successor, review.skillId(), review.revision(), sessionId, actor);
                if (!active.equals(List.of(true))) withdrawn.set(true);
            } catch (RuntimeException unavailable) {
                withdrawn.set(true);
            }
            return withdrawn.get() || !deadline.isAfter(StorageTime.now());
        };
    }
}
