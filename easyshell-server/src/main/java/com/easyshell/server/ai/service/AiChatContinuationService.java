package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.ChatKeyLocks;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.ai.model.dto.AiChatRequest.CancelQuestion;
import com.easyshell.server.ai.ops.OpsConfigurationChanged;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.SuspendedToolBatch;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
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
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static com.easyshell.server.ai.service.ChatAskSuspensions.EXPIRABLE_ASK;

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
    private final ChatKeyLocks claimLocks = new ChatKeyLocks();

    @Value("${ai.question.default-ttl:PT24H}")
    private Duration defaultQuestionTtl = Duration.ofHours(24);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatNotificationService notifications;

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private SubagentTerminalNotificationService subagentNotifications;

    @org.springframework.beans.factory.annotation.Autowired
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
                      LocalDateTime createdAt, LocalDateTime expiresAt, String successorRunId,
                      boolean parentLinkRequired) {
        public Row(String id, String sessionId, Long userId, String suspendedRunId, String loopKind,
                   String waitKind, String waitRef, String pendingToolCallId, String pendingToolName,
                   String state, long version, int payloadVersion, String payloadJson,
                   String contextFingerprint, String authorizationDigest, String runtimeDigest,
                   String answerJson, String parentContinuationId,
                   LocalDateTime createdAt, LocalDateTime expiresAt, String successorRunId) {
            this(id, sessionId, userId, suspendedRunId, loopKind, waitKind, waitRef, pendingToolCallId,
                    pendingToolName, state, version, payloadVersion, payloadJson, contextFingerprint,
                    authorizationDigest, runtimeDigest, answerJson, parentContinuationId, createdAt, expiresAt,
                    successorRunId, false);
        }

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

    public Duration defaultQuestionTtl() {
        long seconds = Math.max(60, Math.min(604800, defaultQuestionTtl.toSeconds()));
        return Duration.ofSeconds(seconds);
    }

    /** Called before a suspension record is written; there may only be one active record per session. */
    public String createWaiting(String sessionId, Long userId, String suspendedRunId, String loopKind,
                                String waitKind, String waitRef, String pendingToolCallId,
                                String pendingToolName, ContinuationPayload payload,
                                String fingerprint, LocalDateTime expiresAt) {
        return createWaitingWithFingerprint(sessionId, userId, suspendedRunId, loopKind, waitKind, waitRef,
                pendingToolCallId, pendingToolName, payload,
                new Fingerprint(null, null, fingerprint), expiresAt);
    }

    public String createWaitingWithFingerprint(String sessionId, Long userId, String suspendedRunId,
                                               String loopKind, String waitKind, String waitRef,
                                               String pendingToolCallId, String pendingToolName,
                                               ContinuationPayload payload, Fingerprint fingerprint,
                                               LocalDateTime expiresAt) {
        if (retired(loopKind, waitKind, pendingToolName) || payload.plan() != null && !payload.plan().isNull()) {
            throw new BusinessException(409, "CHAT_PLAN_RETIRED");
        }
        boolean risk = "RISK_CONFIRMATION".equals(waitKind);
        if (payload.payloadVersion() != ContinuationPayload.CURRENT_VERSION
                || !SuspendedToolBatch.matches(payload, waitKind, pendingToolCallId, pendingToolName)
                || waitRef == null || waitRef.isBlank() || risk && (suspendedRunId == null || suspendedRunId.isBlank())) {
            throw new BusinessException(409, risk ? "APPROVAL_CALL_MISMATCH" : "CONTINUATION_MESSAGE_INVALID");
        }
        Fingerprint stable = fingerprint == null ? new Fingerprint(null, null, "") : fingerprint;
        CreatedSuspension suspension = transaction.execute(status -> {
            if ("QUESTION".equals(waitKind) && "askUser".equals(pendingToolName)
                    && !OpsConfigurationQuestions.lockCurrent(jdbc, sessionId, suspendedRunId, userId)) {
                throw new BusinessException(409, "QUESTION_RUN_ENDED");
            }
            // Serialize publication with admission even when no active continuation exists yet.
            if (sessionAccess != null || SkillScriptTools.NAME.equals(pendingToolName)) {
                lockSession(sessionId);
                ChatAskSuspensions.lockQuestion(jdbc, sessionId, userId, suspendedRunId,
                        waitKind, waitRef, pendingToolName, expiresAt, loopKind, pendingToolCallId, payload);
            }
            var binding = risk ? lockShellApprovalDecision(sessionId, userId, suspendedRunId,
                    payload.pendingInvocationId(), pendingToolName, waitRef) : new WaitBinding(expiresAt, null);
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
                    waitKind, waitRef, pendingToolCallId, pendingToolName, binding.answer() == null ? WAITING : READY,
                    payload.payloadVersion(),
                    write(payload), stable.combined(), stable.authorizationDigest(), stable.runtimeDigest(),
                    null, false, binding.answer(), binding.expiresAt());
            return new CreatedSuspension(created, binding.answer() != null);
        });
        if (!suspension.ready() && events != null && risk) {
            try {
                events.publishEvent(new ChatContinuationWaitingEvent(sessionId, userId, waitKind, waitRef));
            } catch (RuntimeException ignored) {
                // Auto-approve reconciliation remains the fallback when a listener is unavailable.
            }
        }
        return suspension.id();
    }

    private record CreatedSuspension(String id, boolean ready) { }
    private record WaitBinding(LocalDateTime expiresAt, String answer) { }

    /** Acquire the approval row before the continuation, in the same order as a Task Center decision. */
    private WaitBinding lockShellApprovalDecision(String sessionId, Long userId, String runId, String invocationId,
                                                  String toolName, String approvalTaskId) {
        var decisions = jdbc.query("""
                SELECT c.pending_task_id,c.expires_at,c.status,c.dispatched_task_id,c.source,c.approved_collector_rule_id,
                       i.invocation_id,i.session_id,i.origin_run_id,i.tool_name,i.approval_task_id
                  FROM dispatch_confirmation c JOIN ai_chat_shell_invocation i
                    ON i.approval_task_id=c.pending_task_id AND i.actor_user_id=c.submitted_by
                 WHERE c.pending_task_id=? AND c.submitted_by=? AND i.invocation_id=? FOR UPDATE
                """, (rs, n) -> {
            // MySQL collations may equate two distinct opaque IDs.
            if (!approvalTaskId.equals(rs.getString("pending_task_id"))
                    || !approvalTaskId.equals(rs.getString("approval_task_id"))
                    || !invocationId.equals(rs.getString("invocation_id"))
                    || !sessionId.equals(rs.getString("session_id"))
                    || !runId.equals(rs.getString("origin_run_id"))
                    || !toolName.equals(rs.getString("tool_name"))) {
                throw new BusinessException(409, "APPROVAL_CALL_MISMATCH");
            }
            var expiry = rs.getObject("expires_at", LocalDateTime.class);
            if ("pending".equals(rs.getString("status"))) {
                if (!expiry.isAfter(StorageTime.now())) throw new BusinessException(409, "APPROVAL_EXPIRED");
                return new WaitBinding(expiry, null);
            }
            return new WaitBinding(expiry, approvalAnswer(approvalTaskId, rs));
        }, approvalTaskId, userId, invocationId);
        if (decisions.size() != 1) throw new BusinessException(409, "APPROVAL_CALL_MISMATCH");
        return decisions.get(0);
    }

    private String approvalAnswer(String approvalTaskId, ResultSet decision) throws SQLException {
        var answer = json.createObjectNode().put("confirmationTaskId", approvalTaskId);
        switch (decision.getString("status")) {
            case "approved" -> {
                String taskId = decision.getString("dispatched_task_id");
                if (com.easyshell.server.ai.ops.AiOpsCollectorApprovals.SOURCE.equals(decision.getString("source"))) {
                    answer.put("status", "COLLECTOR_APPROVED");
                    Long ruleId = decision.getObject("approved_collector_rule_id", Long.class);
                    if (ruleId != null) answer.put("ruleId", ruleId);
                } else if (taskId == null) {
                    answer.put("status", "OUTCOME_UNKNOWN");
                } else {
                    answer.put("status", "DISPATCHED");
                    answer.put("taskId", taskId);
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

    /** Validate the exact asynchronous attempt before publishing its result. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireChildOutcome(Row claim, String runId) {
        Row child = find(claim.id());
        if (child == null || child.parentLinkRequired() || child.parentContinuationId() != null
                || !"SUBAGENT".equals(child.loopKind())
                || !claim.sessionId().equals(child.sessionId()) || !claim.userId().equals(child.userId())
                || !claim.suspendedRunId().equals(child.suspendedRunId())
                || !(RESUMED.equals(child.state()) && runId.equals(child.successorRunId())
                     || STALE.equals(child.state()) && runId.equals(child.suspendedRunId()) && child.successorRunId() == null)) {
            throw new IllegalStateException("Child outcome does not match the claimed attempt");
        }
    }

    public Row findByWaitRef(String waitRef) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE wait_ref=? "
                + "ORDER BY created_at DESC LIMIT 1", (rs, n) -> row(rs), waitRef);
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
            var payload = json.readerFor(ContinuationPayload.class)
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .<ContinuationPayload>readValue(row.payloadJson());
            if (payload.payloadVersion() != row.payloadVersion()
                    || row.payloadVersion() == 1 && payload.repeatedGuard() != null
                    && payload.repeatedGuard().turnState() != null) {
                throw new IllegalStateException("Invalid continuation version envelope");
            }
            if (!SuspendedToolBatch.matches(payload, row.waitKind(), row.pendingToolCallId(), row.pendingToolName())) {
                throw new IllegalStateException("Invalid suspended tool batch");
            }
            return payload;
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot decode continuation payload", failure);
        }
    }

    private static boolean supportedVersion(int version) {
        return version == 1 || version == ContinuationPayload.CURRENT_VERSION;
    }

    public enum RiskDecision {
        ONCE, ALWAYS, REJECTED, AUTO_FRONTEND, AUTO_BACKEND, AUTO_OPS_PLAN, EXPIRED;

        public boolean automatic() {
            return this == AUTO_FRONTEND || this == AUTO_BACKEND || this == AUTO_OPS_PLAN;
        }

        ChatInputs.Origin origin(long actor, String taskId) {
            return switch (this) {
                case ONCE, ALWAYS, REJECTED -> new ChatInputs.Origin(ChatInputs.Kind.APPROVAL, actor, taskId);
                case AUTO_FRONTEND, AUTO_BACKEND, AUTO_OPS_PLAN ->
                        new ChatInputs.Origin(ChatInputs.Kind.APPROVAL_AUTO, null, taskId);
                case EXPIRED -> new ChatInputs.Origin(ChatInputs.Kind.APPROVAL_EXPIRY, null, taskId);
            };
        }
    }

    /** Same transaction as the risk decision; returns null when no suspended risk record matches. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Ready markRiskReady(String pendingTaskId, String answerJson, long actor, RiskDecision decision) {
        var row = lockedByWaitRef(pendingTaskId);
        if (row == null) {
            if (!decision.automatic()) ChatInputs.earlyApproval(jdbc, actor, decision.origin(actor, pendingTaskId), decision.name());
            return null;
        }
        if (!"RISK_CONFIRMATION".equals(row.waitKind())) return null;
        if (!Long.valueOf(actor).equals(row.userId())) throw new BusinessException(403, "CONTINUATION_ACTOR_MISMATCH");
        var ready = markReady(row, pendingTaskId, answerJson);
        if (ready != null) {
            ChatInputs.decision(jdbc, row.sessionId(), actor, row.suspendedRunId(), row.id(),
                    decision.origin(actor, pendingTaskId), decision.name());
        }
        return ready;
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
        String turn = sessionAccess.lockDecisionTurn(wait.sessionId(), wait.suspendedRunId(), actor);
        if (turn == null) requireUnboundDecision(wait);
        return turn;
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
        if (turnId == null) {
            requireUnboundDecision(wait);
            return;
        }
        if (!WAITING.equals(wait.state()) || wait.successorRunId() != null || !actor.equals(wait.userId())
                || wait.suspendedRunId().isBlank() || wait.answerJson() != null) {
            throw new BusinessException(409, "SCAN_CONTINUATION_CONFLICT");
        }
        var saved = payload(wait).turnState();
        var binding = InvestigationHandoff.resolve(jdbc, wait, saved == null ? null : saved.links(), true);
        if (binding.investigation() == null || !turnId.equals(binding.investigation().turnId())) {
            throw new InvestigationHandoff.Conflict();
        }
    }

    private void requireUnboundDecision(Row wait) {
        if (wait.payloadVersion() != ContinuationPayload.CURRENT_VERSION || wait.payloadJson() == null) return;
        var saved = payload(wait).turnState();
        if (saved != null && saved.links() != null && saved.links().investigation()) {
            throw new InvestigationHandoff.Conflict();
        }
    }

    /** Same transaction as the question lock; answer and READY commit or roll back together. */
    public Row lockedByWaitRef(String waitRef) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE wait_ref=? FOR UPDATE",
                (rs, n) -> row(rs), waitRef);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void markExpiredByWaitRef(String waitRef) {
        Row row = findByWaitRef(waitRef);
        if (row == null || !row.waitRef().equals(waitRef) || !supportedVersion(row.payloadVersion())
                || row.successorRunId() != null || "RISK_CONFIRMATION".equals(row.waitKind())) return;
        if (WAITING.equals(row.state())) expireWait(row);
        else if (EXPIRED.equals(row.state()) && trackedAsk(row)) expireAsk(row);
    }

    private static boolean retired(String loopKind, String waitKind, String tool) {
        return "PLAN_CONFIRM".equals(loopKind) || "PLAN_CONFIRMATION".equals(waitKind)
                || "REPEATED_CALL".equals(waitKind)
                || "QUESTION".equals(waitKind) && "delegateTask".equals(tool);
    }

    /** Older versions stored both stand-alone delegates and synchronous plan steps. */
    boolean retired(Row row) {
        if (row.parentContinuationId() != null || row.parentLinkRequired()
                || retired(row.loopKind(), row.waitKind(), row.pendingToolName())) return true;
        if (row.payloadJson() == null) return false;
        try {
            var payload = json.readTree(row.payloadJson());
            return payload != null && payload.hasNonNull("plan");
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            // Corruption alone does not identify a retired plan.
            return false;
        }
    }

    private boolean expireWait(Row row) {
        if (trackedAsk(row)) return expireAsk(row);
        return retired(row) ? interruptClaim(row) : finish(row, EXPIRED, EXPIRED, true);
    }

    /** Runs inside the question answer transaction, so the answer and READY transition commit together. */
    public Ready markReady(String waitRef, String answerJson) {
        return markReady(waitRef, null, answerJson);
    }

    public Ready markReady(String waitRef, String expectedWaitKind, String answerJson) {
        var row = lockedByWaitRef(waitRef);
        if (row == null || expectedWaitKind != null && !expectedWaitKind.equals(row.waitKind())) return null;
        return markReady(row, waitRef, answerJson);
    }

    private Ready markReady(Row row, String waitRef, String answerJson) {
        if (!WAITING.equals(row.state()) || !row.waitRef().equals(waitRef) || row.successorRunId() != null
                || !supportedVersion(row.payloadVersion()) || retired(row)) return null;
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
        return claimLocks.call(id, () -> {
            var attemptedVersion = new AtomicLong();
            try {
                return transaction.execute(tx -> {
                    Row ready = find(id);
                    if (ready == null || !READY.equals(ready.state()) || !supportedVersion(ready.payloadVersion())
                            || retired(ready) || !lockResumableOrigin(ready)) return null;
                    int updated = jdbc.update("""
                            UPDATE ai_chat_continuation SET state='RESUMING',version=version+1
                            WHERE id=? AND state='READY' AND version=? AND successor_run_id IS NULL
                            AND parent_link_required=FALSE AND parent_continuation_id IS NULL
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
        });
    }

    private boolean lockResumableOrigin(Row wait) {
        if ("QUESTION".equals(wait.waitKind()) && "askUser".equals(wait.pendingToolName())
                && !OpsConfigurationQuestions.lockCurrent(jdbc, wait.sessionId(), wait.suspendedRunId(), wait.userId())) {
            return false;
        }
        return lockResumableOrigin(wait.sessionId(), wait.suspendedRunId());
    }

    /** Decisions, claims and successor bindings can precede settlement, but cannot overtake a stop. */
    boolean lockResumableOrigin(String sessionId, String runId) {
        return runId.isBlank() || lockOrigin(sessionId, runId) != Origin.CONFLICT;
    }

    private enum Origin { LEGACY, DRAINING, SUSPENDED, CONFLICT }

    private Origin lockOrigin(String sessionId, String runId) {
        var origins = jdbc.query("""
                SELECT run_id,session_id,status,finished FROM ai_chat_run_snapshot WHERE run_id=? FOR UPDATE
                """, (rs, n) -> {
            if (!runId.equals(rs.getString("run_id")) || !sessionId.equals(rs.getString("session_id"))) {
                return Origin.CONFLICT;
            }
            if (rs.getBoolean("finished")) {
                return "WAITING_INPUT".equals(rs.getString("status")) ? Origin.SUSPENDED : Origin.CONFLICT;
            }
            return "RUNNING".equals(rs.getString("status")) ? Origin.DRAINING : Origin.CONFLICT;
        }, runId);
        // Legacy waits can predate the snapshot store.
        return origins.isEmpty() ? Origin.LEGACY : origins.get(0);
    }

    /** Part of the run store's admission transaction, after reserving the session lease. */
    boolean bindSuccessor(Row claim, String runId) {
        return bindSuccessor(claim, runId, null);
    }

    boolean bindSuccessor(Row claim, String runId, InvestigationHandoff investigation) {
        if (investigation != null) investigation.lockOwner(jdbc, claim);
        if (retired(claim) || !lockResumableOrigin(claim)) return false;
        boolean skill = SkillScriptTools.NAME.equals(claim.pendingToolName());
        boolean ask = skill || "askUser".equals(claim.pendingToolName());
        if (ask && !ChatAskSuspensions.lockDecision(jdbc, json, claim, skill ? payload(claim) : null)) return false;
        if (ask || investigation != null) {
            var locked = lockedByWaitRef(claim.waitRef());
            if (investigation != null) investigation.requireLockedOrigin(jdbc, claim, locked, runId);
            else if (!claim.equals(locked)) return false;
        }
        return jdbc.update("""
                UPDATE ai_chat_continuation SET state='RESUMED',successor_run_id=?,payload_json=NULL,
                    resolved_at=NOW(6),version=version+1
                WHERE id=? AND session_id=? AND state='RESUMING' AND version=? AND successor_run_id IS NULL
                """, runId, claim.id(), claim.sessionId(), claim.version()) == 1;
    }

    boolean markStale(Row claim) {
        return RESUMING.equals(claim.state()) && finish(claim, STALE, CANCELLED, true);
    }

    /** No successor exists for a stale claim. Its exact suspended snapshot is the outcome key. */
    boolean markStale(Row claim, InvestigationHandoff investigation, Runnable recordOutcome) {
        if (!RESUMING.equals(claim.state())) return false;
        boolean changed = Boolean.TRUE.equals(transaction.execute(tx -> {
            // A deadline worker may have read WAITING just before the answer won the race.
            // Both child paths lock the snapshot before the question and continuation.
            if (investigation != null) {
                investigation.lockOwner(jdbc, claim);
                if (!lockSuspendedRun(claim)) throw new InvestigationHandoff.Conflict();
                if ("QUESTION".equals(claim.waitKind())) {
                    jdbc.queryForList("SELECT id FROM ai_chat_question WHERE id=? FOR UPDATE", claim.waitRef());
                }
                investigation.requireLockedOrigin(jdbc, claim, lockedByWaitRef(claim.waitRef()), null);
            }
            boolean suspended = recordOutcome == null || lockSuspendedRun(claim);
            if (!finishInTransaction(claim, STALE, CANCELLED, true)) return false;
            boolean repaired = suspended && failSuspendedRun(claim);
            if (recordOutcome != null) {
                if (!repaired) throw new IllegalStateException("Missing suspended child snapshot");
                recordOutcome.run();
            }
            if (tx.isRollbackOnly()) throw new IllegalStateException("Stale handoff marked rollback-only");
            return true;
        }));
        if (changed) resolveQuestion(claim);
        return changed;
    }

    private boolean lockSuspendedRun(Row wait) {
        return lockOrigin(wait.sessionId(), wait.suspendedRunId()) == Origin.SUSPENDED;
    }

    private boolean failSuspendedRun(Row wait) {
        return closeSuspendedRun(wait, "FAILED");
    }

    private boolean closeSuspendedRun(Row wait, String status) {
        return closeSuspendedRun(wait.sessionId(), wait.suspendedRunId(), status);
    }

    private boolean closeSuspendedRun(String sessionId, String runId, String status) {
        return jdbc.update("""
                UPDATE ai_chat_run_snapshot SET status=?
                WHERE run_id=? AND session_id=? AND finished=TRUE AND status='WAITING_INPUT'
                """, status, runId, sessionId) == 1;
    }

    void cancelClaim(Row claim) {
        if (RESUMING.equals(claim.state())) finish(claim, CANCELLED, CANCELLED, true);
    }

    /** The service lease still fences a successor while this terminal write is pending. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Runnable closeFailedWait(String sessionId, String runId) {
        var waits = jdbc.query("""
                SELECT * FROM ai_chat_continuation
                WHERE session_id=? AND suspended_run_id=? AND successor_run_id IS NULL
                  AND state IN ('WAITING','READY','RESUMING')
                """, (rs, n) -> row(rs), sessionId, runId);
        if (waits.isEmpty()) return null;
        if (waits.size() != 1) throw new IllegalStateException("Ambiguous run suspension");
        Row wait = waits.get(0);
        if (!finishInTransaction(wait, CANCELLED, CANCELLED, true)) {
            throw new IllegalStateException("Suspension changed during terminal settlement");
        }
        return () -> resolveQuestion(wait);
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
        return finishLocked(row, state, question ? questionState : null, exactVersion);
    }

    private boolean finishLocked(Row row, String state, String questionState, boolean exactVersion) {
        String update = "UPDATE ai_chat_continuation SET state=?,payload_json=NULL,resolved_at=NOW(6),"
                + "version=version+1 WHERE id=? AND successor_run_id IS NULL AND ";
        int updated = exactVersion
                ? jdbc.update(update + "state=? AND version=?", state, row.id(), row.state(), row.version())
                : jdbc.update(update + "state IN ('WAITING','READY','RESUMING')", state, row.id());
        if (updated == 1 && questionState != null) {
            jdbc.update("""
                    UPDATE ai_chat_question SET state=?,resolved_at=NOW(6)
                    WHERE id=? AND state='PENDING' AND session_id=? AND run_id=?
                      AND (requested_by IS NULL OR requested_by=?)
                    """, questionState, row.waitRef(), row.sessionId(), row.suspendedRunId(), row.userId());
        }
        return updated == 1;
    }

    private void resolveQuestion(Row row) {
        if ("QUESTION".equals(row.waitKind()) || "REPEATED_CALL".equals(row.waitKind())) {
            resolveQuestion(row.id(), row.waitRef());
        }
    }

    private void resolveQuestion(String id, String ref) {
        if (notifications != null) {
            try {
                notifications.resolveRequest(ref);
            } catch (RuntimeException failure) {
                log.warn("CONTINUATION_NOTIFICATION_RESOLVE_FAILED id={} exception={}", id,
                        failure.getClass().getSimpleName());
            }
        }
    }

    record MessageWait(String id, String ref, String runId, long version, boolean hasSnapshot) {}
    private record LockedMessage(MessageWait question, ChatTurnService.Turn turn) {}

    static final class WaitConflict extends ChatAdmissionRejection {
        private WaitConflict() { super(409, "CHAT_WAIT_CHANGED_OR_PROTECTED"); }
    }

    static ChatAdmissionRejection waitConflict() {
        return new WaitConflict();
    }

    private void lockSession(String sessionId) {
        if (!jdbc.queryForList("SELECT id FROM ai_chat_session WHERE id=? FOR UPDATE", String.class, sessionId)
                .equals(List.of(sessionId))) throw waitConflict();
    }

    /** Preflight before reserving a snapshot or claiming a send-now row. It never consumes consent. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void checkMessage(String sessionId, Long actor, CancelQuestion cancel) {
        lockMessage(sessionId, actor, cancel);
    }

    private LockedMessage lockMessage(String sessionId, Long actor, CancelQuestion cancel) {
        lockSession(sessionId);
        if (sessionAccess != null) sessionAccess.requireOrdinaryTurn(sessionId);
        MessageWait wait = null;
        if (cancel == null) {
            // Publication also holds the session lock. Never wait on an approval row whose decision
            // may itself need this session, and never load the suspended tool context.
            if (!jdbc.queryForList("""
                    SELECT 1 WHERE EXISTS (SELECT 1 FROM ai_chat_continuation WHERE session_id=?
                            AND state IN ('WAITING','READY','RESUMING'))
                        OR EXISTS (SELECT 1 FROM ai_chat_question WHERE session_id=? AND state='PENDING' AND expires_at>?)
                    """, Integer.class, sessionId, sessionId, StorageTime.now()).isEmpty()) throw waitConflict();
        } else {
            wait = lockQuestionForCancellation(sessionId, actor, cancel, null);
        }
        return new LockedMessage(wait, chatTurns.lockMessageTurn(sessionId, actor, wait));
    }

    /** The writer holds the root lock. Deleting the transcript must never answer a question or resume a tool. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelIncidentAskForDeletion(String sessionId, Long actor, String runId) {
        if (runId == null || runId.isBlank()) throw waitConflict();
        lockSession(sessionId);
        if (sessionAccess != null) sessionAccess.requireOrdinaryTurn(sessionId);
        var questions = jdbc.query("""
                SELECT q.id,q.request_version FROM ai_chat_question q
                JOIN ai_chat_session c ON c.id=q.session_id AND c.user_id=q.requested_by
                JOIN ai_ops_start s ON s.session_id=c.id AND s.actor_id=c.user_id
                JOIN ai_chat_run_attempt origin ON origin.run_id=s.run_id AND origin.session_id=s.session_id
                    AND origin.attempt_no=1
                JOIN ai_chat_turn original_turn ON original_turn.id=origin.turn_id AND original_turn.session_id=c.id
                    AND original_turn.user_id=c.user_id
                JOIN ai_ops_incident i ON i.id=s.incident_id AND i.plan_id=s.plan_id
                    AND i.session_id=s.session_id AND i.actor_id=s.actor_id
                WHERE q.session_id=? AND q.run_id=? AND q.requested_by=? AND q.state='PENDING'
                    AND q.request_type='ASK' AND s.trigger_kind='INCIDENT' AND s.run_id<>''
                    AND c.parent_session_id IS NULL AND c.archived_at IS NULL AND c.resource_agent_id IS NULL
                    AND c.review_incident_ref IS NULL
                """, (rs, n) -> new CancelQuestion(rs.getString(1), rs.getLong(2)), sessionId, runId, actor);
        if (questions.size() != 1) throw waitConflict();
        var cancel = questions.get(0);
        var wait = lockQuestionForCancellation(sessionId, actor, cancel, runId);
        var turn = chatTurns.lockMessageTurn(sessionId, actor, wait);
        cancelQuestion(sessionId, actor, cancel, wait);
        var closed = chatTurns.cancelMessageWait(turn, "SESSION_DELETED");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                // Listeners persist their projections; the writer's transaction has already committed.
                try {
                    transaction.executeWithoutResult(tx -> {
                        resolveQuestion(wait.id(), wait.ref());
                        chatTurns.publish(closed);
                    });
                } catch (RuntimeException failure) {
                    log.warn("Incident deletion projection deferred for turn {}", closed.id(), failure);
                }
            }
        });
    }

    private MessageWait lockQuestionForCancellation(String sessionId, Long actor, CancelQuestion cancel, String deletionRun) {
        if (actor == null || actor <= 0 || cancel.version() < 1 || cancel.id() == null) throw waitConflict();
        // Publication holds the session lock. Pin the original run before waiting on the question
        // in the same order as an answer, without locking an unrelated approval.
        var questions = jdbc.query("""
                SELECT id,request_type,run_id FROM ai_chat_question
                WHERE session_id=? AND state='PENDING' AND expires_at>? LIMIT 2
                """, (rs, n) -> "ASK".equals(rs.getString("request_type")) && cancel.id().equals(rs.getString("id"))
                        ? rs.getString("run_id") : null,
                sessionId, StorageTime.now());
        if (questions.size() != 1) throw waitConflict();
        String origin = questions.get(0);
        if (origin == null || origin.isBlank()) throw waitConflict();
        var snapshot = lockOrigin(sessionId, origin);
        if (deletionRun != null) {
            if (!deletionRun.equals(origin) || snapshot != Origin.SUSPENDED) throw waitConflict();
        } else if (snapshot != Origin.SUSPENDED && snapshot != Origin.LEGACY) throw waitConflict();

        var locked = jdbc.query("""
                SELECT id,session_id,run_id,request_type,state,expires_at FROM ai_chat_question
                WHERE id=? AND requested_by=? AND request_version=? AND answer_json IS NULL
                  AND resolved_at IS NULL AND resolved_by IS NULL FOR UPDATE
                """, (rs, n) -> {
            if (!cancel.id().equals(rs.getString("id")) || !sessionId.equals(rs.getString("session_id"))
                    || !origin.equals(rs.getString("run_id"))
                    || !"ASK".equals(rs.getString("request_type")) || !"PENDING".equals(rs.getString("state"))) {
                throw waitConflict();
            }
            return rs.getObject("expires_at", LocalDateTime.class);
        }, cancel.id(), actor, cancel.version());
        if (locked.size() != 1) throw waitConflict();
        var expiresAt = locked.get(0);
        // Read business links in both directions without reversing the business -> session lock order.
        if (deletionRun == null && !jdbc.queryForList("""
                SELECT q.session_id FROM ai_chat_question q WHERE q.id=? AND q.session_id=?
                    AND q.requested_by=? AND q.run_id=? AND
                """ + ChatAskSuspensions.REPLACEABLE_ASK_SCOPE, String.class, cancel.id(), sessionId, actor, origin)
                .equals(List.of(sessionId))) throw waitConflict();
        var waits = jdbc.query("""
                SELECT id,session_id,wait_ref,suspended_run_id,version,user_id,state,wait_kind,loop_kind,pending_tool_name,
                    expires_at,answer_json IS NULL AS unanswered,successor_run_id,parent_continuation_id,parent_link_required,
                    payload_version,payload_json IS NOT NULL AS resumable
                FROM ai_chat_continuation WHERE session_id=? AND state IN ('WAITING','READY','RESUMING')
                LIMIT 2 FOR UPDATE
                """, (rs, n) -> {
            if (!sessionId.equals(rs.getString("session_id")) || !actor.equals(rs.getLong("user_id"))
                    || !cancel.id().equals(rs.getString("wait_ref")) || !origin.equals(rs.getString("suspended_run_id"))
                    || !WAITING.equals(rs.getString("state")) || !"QUESTION".equals(rs.getString("wait_kind"))
                    || !"MAIN".equals(rs.getString("loop_kind")) || !"askUser".equals(rs.getString("pending_tool_name"))
                    || !expiresAt.equals(rs.getObject("expires_at", LocalDateTime.class))
                    || !expiresAt.isAfter(StorageTime.now())
                    || !rs.getBoolean("resumable") || !supportedVersion(rs.getInt("payload_version"))
                    || !rs.getBoolean("unanswered") || rs.getString("successor_run_id") != null
                    || rs.getString("parent_continuation_id") != null || rs.getBoolean("parent_link_required")) {
                throw waitConflict();
            }
            return new MessageWait(rs.getString("id"), cancel.id(), origin, rs.getLong("version"),
                    snapshot == Origin.SUSPENDED);
        }, sessionId);
        if (waits.size() != 1) throw waitConflict();
        return waits.get(0);
    }

    /** Join the run store's initial snapshot transaction. Only the acknowledged commit may publish. */
    @Transactional(propagation = Propagation.MANDATORY)
    Runnable admitMessage(String sessionId, Long actor, CancelQuestion cancel, String runId,
                          String authorizationDigest, String runtimeDigest, Runnable bind) {
        if (runId == null || runId.isBlank()) throw waitConflict();
        var locked = lockMessage(sessionId, actor, cancel);
        if (bind != null) bind.run();
        var wait = locked.question();
        if (wait != null) cancelQuestion(sessionId, actor, cancel, wait);
        var closed = wait == null ? null : chatTurns.cancelMessageWait(locked.turn(), "SUPERSEDED_BY_USER_MESSAGE");
        var started = chatTurns.registerMessage(sessionId, actor, runId, authorizationDigest, runtimeDigest);
        return () -> {
            if (wait != null) resolveQuestion(wait.id(), wait.ref());
            chatTurns.publish(closed);
            chatTurns.publish(started);
        };
    }

    private void cancelQuestion(String sessionId, Long actor, CancelQuestion cancel, MessageWait wait) {
        if (wait.hasSnapshot() && !closeSuspendedRun(sessionId, wait.runId(), CANCELLED)) throw waitConflict();
        var now = StorageTime.now();
        if (jdbc.update("""
                    UPDATE ai_chat_question SET state='CANCELLED',resolved_at=?,resolved_by=?
                    WHERE id=? AND session_id=? AND run_id=? AND requested_by=? AND request_type='ASK'
                        AND state='PENDING' AND request_version=? AND expires_at>? AND answer_json IS NULL
                    """, now, actor, wait.ref(), sessionId, wait.runId(), actor, cancel.version(), now) != 1
                    || jdbc.update("""
                    UPDATE ai_chat_continuation SET state='CANCELLED',payload_json=NULL,resolved_at=?,version=version+1
                    WHERE id=? AND state='WAITING' AND version=? AND successor_run_id IS NULL AND expires_at>?
                    """, now, wait.id(), wait.version(), now) != 1) throw waitConflict();
        ChatInputs.decision(jdbc, sessionId, actor, wait.runId(), wait.id(),
                new ChatInputs.Origin(ChatInputs.Kind.ASK, actor, wait.ref()), CANCELLED);
    }

    /** Interrupt obsolete waits, interrupted origins and uncommitted claims, never committed successors. */
    public int interruptResuming() {
        // Older writers committed expiry separately from the suspended snapshot.
        expireAsks("MAIN", EXPIRED, StorageTime.now(), EXPIRY_BATCH);
        record Candidate(Row waitRow, boolean interrupted) {}
        int updated = 0;
        String after = "";
        while (true) {
            var page = jdbc.query("""
                    SELECT c.*, r.run_id AS interrupted_origin FROM ai_chat_continuation c
                    LEFT JOIN ai_chat_run_snapshot r ON r.run_id=c.suspended_run_id AND r.session_id=c.session_id
                        AND r.finished=TRUE AND r.status='INTERRUPTED'
                    WHERE c.successor_run_id IS NULL AND c.payload_version IN (1,?)
                      AND c.state IN ('WAITING','READY','RESUMING') AND c.id>?
                    ORDER BY c.id LIMIT ?
                    """, (rs, n) -> new Candidate(row(rs), rs.getString("interrupted_origin") != null),
                    ContinuationPayload.CURRENT_VERSION, after, EXPIRY_BATCH);
            for (var candidate : page) {
                var row = candidate.waitRow();
                if ((candidate.interrupted() || RESUMING.equals(row.state()) || retired(row)) && interruptClaim(row)) updated++;
            }
            if (page.size() < EXPIRY_BATCH) return updated;
            after = page.get(page.size() - 1).waitRow().id();
        }
    }

    @TransactionalEventListener
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void configurationChanged(OpsConfigurationChanged change) {
        cancelObsoleteQuestions(change.planId(), "");
    }

    private String configurationCursor = "";

    /** Also covers pre-upgrade waits and a plan change racing the original run's final write. */
    private String cancelObsoleteQuestions(Long planId, String after) {
        var rows = jdbc.query("""
                SELECT c.* FROM ai_chat_continuation c
                JOIN ai_ops_start s ON s.session_id=c.session_id AND s.actor_id=c.user_id AND s.incident_id IS NULL
                JOIN ai_chat_question q ON q.id=c.wait_ref
                WHERE c.state IN ('WAITING','READY','RESUMING') AND c.successor_run_id IS NULL
                  AND c.loop_kind='MAIN' AND c.payload_version IN (1,?) AND c.id>?
                  AND (? IS NULL OR s.plan_id=?) AND
                """ + ChatAskSuspensions.ASK_BINDING + " AND " + OpsConfigurationQuestions.CLOSED
                + " ORDER BY c.id LIMIT ?", (rs, n) -> row(rs), ContinuationPayload.CURRENT_VERSION,
                after, planId, planId, EXPIRY_BATCH);
        for (var candidate : rows) {
            try {
                terminateClaim(candidate, true);
            } catch (RuntimeException failure) {
                log.warn("Configuration question cleanup deferred for {}", candidate.id(), failure);
            }
        }
        return rows.size() < EXPIRY_BATCH ? "" : rows.get(rows.size() - 1).id();
    }

    private boolean interruptClaim(Row row) {
        return terminateClaim(row, false);
    }

    /** Close only this unconsumed wait. Never infer an answer or replay its tool. */
    private boolean terminateClaim(Row row, boolean configuration) {
        record Interrupted(ChatTurnService.Turn turn, boolean question) {}
        var changed = transaction.execute(tx -> {
            if (configuration && OpsConfigurationQuestions.lockCurrent(jdbc, row.sessionId(), row.suspendedRunId(),
                    row.userId())) return null;
            // A historical row can predate snapshots. An existing snapshot must belong to this run.
            var snapshots = jdbc.query("""
                    SELECT run_id,session_id,finished,status FROM ai_chat_run_snapshot WHERE run_id=? FOR UPDATE
                    """, (rs, n) -> row.suspendedRunId().equals(rs.getString("run_id"))
                    && row.sessionId().equals(rs.getString("session_id")) && rs.getBoolean("finished")
                    ? rs.getString("status") : null, row.suspendedRunId());
            if (!snapshots.isEmpty() && snapshots.get(0) == null) return null;
            String outcome = snapshots.isEmpty() ? null : snapshots.get(0);
            if (!configuration && !INTERRUPTED.equals(outcome) && !RESUMING.equals(row.state()) && !retired(row)) return null;
            var binding = ChatAskSuspensions.lockForInterruption(jdbc, row);
            if (binding == ChatAskSuspensions.Interruption.CONFLICT) return null;
            boolean question = binding == ChatAskSuspensions.Interruption.MATCHED;
            if (configuration && !question) return null;
            if (!question && INTERRUPTED.equals(outcome) && "QUESTION".equals(row.waitKind())
                    && "askUser".equals(row.pendingToolName()) && !retired(row)) return null;
            // Blank run IDs predate run tracking and cannot serve as a unique key.
            var locked = row.suspendedRunId().isBlank()
                    ? jdbc.query("SELECT * FROM ai_chat_continuation WHERE id=? FOR UPDATE",
                            (rs, n) -> row(rs), row.id())
                    : jdbc.query("""
                            SELECT * FROM ai_chat_continuation WHERE session_id=? AND suspended_run_id=? LIMIT 2 FOR UPDATE
                            """, (rs, n) -> row(rs), row.sessionId(), row.suspendedRunId());
            if (!locked.equals(List.of(row))) return null;
            ChatTurnService.Turn turn = null;
            boolean cancelled = configuration && (outcome == null || "WAITING_INPUT".equals(outcome));
            if (chatTurns != null && !row.suspendedRunId().isBlank()) {
                var projection = chatTurns.interruptSuspension(row, cancelled ? CANCELLED : outcome);
                if (projection == null) return null;
                turn = projection.turn();
            }
            if ("WAITING_INPUT".equals(outcome) && !closeSuspendedRun(row, cancelled ? CANCELLED : "FAILED")) {
                throw new IllegalStateException("Lost suspended snapshot");
            }
            boolean expired = configuration && WAITING.equals(row.state()) && !row.expiresAt().isAfter(StorageTime.now());
            String terminal = expired ? EXPIRED : cancelled ? CANCELLED : INTERRUPTED;
            if (!finishLocked(row, terminal, question ? (expired ? EXPIRED : CANCELLED) : null, true)
                    || tx.isRollbackOnly()) {
                throw new IllegalStateException("Interrupted suspension did not commit");
            }
            return new Interrupted(turn, question);
        });
        if (changed == null) return false;
        if (changed.turn() != null) chatTurns.publish(changed.turn());
        if (changed.question()) resolveQuestion(row);
        return true;
    }

    private static final int EXPIRY_BATCH = 200;

    public int expireDue() {
        configurationCursor = cancelObsoleteQuestions(null, configurationCursor);
        // Compare in one clock domain: the JVM writes expires_at, the database clock may differ.
        LocalDateTime now = StorageTime.now();
        // Unsettled ASK runs must not exhaust the page for other waits. Legacy main
        // questions can predate the snapshot store. Risk deadlines belong to dispatch_confirmation.
        List<Row> waiting = jdbc.query("""
                SELECT c.* FROM ai_chat_continuation c
                WHERE c.state='WAITING' AND c.payload_version IN (1,?) AND c.expires_at<=?
                  AND c.wait_kind<>'RISK_CONFIRMATION' AND NOT
                """ + CHILD_ASK + " AND NOT (" + MAIN_ASK + """
                    AND EXISTS (SELECT 1 FROM ai_chat_run_snapshot r WHERE r.run_id=c.suspended_run_id))
                ORDER BY c.expires_at LIMIT ?
                """,
                (rs, n) -> row(rs), ContinuationPayload.CURRENT_VERSION, now, EXPIRY_BATCH);
        int expired = 0;
        for (Row row : waiting) {
            // The exact run/continuation reconciler projects a successful expiry to the turn.
            if (expireWait(row)) expired++;
        }
        // Avoid joining the run and question histories on every idle resumer tick.
        int remaining = EXPIRY_BATCH - waiting.size();
        if (remaining == 0 || jdbc.queryForList("""
                SELECT c.id FROM ai_chat_continuation c WHERE c.state='WAITING' AND c.expires_at<=?
                  AND c.payload_version IN (1,?) AND
                """ + "(" + CHILD_ASK + " OR " + MAIN_ASK + ") LIMIT 1",
                String.class, now, ContinuationPayload.CURRENT_VERSION).isEmpty()) {
            return expired;
        }
        int main = expireAsks("MAIN", WAITING, now, remaining);
        return expired + main + expireAsks("SUBAGENT", WAITING, now, remaining - main);
    }

    private static boolean trackedAsk(Row row) {
        return childAsk(row.loopKind(), row.waitKind(), row.pendingToolName())
                || mainAsk(row.loopKind(), row.waitKind(), row.pendingToolName());
    }

    static boolean childAsk(String loopKind, String waitKind, String toolName) {
        return "SUBAGENT".equals(loopKind) && "QUESTION".equals(waitKind) && "askUser".equals(toolName);
    }

    static boolean mainAsk(String loopKind, String waitKind, String toolName) {
        return "MAIN".equals(loopKind) && "QUESTION".equals(waitKind) && "askUser".equals(toolName);
    }

    private static final String CHILD_ASK_EXPIRED = "The subagent's question expired without an answer.";
    private static final String CHILD_ASK = """
            (c.loop_kind='SUBAGENT' AND c.wait_kind='QUESTION' AND c.pending_tool_name='askUser')
            """;
    private static final String MAIN_ASK = """
            (c.loop_kind='MAIN' AND c.wait_kind='QUESTION' AND c.pending_tool_name='askUser')
            """;

    private int expireAsks(String loop, String state, LocalDateTime now, int limit) {
        if (limit <= 0) return 0;
        var asks = jdbc.query("""
                SELECT c.* FROM ai_chat_continuation c
                JOIN ai_chat_question q ON q.id=c.wait_ref
                JOIN ai_chat_run_snapshot r ON r.run_id=c.suspended_run_id AND r.session_id=c.session_id
                WHERE r.finished=TRUE AND r.status='WAITING_INPUT' AND c.loop_kind=? AND c.state=?
                  AND c.expires_at<=? AND c.payload_version IN (1,?) AND
                """ + EXPIRABLE_ASK + " ORDER BY c.expires_at,c.id LIMIT ?",
                (rs, n) -> row(rs), loop, state, now, ContinuationPayload.CURRENT_VERSION, limit);
        int expired = 0;
        for (Row ask : asks) {
            try {
                if (expireAsk(ask)) expired++;
            } catch (RuntimeException failure) {
                // One unavailable outbox must not prevent the resumer from draining unrelated READY rows.
                log.warn("ASK_EXPIRY_DEFERRED id={} exception={}", ask.id(), failure.getClass().getSimpleName());
            }
        }
        return expired;
    }

    /** The question worker may have committed EXPIRED independently. The finished suspension,
     * never an active or uncertain run, is the authority to publish the outcome exactly once. */
    private boolean expireAsk(Row ask) {
        if (!trackedAsk(ask) || retired(ask) || !supportedVersion(ask.payloadVersion())) return false;
        boolean child = "SUBAGENT".equals(ask.loopKind());
        boolean changed = Boolean.TRUE.equals(transaction.execute(tx -> {
            // Match the terminal writer's snapshot -> question -> continuation order. An
            // unfinished snapshot leaves the wait available for the next pass after settlement.
            var origin = lockOrigin(ask.sessionId(), ask.suspendedRunId());
            if (origin == Origin.LEGACY) {
                return !child && WAITING.equals(ask.state()) && finishInTransaction(ask, EXPIRED, EXPIRED, true);
            }
            if (origin != Origin.SUSPENDED || ask.suspendedRunId().isBlank()
                    || ask.expiresAt().isAfter(StorageTime.now()) || !lockExpiringAsk(ask)) return false;
            if (WAITING.equals(ask.state()) && !finishLocked(ask, EXPIRED, EXPIRED, true)) return false;
            if (!closeSuspendedRun(ask, child ? "FAILED" : CANCELLED)) {
                throw new IllegalStateException("Missing suspended ASK snapshot");
            }
            if (child && subagentNotifications.recordForChildSession(ask.sessionId(),
                    ask.suspendedRunId(), "FAILED", CHILD_ASK_EXPIRED, ask.userId(), null) == null) {
                throw new IllegalStateException("Missing child expiry report");
            }
            if (tx.isRollbackOnly()) throw new IllegalStateException("ASK expiry marked rollback-only");
            // readyIds and the outbox replay worker consume only committed outcomes.
            return true;
        }));
        if (changed) resolveQuestion(ask);
        return changed;
    }

    private boolean lockExpiringAsk(Row ask) {
        var question = jdbc.query("""
                SELECT id,session_id,run_id,request_type FROM ai_chat_question WHERE id=? FOR UPDATE
                """, (rs, n) -> ask.waitRef().equals(rs.getString("id"))
                        && ask.sessionId().equals(rs.getString("session_id"))
                        && ask.suspendedRunId().equals(rs.getString("run_id"))
                        && "ASK".equals(rs.getString("request_type")), ask.waitRef());
        if (!question.equals(List.of(true))) return false;
        // Recheck the exact question, decision and version under lock.
        return jdbc.query("""
                SELECT c.* FROM ai_chat_continuation c JOIN ai_chat_question q ON q.id=c.wait_ref
                WHERE c.id=? AND c.version=? AND c.state=? AND c.expires_at<=? AND
                """ + EXPIRABLE_ASK + " FOR UPDATE", (rs, n) -> row(rs),
                ask.id(), ask.version(), ask.state(), StorageTime.now()).equals(List.of(ask));
    }

    record ReadyKey(LocalDateTime createdAt, String id) {}

    List<ReadyKey> readyAfter(ReadyKey after, int limit) {
        var time = after == null ? null : after.createdAt();
        return jdbc.query("""
                SELECT created_at,id FROM ai_chat_continuation
                WHERE state='READY' AND successor_run_id IS NULL AND payload_version IN (1,?)
                  AND parent_link_required=FALSE AND parent_continuation_id IS NULL
                  AND (? IS NULL OR created_at>? OR (created_at=? AND id>?))
                ORDER BY created_at,id LIMIT ?
                """, (rs, n) -> new ReadyKey(rs.getObject(1, LocalDateTime.class), rs.getString(2)),
                ContinuationPayload.CURRENT_VERSION, time, time, time, after == null ? null : after.id(), Math.max(1, limit));
    }

    public List<String> readyIds(int limit) {
        return readyAfter(null, limit).stream().map(ReadyKey::id).toList();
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
            // Older expiry writers could clear the payload before repairing the snapshot.
            // Never infer an outcome from a generic FAILED row or replay a consumed answer.
            var now = StorageTime.now();
            expireAsks("MAIN", EXPIRED, now, EXPIRY_BATCH);
            expireAsks("SUBAGENT", EXPIRED, now, EXPIRY_BATCH);
            ChatAskSuspensions.repairReplacedAsks(jdbc);
            int updated = jdbc.update("""
                    UPDATE ai_chat_run_snapshot r SET status='FAILED'
                    WHERE r.status='WAITING_INPUT' AND r.finished=TRUE
                    AND NOT EXISTS (
                        SELECT 1 FROM ai_chat_continuation c
                        WHERE c.session_id=r.session_id AND c.suspended_run_id=r.run_id
                        AND (c.state IN ('WAITING','READY','RESUMING','RESUMED')
                            OR (c.state='EXPIRED' AND
                    """ + "(" + CHILD_ASK + " OR " + MAIN_ASK + "))))");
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

    static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getString("id"), rs.getString("session_id"), rs.getLong("user_id"),
                rs.getString("suspended_run_id"), rs.getString("loop_kind"), rs.getString("wait_kind"),
                rs.getString("wait_ref"), rs.getString("pending_tool_call_id"),
                rs.getString("pending_tool_name"), rs.getString("state"), rs.getLong("version"),
                rs.getInt("payload_version"), rs.getString("payload_json"),
                rs.getString("context_fingerprint"), rs.getString("authorization_digest"),
                rs.getString("runtime_digest"), rs.getString("answer_json"),
                rs.getString("parent_continuation_id"),
                rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("expires_at").toLocalDateTime(), rs.getString("successor_run_id"),
                rs.getBoolean("parent_link_required"));
    }
}
