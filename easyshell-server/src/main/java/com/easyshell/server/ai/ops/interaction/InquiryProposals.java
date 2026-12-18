package com.easyshell.server.ai.ops.interaction;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.ops.AiOpsAutoApproval;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import static cn.hutool.crypto.digest.DigestUtil.sha256Hex;

/** An explanation during approval belongs to the record, not to the suspended chat turn. */
@Service
@RequiredArgsConstructor
class InquiryProposals {

    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;
    private final AiOpsAutoApproval approvals;
    private final AiChatContinuationService continuations;
    private final SensitiveDataFilter secrets;
    private final ObjectMapper json;

    static BusinessException changed() {
        return BusinessException.coded(409, "OPS_INQUIRY_CHANGED");
    }

    PendingProposal current(String sessionId, Long actor, String taskId, boolean lock) {
        if (taskId == null || taskId.isBlank() || taskId.length() > 64) throw changed();
        if (lock && jdbc.queryForList("SELECT id FROM dispatch_confirmation WHERE pending_task_id=? AND submitted_by=? FOR UPDATE",
                String.class, taskId, actor).size() != 1) throw changed();
        var wait = continuations.findByWaitRef(taskId);
        var session = sessions.requireReadable(sessionId, actor);
        if (!actor.equals(session.getUserId())) throw BusinessException.coded(403, "ACCESS_DENIED");
        if (!sessionId.equals(session.getId()) || session.getArchivedAt() != null || wait == null
                || !actor.equals(wait.userId()) || !sessionId.equals(wait.sessionId()) || !taskId.equals(wait.waitRef())
                || !"WAITING".equals(wait.state())) throw changed();
        final ContinuationPayload payload;
        try {
            payload = continuations.payload(wait);
        } catch (IllegalStateException invalid) {
            throw changed();
        }
        if (payload.provider() == null || payload.provider().isBlank() || payload.model() == null || payload.model().isBlank()
                || !approvals.currentRepair(sessionId, actor, taskId, wait.id(), payload.pendingInvocationId(), lock)) throw changed();
        PendingProposal verified = jdbc.query("""
                SELECT c.id,c.version,c.pending_task_id,w.id AS wait_id,w.version AS wait_version,
                    c.risk_level,c.script_type,c.timeout_seconds,t.name,a.agent_id,a.generation,a.intent_json
                FROM ai_chat_continuation w
                JOIN dispatch_confirmation c ON c.pending_task_id=w.wait_ref AND c.submitted_by=w.user_id
                JOIN task t ON t.id=c.pending_task_id AND t.created_by=w.user_id AND t.source=c.source
                JOIN ai_ops_repair_attempt a ON a.pending_task_id=c.pending_task_id
                    AND a.session_id=w.session_id AND a.actor_id=w.user_id
                JOIN ai_ops_incident i ON i.id=a.incident_id AND i.session_id=a.session_id AND i.actor_id=a.actor_id
                WHERE w.session_id=? AND w.user_id=? AND w.wait_kind='RISK_CONFIRMATION' AND w.state='WAITING'
                    AND w.expires_at>CURRENT_TIMESTAMP(6) AND a.state='PENDING' AND a.dispatched_task_id IS NULL
                    AND c.source='ai_ops' AND c.status='pending' AND c.expires_at>CURRENT_TIMESTAMP(6)
                    AND c.consumed_at IS NULL AND c.dispatched_task_id IS NULL AND c.decided_at IS NULL
                    AND t.approval_status='pending' AND t.status=6
                    AND c.pending_task_id=? AND w.id=? AND w.version=? AND a.invocation_id=?
                LIMIT 2
                """ + (lock ? " FOR UPDATE" : ""), rs -> {
            if (!rs.next()) throw changed();
            JsonNode intent = read(rs.getString("intent_json"));
            String explanation = "Task: " + bound(secrets.filter(rs.getString("name")), 256)
                    + "\nHost: " + secrets.filter(rs.getString("agent_id")) + " (generation " + rs.getLong("generation") + ")"
                    + "\nRisk: " + rs.getString("risk_level") + "\nType: " + secrets.filter(rs.getString("script_type"))
                    + "\nTimeout (seconds): " + rs.getInt("timeout_seconds")
                    + "\nCause: " + bound(secrets.filter(intent.path("cause").asText()), 600)
                    + "\nBefore: " + conditions(intent.path("evidence").path("before"))
                    + "\nRetest: " + conditions(intent.path("evidence").path("after"));
            var proposal = new PendingProposal(rs.getString("pending_task_id"), rs.getString("id"),
                    rs.getInt("version"), rs.getString("wait_id"), rs.getLong("wait_version"),
                    payload.provider(), payload.model(), payload.loop().reasoningEffort(), explanation,
                    actor, sessionId, wait.suspendedRunId(), payload.pendingInvocationId());
            if (rs.next() || !taskId.equals(proposal.taskId())) throw changed();
            return proposal;
        }, sessionId, actor, taskId, wait.id(), wait.version(), payload.pendingInvocationId());
        // MySQL evaluates CURRENT_TIMESTAMP at statement start, before a locking read may block.
        if (lock && jdbc.queryForList("""
                SELECT c.id FROM dispatch_confirmation c JOIN ai_chat_continuation w ON w.wait_ref=c.pending_task_id
                WHERE c.id=? AND w.id=? AND c.expires_at>CURRENT_TIMESTAMP(6) AND w.expires_at>CURRENT_TIMESTAMP(6)
                """, String.class, verified.id(), verified.waitId()).size() != 1) throw changed();
        return verified;
    }

    private JsonNode read(String source) {
        try {
            return source == null ? json.createObjectNode() : json.readTree(source);
        } catch (JsonProcessingException malformed) {
            throw changed();
        }
    }

    private String conditions(JsonNode predicates) {
        var conditions = new ArrayList<String>();
        for (var predicate : predicates) {
            var test = predicate.path("condition");
            conditions.add("Probe " + test.path("probeId").asLong() + ": "
                    + bound(secrets.filter(test.path("metric").asText()), 100) + " "
                    + bound(secrets.filter(test.path("operator").asText()), 12) + " " + test.path("threshold").numberValue());
            if (conditions.size() == 12) break;
        }
        return String.join("; ", conditions);
    }

    private static String bound(String text, int size) {
        if (text == null) return "";
        if (text.length() <= size) return text;
        return text.substring(0, Character.isHighSurrogate(text.charAt(size - 1)) ? size - 1 : size);
    }

    record PendingProposal(String taskId, String id, int version, String waitId, long waitVersion,
                           String provider, String model, String reasoningEffort, String evidence,
                           long actor, String sessionId, String suspendedRun, String invocation) {
        String binding() {
            return sha256Hex(String.join("\0", sessionId, Long.toString(actor), taskId, id, Integer.toString(version),
                    waitId, Long.toString(waitVersion), suspendedRun, invocation, provider, model,
                    java.util.Objects.toString(reasoningEffort, ""), evidence));
        }
    }
}
