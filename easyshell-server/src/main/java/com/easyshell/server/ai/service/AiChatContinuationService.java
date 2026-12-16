package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

/**
 * Durable suspension record. The table owns the state machine; payload_json is cleared as soon
 * as a record reaches a terminal state so tool output is not retained longer than the run.
 */
@Service
public class AiChatContinuationService {
    private static final Logger log = LoggerFactory.getLogger(AiChatContinuationService.class);
    public static final String WAITING = "WAITING";
    public static final String READY = "READY";
    public static final String RESUMING = "RESUMING";
    public static final String RESUMED = "RESUMED";
    public static final String CANCELLED = "CANCELLED";
    public static final String EXPIRED = "EXPIRED";
    public static final String INTERRUPTED = "INTERRUPTED";
    public static final String STALE = "STALE";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AiSessionAccess sessionAccess;
    private final TransactionTemplate transaction;
    private final Object[] claimLocks = IntStream.range(0, 64).mapToObj(ignored -> new Object()).toArray();

    @Value("${ai.question.default-ttl:PT24H}")
    private Duration defaultQuestionTtl = Duration.ofHours(24);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatNotificationService notifications;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatTurnService chatTurns;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher events;

    public AiChatContinuationService(JdbcTemplate jdbc, ObjectMapper json,
                                     PlatformTransactionManager transactions) {
        this(jdbc, json, transactions, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiChatContinuationService(JdbcTemplate jdbc, ObjectMapper json,
                                     PlatformTransactionManager transactions, AiSessionAccess sessionAccess) {
        this.jdbc = jdbc;
        this.json = json;
        this.sessionAccess = sessionAccess;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Row(String id, String sessionId, Long userId, String suspendedRunId, String loopKind,
                      String waitKind, String waitRef, String pendingToolCallId, String pendingToolName,
                      String state, long version, int payloadVersion, String payloadJson,
                      String contextFingerprint, String authorizationDigest, String runtimeDigest,
                      String answerJson, String parentContinuationId,
                      LocalDateTime createdAt, LocalDateTime expiresAt, String successorRunId) {
        /** Compatibility constructor for callers/tests created before the fingerprint split. */
        public Row(String id, String sessionId, Long userId, String suspendedRunId, String loopKind,
                   String waitKind, String waitRef, String pendingToolCallId, String pendingToolName,
                   String state, long version, int payloadVersion, String payloadJson,
                   String contextFingerprint, String answerJson, String parentContinuationId,
                   LocalDateTime createdAt, LocalDateTime expiresAt) {
            this(id, sessionId, userId, suspendedRunId, loopKind, waitKind, waitRef,
                    pendingToolCallId, pendingToolName, state, version, payloadVersion, payloadJson,
                    contextFingerprint, null, null, answerJson, parentContinuationId, createdAt, expiresAt, null);
        }
    }

    public record Fingerprint(String authorizationDigest, String runtimeDigest, String combined) { }

    public record Ready(String id, String waitKind) { }
    public record PendingDispatch(String pendingTaskId, String runId, LocalDateTime expiresAt) { }

    public boolean suspendEnabled() { return true; }

    public Duration defaultQuestionTtl() {
        long seconds = Math.max(60, Math.min(604800, defaultQuestionTtl.toSeconds()));
        return Duration.ofSeconds(seconds);
    }

    /** Called before a suspension record is written; there may only be one active record per session. */
    public String createWaiting(String sessionId, Long userId, String suspendedRunId, String loopKind,
                                String waitKind, String waitRef, String pendingToolCallId,
                                String pendingToolName, ContinuationPayload payload,
                                String fingerprint, LocalDateTime expiresAt) {
        return createWaiting(sessionId, userId, suspendedRunId, loopKind, waitKind, waitRef,
                pendingToolCallId, pendingToolName, payload, fingerprint, expiresAt, null);
    }

    public String createWaiting(String sessionId, Long userId, String suspendedRunId, String loopKind,
                                String waitKind, String waitRef, String pendingToolCallId,
                                String pendingToolName, ContinuationPayload payload,
                                String fingerprint, LocalDateTime expiresAt, String parentContinuationId) {
        return createWaitingWithFingerprint(sessionId, userId, suspendedRunId, loopKind, waitKind, waitRef,
                pendingToolCallId, pendingToolName, payload,
                new Fingerprint(null, null, fingerprint), expiresAt, parentContinuationId);
    }

    public String createWaitingWithFingerprint(String sessionId, Long userId, String suspendedRunId,
                                               String loopKind, String waitKind, String waitRef,
                                               String pendingToolCallId, String pendingToolName,
                                               ContinuationPayload payload, Fingerprint fingerprint,
                                               LocalDateTime expiresAt) {
        return createWaitingWithFingerprint(sessionId, userId, suspendedRunId, loopKind, waitKind,
                waitRef, pendingToolCallId, pendingToolName, payload, fingerprint, expiresAt, null);
    }

    public String createWaitingWithFingerprint(String sessionId, Long userId, String suspendedRunId,
                                               String loopKind, String waitKind, String waitRef,
                                               String pendingToolCallId, String pendingToolName,
                                               ContinuationPayload payload, Fingerprint fingerprint,
                                               LocalDateTime expiresAt, String parentContinuationId) {
        return createWaitingWithFingerprint(sessionId, userId, suspendedRunId, loopKind, waitKind, waitRef,
                pendingToolCallId, pendingToolName, payload, fingerprint, expiresAt, parentContinuationId, false);
    }

    public String createWaitingWithFingerprint(String sessionId, Long userId, String suspendedRunId,
                                               String loopKind, String waitKind, String waitRef,
                                               String pendingToolCallId, String pendingToolName,
                                               ContinuationPayload payload, Fingerprint fingerprint,
                                               LocalDateTime expiresAt, String parentContinuationId,
                                               boolean parentLinkRequired) {
        Fingerprint stable = fingerprint == null ? new Fingerprint(null, null, "") : fingerprint;
        CreatedSuspension suspension = transaction.execute(status -> {
            String initialAnswer = "RISK_CONFIRMATION".equals(waitKind) && payload.pendingInvocationId() != null
                    ? lockShellApprovalDecision(sessionId, userId, payload.pendingInvocationId(), waitRef)
                    : null;
            List<String> active = jdbc.query("SELECT id FROM ai_chat_continuation WHERE session_id=? "
                            + "AND state IN ('WAITING','READY','RESUMING') FOR UPDATE",
                    (rs, n) -> rs.getString(1), sessionId);
            if (!active.isEmpty()) throw new BusinessException(409, "SESSION_ALREADY_WAITING");
            String created = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,"
                            + "wait_kind,wait_ref,pending_tool_call_id,pending_tool_name,state,version,"
                            + "payload_version,payload_json,context_fingerprint,authorization_digest,"
                            + "runtime_digest,parent_continuation_id,parent_link_required,answer_json,created_at,expires_at) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,1,?,?,?,?,?,?,?,?,NOW(6),?)",
                    created, sessionId, userId, suspendedRunId == null ? "" : suspendedRunId, loopKind,
                    waitKind, waitRef, pendingToolCallId, pendingToolName, initialAnswer == null ? WAITING : READY,
                    payload.payloadVersion(),
                    write(payload), stable.combined(), stable.authorizationDigest(), stable.runtimeDigest(),
                    parentContinuationId, parentLinkRequired, initialAnswer, expiresAt);
            if ("QUESTION".equals(waitKind) && waitRef != null && waitRef.startsWith("child:")) {
                // The child becomes claimable only once this exact parent wait commits with its link.
                linkParent(waitRef.substring("child:".length()), created);
            }
            return new CreatedSuspension(created, initialAnswer != null);
        });
        if (!suspension.ready() && events != null && "RISK_CONFIRMATION".equals(waitKind)) {
            try {
                events.publishEvent(new ChatContinuationWaitingEvent(sessionId, userId, waitKind, waitRef));
            } catch (RuntimeException ignored) {
                // Auto-approve reconciliation remains the fallback when a listener is unavailable.
            }
        }
        return suspension.id();
    }

    private record CreatedSuspension(String id, boolean ready) { }
    private record ShellApprovalDecision(String status, String dispatchedTaskId, String source) { }

    /** Acquire the approval row before the continuation, in the same order as a Task Center decision. */
    private String lockShellApprovalDecision(String sessionId, Long userId, String invocationId, String approvalTaskId) {
        var decisions = jdbc.query("""
                SELECT c.status,c.dispatched_task_id,c.source FROM dispatch_confirmation c
                 WHERE c.pending_task_id=? AND c.submitted_by=? AND EXISTS (
                     SELECT 1 FROM ai_chat_shell_invocation i
                      WHERE i.invocation_id=? AND i.session_id=? AND i.actor_user_id=c.submitted_by
                        AND i.approval_task_id=c.pending_task_id
                 ) FOR UPDATE
                """, (rs, n) -> new ShellApprovalDecision(rs.getString(1), rs.getString(2), rs.getString(3)),
                approvalTaskId, userId, invocationId, sessionId);
        if (decisions.size() != 1) throw new BusinessException(409, "Shell approval invocation does not match");
        ShellApprovalDecision decision = decisions.get(0);
        if ("pending".equals(decision.status())) return null;
        var answer = json.createObjectNode().put("confirmationTaskId", approvalTaskId);
        switch (decision.status()) {
            case "approved" -> {
                if (com.easyshell.server.ai.ops.AiOpsCollectorApprovals.SOURCE.equals(decision.source())) {
                    answer.put("status", "COLLECTOR_APPROVED");
                } else if (decision.dispatchedTaskId() == null) {
                    answer.put("status", "OUTCOME_UNKNOWN");
                } else {
                    answer.put("status", "DISPATCHED");
                    answer.put("taskId", decision.dispatchedTaskId());
                }
            }
            case "rejected" -> answer.put("status", "REJECTED");
            case "expired" -> answer.put("status", "EXPIRED");
            default -> throw new BusinessException(409, "Unknown shell approval status");
        }
        return answer.toString();
    }

    public Row find(String id) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE id=?", (rs, n) -> row(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void linkParent(String childContinuationId, String parentContinuationId) {
        int updated = jdbc.update("""
                UPDATE ai_chat_continuation SET parent_continuation_id=?,version=version+1
                 WHERE id=? AND parent_continuation_id IS NULL AND state IN ('WAITING','READY','RESUMING')
                """, parentContinuationId, childContinuationId);
        if (updated == 0) {
            Row child = find(childContinuationId);
            if (child == null || !parentContinuationId.equals(child.parentContinuationId())) {
                throw new BusinessException(409, "Delegated continuation link does not match");
            }
        }
    }

    public Row findChildSuspension(String sessionId, String suspendedRunId) {
        List<Row> rows = jdbc.query("""
                SELECT * FROM ai_chat_continuation
                 WHERE session_id=? AND suspended_run_id=? AND loop_kind='SUBAGENT'
                   AND state IN ('WAITING','READY','RESUMING')
                 LIMIT 2
                """, (rs, n) -> row(rs), sessionId, suspendedRunId);
        return rows.size() == 1 ? rows.get(0) : null;
    }

    public void interruptUnlinkedChild(String id) {
        var children = jdbc.query("""
                SELECT * FROM ai_chat_continuation
                 WHERE id=? AND parent_link_required=TRUE AND parent_continuation_id IS NULL
                   AND state IN ('WAITING','READY')
                """, (rs, n) -> row(rs), id);
        if (children.isEmpty()) return;
        Row child = children.get(0);
        if (finish(child, INTERRUPTED, CANCELLED, true) && chatTurns != null) {
            chatTurns.markRunFailed(child.sessionId(), child.suspendedRunId(), INTERRUPTED);
        }
    }

    /** A resumed child run finished: hand its result to the waiting parent plan or tool loop. */
    public String childFinished(String childContinuationId, String status, String content) {
        if (childContinuationId == null) return null;
        return transaction.execute(tx -> {
            Row child = find(childContinuationId);
            if (child == null || child.parentContinuationId() == null) return null;
            Row parent = find(child.parentContinuationId());
            if (parent == null || !WAITING.equals(parent.state())
                    || !"SUBAGENT".equals(child.loopKind())) return null;
            String answer = "{\"childSessionId\":" + writeString(child.sessionId())
                    + ",\"status\":" + writeString(status == null ? "COMPLETED" : status)
                    + ",\"content\":" + writeString(content == null ? "" : content) + "}";
            Ready ready = markReady(parent.waitRef(), parent.waitKind(), answer);
            return ready == null ? null : ready.id();
        });
    }

    private String writeString(String value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot encode child result", failure);
        }
    }

    public Row findByWaitRef(String waitRef) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE wait_ref=? "
                + "ORDER BY created_at DESC LIMIT 1", (rs, n) -> row(rs), waitRef);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public String activeParentContinuationId(String childSessionId) {
        List<String> rows = jdbc.query("SELECT c.id FROM ai_chat_continuation c JOIN ai_chat_session s "
                        + "ON s.parent_session_id=c.session_id WHERE s.id=? "
                        + "AND c.state IN ('WAITING','READY','RESUMING') ORDER BY c.created_at DESC LIMIT 1",
                (rs, n) -> rs.getString(1), childSessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Row findActiveBySession(String sessionId) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE session_id=? "
                        + "AND state IN ('WAITING','READY','RESUMING') ORDER BY created_at DESC LIMIT 1",
                (rs, n) -> row(rs), sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Include committed handoffs, but never borrow a wait from a later turn in this session. */
    public Row findScanWait(String sessionId, Long actor, String runId) {
        return jdbc.query("""
                SELECT * FROM ai_chat_continuation
                WHERE session_id=? AND user_id=? AND suspended_run_id=?
                ORDER BY created_at DESC LIMIT 1
                """, (rs, n) -> row(rs), sessionId, actor, runId).stream().findFirst().orElse(null);
    }

    public String payloadJson(String id) {
        Row row = find(id);
        return row == null ? null : row.payloadJson();
    }

    public ContinuationPayload payload(Row row) {
        if (row.payloadJson() == null) throw new IllegalStateException("Continuation payload missing");
        if (!supportedVersion(row.payloadVersion())) {
            throw new IllegalStateException("Unknown continuation payload version " + row.payloadVersion());
        }
        try {
            var payload = json.readValue(row.payloadJson(), ContinuationPayload.class);
            if (payload.payloadVersion() != row.payloadVersion()
                    || row.payloadVersion() == 1 && payload.repeatedGuard() != null
                    && payload.repeatedGuard().turnState() != null) {
                throw new IllegalStateException("Invalid continuation version envelope");
            }
            return payload;
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot decode continuation payload", failure);
        }
    }

    private static boolean supportedVersion(int version) {
        return version == 1 || version == ContinuationPayload.CURRENT_VERSION;
    }

    public String activeRunId(String sessionId) {
        List<String> rows = jdbc.query("SELECT run_id FROM ai_chat_run_snapshot WHERE session_id=? AND finished=FALSE "
                + "ORDER BY created_at DESC LIMIT 1", (rs, n) -> rs.getString(1), sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static final java.util.regex.Pattern PENDING_TASK_ID_PATTERN =
            java.util.regex.Pattern.compile("task_[a-f0-9]{16}");
    private static final Set<String> CONFIRMATION_TOOLS = Set.of("executeScript", "createAndRunTask");

    public boolean isWaitingConfirmation(String toolName, String result) {
        return extractPendingConfirmationTaskId(toolName, result) != null;
    }

    private String extractPendingConfirmationTaskId(String toolName, String result) {
        if (toolName == null || !CONFIRMATION_TOOLS.contains(toolName) || result == null || result.isBlank()) return null;
        String trimmed = result.trim();
        if (trimmed.startsWith("{")) {
            try {
                var node = json.readTree(trimmed);
                if ("WAITING_CONFIRMATION".equals(node.path("status").asText())) {
                    String taskId = node.path("confirmationTaskId").asText(null);
                    if (taskId != null && !taskId.isBlank()) return taskId;
                }
            } catch (Exception ignored) {
                // Fall through to plain-text confirmation check below.
            }
        }
        // Global ScriptExecuteTool / TaskManageTool return plain-text pending-confirmation notices.
        // Suspension still requires a trusted pending dispatch_confirmation row owned by this user.
        if (trimmed.contains("待确认记录")) {
            var matcher = PENDING_TASK_ID_PATTERN.matcher(trimmed);
            if (matcher.find()) return matcher.group();
        }
        return null;
    }

    public String waitingDispatchId(AiToolContext context, String toolName, String result) {
        String pendingTaskId = extractPendingConfirmationTaskId(toolName, result);
        if (pendingTaskId == null) return null;
        try {
            PendingDispatch pending = pendingDispatch(context, pendingTaskId);
            return pending == null ? null : pending.pendingTaskId();
        } catch (Exception invalid) {
            return null;
        }
    }

    /** Trusted-origin gate for risk-confirmation suspension. */
    public PendingDispatch pendingDispatch(AiToolContext context, String pendingTaskId) {
        if (context == null || pendingTaskId == null || pendingTaskId.isBlank()) return null;
        List<PendingDispatch> rows = jdbc.query("SELECT pending_task_id,submitted_by,status,expires_at "
                        + "FROM dispatch_confirmation WHERE pending_task_id=?",
                (rs, n) -> new PendingDispatch(rs.getString(1), null,
                        rs.getTimestamp(4).toLocalDateTime()), pendingTaskId);
        if (rows.isEmpty()) return null;
        PendingDispatch row = rows.get(0);
        if (!row.expiresAt().isAfter(StorageTime.now())) return null;
        Integer owner = jdbc.queryForObject("SELECT submitted_by FROM dispatch_confirmation WHERE pending_task_id=?",
                Integer.class, pendingTaskId);
        String status = jdbc.queryForObject("SELECT status FROM dispatch_confirmation WHERE pending_task_id=?",
                String.class, pendingTaskId);
        if (owner == null || owner.longValue() != context.userId() || !"pending".equals(status)) return null;
        return new PendingDispatch(row.pendingTaskId(), activeRunId(context.sessionId()), row.expiresAt());
    }

    /** Same transaction as the risk decision; returns null when no suspended risk record matches. */
    public Ready markRiskReady(String pendingTaskId, String answerJson) {
        return markReady(pendingTaskId, "RISK_CONFIRMATION", answerJson);
    }

    /** Before locking the approval card, take the same scan lock as stop/expiry. The
     * signed source and the concrete wait must agree even if one points outside the scan. */
    public String lockTurnForWait(String sessionId, String ref, Long actor) {
        if (sessionAccess == null) return null;
        Row wait = findByWaitRef(ref);
        if (wait == null) return sessionAccess.lockDecisionTurn(sessionId, null, actor);
        if (sessionId != null && !sessionId.equals(wait.sessionId())) {
            throw new BusinessException(409, "SCAN_CONTINUATION_CONFLICT");
        }
        if (!actor.equals(wait.userId())) throw new BusinessException(403, "CONTINUATION_ACTOR_MISMATCH");
        return sessionAccess.lockDecisionTurn(wait.sessionId(), wait.suspendedRunId(), actor);
    }

    public void requireRiskDecision(String turnId, String sessionId, String taskId, Long actor) {
        if (turnId == null) return;
        Row wait = lockedByWaitRef(taskId);
        if (wait == null || !"RISK_CONFIRMATION".equals(wait.waitKind()) || !taskId.equals(wait.waitRef())
                || sessionId != null && !sessionId.equals(wait.sessionId())) {
            throw new BusinessException(409, "SCAN_CONTINUATION_CONFLICT");
        }
        requireDecisionAttempt(turnId, wait, actor);
    }

    /** The scan and the unique wait are locked. A fast decision can arrive while its
     * origin is still draining, before the WAITING_INPUT event projects the wait onto the turn. */
    void requireDecisionAttempt(String turnId, Row wait, Long actor) {
        if (turnId == null) return;
        if (!WAITING.equals(wait.state()) || wait.successorRunId() != null || !actor.equals(wait.userId())
                || wait.suspendedRunId().isBlank() || wait.answerJson() != null) {
            throw new BusinessException(409, "SCAN_CONTINUATION_CONFLICT");
        }
        boolean approval = "RISK_CONFIRMATION".equals(wait.waitKind());
        var matched = jdbc.queryForList("""
                SELECT t.id FROM ai_chat_turn t
                JOIN host_security_scan s ON s.ai_turn_id=t.id AND s.ai_run_id=t.active_run_id
                    AND s.ai_session_id=t.session_id AND s.active_session_id=t.session_id AND s.actor_user_id=t.user_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.session_id=t.session_id AND a.run_id=t.active_run_id
                JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id AND r.session_id=a.session_id
                WHERE t.id=? AND t.session_id=? AND t.user_id=? AND t.active_run_id=?
                  AND s.status IN ('WAITING','RUNNING') AND s.finished_at IS NULL
                  AND t.finished_at IS NULL AND a.finished_at IS NULL
                  AND ((s.status='RUNNING' AND t.status='RUNNING' AND a.status='RUNNING'
                        AND t.approval_task_id IS NULL AND t.question_id IS NULL
                        AND ((r.status='RUNNING' AND r.finished=FALSE) OR (r.status='WAITING_INPUT' AND r.finished=TRUE)))
                    OR (a.status='SUSPENDED' AND r.status='WAITING_INPUT' AND r.finished=TRUE
                        AND ((t.status='WAITING_APPROVAL' AND t.approval_task_id=? AND t.question_id IS NULL)
                          OR (t.status='WAITING_QUESTION' AND t.question_id=? AND t.approval_task_id IS NULL))))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt b WHERE b.turn_id=t.id AND b.attempt_no>a.attempt_no)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_turn u WHERE u.session_id=t.session_id AND u.id<>t.id
                                  AND (u.finished_at IS NULL OR u.created_at>t.created_at
                                       OR (u.created_at=t.created_at AND u.id>t.id)))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation c WHERE c.session_id=t.session_id
                                  AND c.id<>? AND c.state IN ('WAITING','READY','RESUMING'))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot x WHERE x.session_id=t.session_id
                                  AND x.run_id<>r.run_id AND (x.run_order>r.run_order OR x.finished=FALSE))
                FOR UPDATE
                """, String.class, turnId, wait.sessionId(), actor, wait.suspendedRunId(),
                approval ? wait.waitRef() : null, approval ? null : wait.waitRef(), wait.id());
        if (!matched.equals(List.of(turnId))) throw new BusinessException(409, "SCAN_CONTINUATION_CONFLICT");
    }

    /** Plan decision endpoint: validates actor/session/plan and moves WAITING to READY. */
    public Ready decidePlan(String sessionId, String planId, Long userId, boolean accepted) {
        return transaction.execute(status -> {
            String scanTurn = lockTurnForWait(sessionId, planId, userId);
            List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE wait_ref=? FOR UPDATE",
                    (rs, n) -> row(rs), planId);
            if (rows.isEmpty()) return null;
            Row row = rows.get(0);
            if (!"PLAN_CONFIRM".equals(row.loopKind()) || !"PLAN_CONFIRMATION".equals(row.waitKind())
                    || !WAITING.equals(row.state()) || !Objects.equals(row.sessionId(), sessionId)
                    || !Objects.equals(row.userId(), userId)) return null;
            requireDecisionAttempt(scanTurn, row, userId);
            if (!row.expiresAt().isAfter(StorageTime.now())) {
                jdbc.update("UPDATE ai_chat_continuation SET state='READY',answer_json=?,version=version+1 "
                                + "WHERE id=? AND state='WAITING'", "{\"status\":\"EXPIRED\"}", row.id());
                return new Ready(row.id(), row.waitKind());
            }
            int updated = jdbc.update("UPDATE ai_chat_continuation SET state='READY',answer_json=?,"
                            + "version=version+1 WHERE id=? AND state='WAITING' AND version=?",
                    accepted ? "{\"status\":\"CONFIRMED\"}" : "{\"status\":\"REJECTED\"}", row.id(), row.version());
            return updated == 1 ? new Ready(row.id(), row.waitKind()) : null;
        });
    }

    /** Same transaction as the question lock; answer and READY commit or roll back together. */
    public Row lockedByWaitRef(String waitRef) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE wait_ref=? FOR UPDATE",
                (rs, n) -> row(rs), waitRef);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void markExpiredByWaitRef(String waitRef) {
        Row row = findByWaitRef(waitRef);
        if (row != null && WAITING.equals(row.state())) finish(row, EXPIRED, EXPIRED, true);
    }

    /** Runs inside the question answer transaction, so the answer and READY transition commit together. */
    public Ready markReady(String waitRef, String answerJson) {
        return markReady(waitRef, null, answerJson);
    }

    public Ready markReady(String waitRef, String expectedWaitKind, String answerJson) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE wait_ref=? FOR UPDATE",
                (rs, n) -> row(rs), waitRef);
        if (rows.isEmpty()) return null;
        Row row = rows.get(0);
        if (!WAITING.equals(row.state())) return null;
        if (expectedWaitKind != null && !expectedWaitKind.equals(row.waitKind())) return null;
        int updated = jdbc.update("UPDATE ai_chat_continuation SET state='READY',answer_json=?,"
                        + "version=version+1,resolved_at=NULL WHERE id=? AND state='WAITING' AND version=?",
                answerJson, row.id(), row.version());
        if (updated != 1) return null;
        return new Ready(row.id(), row.waitKind());
    }

    /** Own commit: risk approval can call this from a transaction's afterCommit callback. */
    public Row claimReady(String id) {
        if (id == null) return null;
        // Recovery after a lost acknowledgement must finish before another local claimant could
        // reuse the same next version of a rolled-back write. Execution is single-server.
        synchronized (claimLocks[Math.floorMod(id.hashCode(), claimLocks.length)]) {
            var attemptedVersion = new AtomicLong();
            try {
                return transaction.execute(tx -> {
                    Row ready = find(id);
                    if (ready == null || !READY.equals(ready.state()) || !supportedVersion(ready.payloadVersion())) return null;
                    int updated = jdbc.update("""
                            UPDATE ai_chat_continuation SET state='RESUMING',version=version+1
                            WHERE id=? AND state='READY' AND version=? AND successor_run_id IS NULL
                            AND (parent_link_required=FALSE OR parent_continuation_id IS NOT NULL)
                            """, id, ready.version());
                    if (updated != 1) return null;
                    attemptedVersion.set(ready.version() + 1);
                    return find(id);
                });
            } catch (RuntimeException failure) {
                // No caller received this claim, so no successor was started on its behalf.
                if (attemptedVersion.get() != 0) {
                    try { revertToReady(id, attemptedVersion.get()); }
                    catch (RuntimeException recoveryFailure) { failure.addSuppressed(recoveryFailure); }
                }
                throw failure;
            }
        }
    }

    /** Part of the run store's admission transaction, after reserving the session lease. */
    boolean bindSuccessor(Row claim, String runId) {
        return jdbc.update("""
                UPDATE ai_chat_continuation SET state='RESUMED',successor_run_id=?,payload_json=NULL,
                    resolved_at=NOW(6),version=version+1
                WHERE id=? AND session_id=? AND state='RESUMING' AND version=? AND successor_run_id IS NULL
                """, runId, claim.id(), claim.sessionId(), claim.version()) == 1;
    }

    boolean markStale(Row claim) {
        return RESUMING.equals(claim.state()) && finish(claim, STALE, CANCELLED, true);
    }

    void cancelClaim(Row claim) {
        if (RESUMING.equals(claim.state())) finish(claim, CANCELLED, CANCELLED, true);
    }

    /** Only a claim that did not commit a successor can be returned to the queue. */
    boolean revertToReady(Row claim) {
        return revertToReady(claim.id(), claim.version());
    }

    private boolean revertToReady(String id, long version) {
        return Boolean.TRUE.equals(transaction.execute(tx -> jdbc.update("""
                UPDATE ai_chat_continuation SET state='READY',version=version+1
                WHERE id=? AND state='RESUMING' AND version=? AND successor_run_id IS NULL
                """, id, version) == 1));
    }

    private boolean finish(Row row, String state, String questionState, boolean exactVersion) {
        boolean changed = Boolean.TRUE.equals(transaction.execute(tx ->
                finishInTransaction(row, state, questionState, exactVersion)));
        if (changed) resolveQuestion(row);
        return changed;
    }

    /** Join the scan/decision transaction. Expiry must not take an already answered wait. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean finishScanWait(Row row, boolean expired) {
        if (expired && !WAITING.equals(row.state())) return false;
        String state = expired ? EXPIRED : CANCELLED;
        boolean changed = finishInTransaction(row, state, state, expired);
        if (changed) resolveQuestion(row);
        return changed;
    }

    private boolean finishInTransaction(Row row, String state, String questionState, boolean exactVersion) {
        boolean question = "QUESTION".equals(row.waitKind()) || "REPEATED_CALL".equals(row.waitKind());
        // Question decisions acquire these locks in the same order.
        if (question) jdbc.queryForList("SELECT id FROM ai_chat_question WHERE id=? FOR UPDATE", row.waitRef());
        String update = "UPDATE ai_chat_continuation SET state=?,payload_json=NULL,resolved_at=NOW(6),"
                + "version=version+1 WHERE id=? AND successor_run_id IS NULL AND ";
        int updated = exactVersion
                ? jdbc.update(update + "state=? AND version=?", state, row.id(), row.state(), row.version())
                : jdbc.update(update + "state IN ('WAITING','READY','RESUMING')", state, row.id());
        if (updated == 1 && question) {
            jdbc.update("UPDATE ai_chat_question SET state=?,resolved_at=NOW(6) WHERE id=? AND state='PENDING'",
                    questionState, row.waitRef());
        }
        return updated == 1;
    }

    private void resolveQuestion(Row row) {
        if (notifications != null && ("QUESTION".equals(row.waitKind()) || "REPEATED_CALL".equals(row.waitKind()))) {
            try {
                notifications.resolveRequest(row.waitRef());
            } catch (RuntimeException failure) {
                log.warn("CONTINUATION_NOTIFICATION_RESOLVE_FAILED id={} exception={}", row.id(),
                        failure.getClass().getSimpleName());
            }
        }
    }

    /**
     * A user message starts a new round. The waiting question is cancelled, never silently answered.
     * Returns wait refs so their in-process waiters and notification cards can be resolved.
     */
    public List<String> cancelActiveBySession(String sessionId) {
        List<Row> active = jdbc.query("SELECT * FROM ai_chat_continuation WHERE session_id=? "
                        + "AND state IN ('WAITING','READY','RESUMING')", (rs, n) -> row(rs), sessionId);
        List<String> refs = new ArrayList<>();
        for (Row row : active) {
            if (finish(row, CANCELLED, CANCELLED, false)) {
                refs.add(row.waitRef());
                if (chatTurns != null) {
                    chatTurns.markWaitClosed(sessionId, row.suspendedRunId(), "CANCELLED", "SUPERSEDED_BY_USER_MESSAGE");
                }
            }
        }
        return refs;
    }

    /** Older RESUMING rows and children whose parent never attached cannot be safely replayed. */
    public int interruptResuming() {
        var claimed = jdbc.query("""
                SELECT * FROM ai_chat_continuation WHERE successor_run_id IS NULL AND payload_version IN (1,?)
                AND (state='RESUMING' OR (state IN ('WAITING','READY')
                    AND parent_link_required=TRUE AND parent_continuation_id IS NULL))
                """, (rs, n) -> row(rs), ContinuationPayload.CURRENT_VERSION);
        int updated = 0;
        for (Row row : claimed) {
            if (finish(row, INTERRUPTED, CANCELLED, true)) {
                updated++;
                if (chatTurns != null) chatTurns.markRunFailed(row.sessionId(), row.suspendedRunId(), INTERRUPTED);
            }
        }
        return updated;
    }

    public int expireDue() {
        // Compare in one clock domain: the JVM writes expires_at, the database clock may differ.
        LocalDateTime now = StorageTime.now();
        // dispatch_confirmation owns the risk-confirmation deadline.
        List<Row> waiting = jdbc.query("SELECT * FROM ai_chat_continuation WHERE state='WAITING' AND payload_version IN (1,?) "
                + "AND wait_kind<>'RISK_CONFIRMATION' AND expires_at<=? ORDER BY expires_at LIMIT 200",
                (rs, n) -> row(rs), ContinuationPayload.CURRENT_VERSION, now);
        int expired = 0;
        for (Row row : waiting) {
            if ("PLAN_CONFIRMATION".equals(row.waitKind())) {
                transaction.executeWithoutResult(tx -> jdbc.update(
                        "UPDATE ai_chat_continuation SET state='READY',answer_json=?,version=version+1 "
                                + "WHERE id=? AND state='WAITING' AND version=?",
                        "{\"status\":\"EXPIRED\"}", row.id(), row.version()));
                continue;
            }
            // The exact run/continuation reconciler projects a successful expiry to the turn.
            if (finish(row, EXPIRED, EXPIRED, true)) expired++;
        }
        return expired;
    }

    public List<String> readyIds(int limit) {
        return jdbc.query("SELECT id FROM ai_chat_continuation WHERE state='READY' AND successor_run_id IS NULL "
                        + "AND payload_version IN (1,?) "
                        + "AND (parent_link_required=FALSE OR parent_continuation_id IS NOT NULL) "
                        + "ORDER BY created_at ASC LIMIT ?", (rs, n) -> rs.getString(1),
                ContinuationPayload.CURRENT_VERSION, Math.max(1, limit));
    }

    /**
     * A finished WAITING_INPUT run without a usable continuation cannot resume.
     * RESUMED is evidence of a handoff: the suspended run keeps its original status.
     * ChatTurnService reconciles the current attempt separately.
     */
    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${ai.chat.orphan-waiting-repair-ms:60000}",
            initialDelayString = "${ai.chat.orphan-waiting-repair-initial-ms:15000}")
    public void repairOrphanedWaitingRuns() {
        try {
            int updated = jdbc.update("""
                    UPDATE ai_chat_run_snapshot r SET status='FAILED'
                    WHERE r.status='WAITING_INPUT' AND r.finished=TRUE
                    AND NOT EXISTS (
                        SELECT 1 FROM ai_chat_continuation c
                        WHERE c.session_id=r.session_id AND c.suspended_run_id=r.run_id
                        AND c.state IN ('WAITING','READY','RESUMING','RESUMED')
                    )
                    """);
            if (updated > 0) log.warn("CHAT_ORPHANED_WAITING_RUNS_REPAIRED count={}", updated);
        } catch (RuntimeException failure) {
            log.warn("CHAT_ORPHANED_WAITING_RUNS_REPAIR_FAILED exception={}",
                    failure.getClass().getSimpleName());
        }
    }

    /** Expiry is a business deadline, not permission to call the model. */
    public LocalDateTime questionExpiry(String questionId) {
        List<LocalDateTime> rows = jdbc.query("SELECT expires_at FROM ai_chat_question WHERE id=?",
                (rs, n) -> rs.getTimestamp(1).toLocalDateTime(), questionId);
        return rows.isEmpty() ? StorageTime.now().plus(defaultQuestionTtl()) : rows.get(0);
    }

    public String fingerprint(AiToolContext context, String agentKey, String agentHash,
                              Collection<String> toolNames, String provider, String model) {
        return fingerprintParts(context, agentKey, agentHash, toolNames, provider, model).combined();
    }

    /**
     * Authorization covers only facts that must invalidate a pending resume. Tool catalog,
     * agent prompt/model and provider/model are runtime facts: they may drift and are rebound
     * on resume instead of discarding an already-approved action.
     */
    public Fingerprint fingerprintParts(AiToolContext context, String agentKey, String agentHash,
                                        Collection<String> toolNames, String provider, String model) {
        try {
            var authorization = new java.util.TreeMap<String, Object>();
            authorization.put("userId", context.userId());
            authorization.put("executionMode", context.executionMode().name());
            authorization.put("scope", ContinuationPayload.scope(context.scope()));
            var runtime = new java.util.TreeMap<String, Object>();
            runtime.put("agentKey", agentKey == null ? "" : agentKey);
            runtime.put("agentHash", agentHash == null ? "" : agentHash);
            runtime.put("tools", toolNames == null ? List.of() : toolNames.stream().sorted().toList());
            runtime.put("provider", provider == null ? "" : provider);
            runtime.put("model", model == null ? "" : model);
            String authorizationDigest = digest(authorization);
            String runtimeDigest = digest(runtime);
            String combined = digestPayload(authorizationDigest + ":" + runtimeDigest);
            return new Fingerprint(authorizationDigest, runtimeDigest, combined);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot compute continuation fingerprint", failure);
        }
    }

    private String digest(Object value) throws Exception {
        return digestPayload(json.writeValueAsString(value));
    }

    private static String digestPayload(String value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    private String write(ContinuationPayload payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (Exception failure) {
            throw new IllegalArgumentException("Cannot encode continuation payload", failure);
        }
    }

    private Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getString("id"), rs.getString("session_id"), rs.getLong("user_id"),
                rs.getString("suspended_run_id"), rs.getString("loop_kind"), rs.getString("wait_kind"),
                rs.getString("wait_ref"), rs.getString("pending_tool_call_id"),
                rs.getString("pending_tool_name"), rs.getString("state"), rs.getLong("version"),
                rs.getInt("payload_version"), rs.getString("payload_json"),
                rs.getString("context_fingerprint"), rs.getString("authorization_digest"),
                rs.getString("runtime_digest"), rs.getString("answer_json"),
                rs.getString("parent_continuation_id"),
                rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("expires_at").toLocalDateTime(), rs.getString("successor_run_id"));
    }
}
