package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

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
    private static final Set<String> ACTIVE = Set.of(WAITING, READY, RESUMING);
    private static final Set<String> TERMINAL = Set.of(RESUMED, CANCELLED, EXPIRED, INTERRUPTED, STALE);

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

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
        this.jdbc = jdbc;
        this.json = json;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Row(String id, String sessionId, Long userId, String suspendedRunId, String loopKind,
                      String waitKind, String waitRef, String pendingToolCallId, String pendingToolName,
                      String state, long version, int payloadVersion, String payloadJson,
                      String contextFingerprint, String authorizationDigest, String runtimeDigest,
                      String answerJson, String parentContinuationId,
                      LocalDateTime createdAt, LocalDateTime expiresAt) {
        /** Compatibility constructor for callers/tests created before the fingerprint split. */
        public Row(String id, String sessionId, Long userId, String suspendedRunId, String loopKind,
                   String waitKind, String waitRef, String pendingToolCallId, String pendingToolName,
                   String state, long version, int payloadVersion, String payloadJson,
                   String contextFingerprint, String answerJson, String parentContinuationId,
                   LocalDateTime createdAt, LocalDateTime expiresAt) {
            this(id, sessionId, userId, suspendedRunId, loopKind, waitKind, waitRef,
                    pendingToolCallId, pendingToolName, state, version, payloadVersion, payloadJson,
                    contextFingerprint, null, null, answerJson, parentContinuationId, createdAt, expiresAt);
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
        Fingerprint stable = fingerprint == null ? new Fingerprint(null, null, "") : fingerprint;
        String id = transaction.execute(status -> {
            List<String> active = jdbc.query("SELECT id FROM ai_chat_continuation WHERE session_id=? "
                            + "AND state IN ('WAITING','READY','RESUMING') FOR UPDATE",
                    (rs, n) -> rs.getString(1), sessionId);
            if (!active.isEmpty()) throw new BusinessException(409, "SESSION_ALREADY_WAITING");
            String created = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,"
                            + "wait_kind,wait_ref,pending_tool_call_id,pending_tool_name,state,version,"
                            + "payload_version,payload_json,context_fingerprint,authorization_digest,"
                            + "runtime_digest,parent_continuation_id,created_at,expires_at) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,'WAITING',1,?,?,?,?,?,?,NOW(6),?)",
                    created, sessionId, userId, suspendedRunId == null ? "" : suspendedRunId, loopKind,
                    waitKind, waitRef, pendingToolCallId, pendingToolName, ContinuationPayload.CURRENT_VERSION,
                    write(payload), stable.combined(), stable.authorizationDigest(), stable.runtimeDigest(),
                    parentContinuationId, expiresAt);
            return created;
        });
        if (id != null && events != null && "RISK_CONFIRMATION".equals(waitKind)) {
            try {
                events.publishEvent(new ChatContinuationWaitingEvent(sessionId, userId, waitKind, waitRef));
            } catch (RuntimeException ignored) {
                // Auto-approve reconciliation remains the fallback when a listener is unavailable.
            }
        }
        return id;
    }

    public Row find(String id) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE id=?", (rs, n) -> row(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void linkParent(String childContinuationId, String parentContinuationId) {
        jdbc.update("UPDATE ai_chat_continuation SET parent_continuation_id=? WHERE id=?",
                parentContinuationId, childContinuationId);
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

    public String payloadJson(String id) {
        Row row = find(id);
        return row == null ? null : row.payloadJson();
    }

    public ContinuationPayload payload(Row row) {
        if (row.payloadJson() == null) throw new IllegalStateException("Continuation payload missing");
        if (row.payloadVersion() != ContinuationPayload.CURRENT_VERSION) {
            throw new IllegalStateException("Unknown continuation payload version " + row.payloadVersion());
        }
        try {
            return json.readValue(row.payloadJson(), ContinuationPayload.class);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot decode continuation payload", failure);
        }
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
        // DispatchConfirmationService persists expires_at using JVM LocalDateTime.now().
        if (row.expiresAt().isBefore(LocalDateTime.now())) return null;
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

    /** Plan decision endpoint: validates actor/session/plan and moves WAITING to READY. */
    public Ready decidePlan(String sessionId, String planId, Long userId, boolean accepted) {
        return transaction.execute(status -> {
            List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE wait_ref=? FOR UPDATE",
                    (rs, n) -> row(rs), planId);
            if (rows.isEmpty()) return null;
            Row row = rows.get(0);
            if (!"PLAN_CONFIRM".equals(row.loopKind()) || !"PLAN_CONFIRMATION".equals(row.waitKind())
                    || !WAITING.equals(row.state()) || !Objects.equals(row.sessionId(), sessionId)
                    || !Objects.equals(row.userId(), userId)) return null;
            if (!row.expiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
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
        List<String> ids = jdbc.query("SELECT id FROM ai_chat_continuation WHERE wait_ref=? "
                + "AND state IN ('WAITING','READY','RESUMING')", (rs, n) -> rs.getString(1), waitRef);
        ids.forEach(this::markExpired);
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

    /** Conditional claim; exactly one concurrent answer can move a record out of READY. */
    public Row claimReady(String id) {
        Row row = find(id);
        if (row == null || !READY.equals(row.state())) return null;
        int updated = jdbc.update("UPDATE ai_chat_continuation SET state='RESUMING',version=version+1 "
                + "WHERE id=? AND state='READY' AND version=?", id, row.version());
        return updated == 1 ? find(id) : null;
    }

    public void markResumed(String id) {
        terminal(id, RESUMED, "CANCELLED");
    }

    public void markStale(String id) {
        terminal(id, STALE, "CANCELLED");
    }

    public void markInterrupted(String id) {
        terminal(id, INTERRUPTED, "CANCELLED");
    }

    public void markExpired(String id) {
        terminal(id, EXPIRED, "EXPIRED");
    }

    public void revertToReady(String id) {
        jdbc.update("UPDATE ai_chat_continuation SET state='READY',version=version+1 "
                + "WHERE id=? AND state='RESUMING'", id);
    }

    private void terminal(String id, String state, String questionState) {
        Row row = find(id);
        if (row == null) return;
        jdbc.update("UPDATE ai_chat_continuation SET state=?,payload_json=NULL,resolved_at=NOW(6),"
                + "version=version+1 WHERE id=? AND state NOT IN ('RESUMED','CANCELLED','EXPIRED','INTERRUPTED','STALE')",
                state, id);
        if (row.waitRef() != null && (row.waitKind().equals("QUESTION") || row.waitKind().equals("REPEATED_CALL"))) {
            jdbc.update("UPDATE ai_chat_question SET state=?,resolved_at=NOW(6) WHERE id=? AND state='PENDING'",
                    questionState, row.waitRef());
            if (notifications != null) notifications.resolveRequest(row.waitRef());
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
            int updated = jdbc.update("UPDATE ai_chat_continuation SET state='CANCELLED',payload_json=NULL,"
                            + "resolved_at=NOW(6),version=version+1 WHERE id=? AND state IN ('WAITING','READY','RESUMING')",
                    row.id());
            if (updated == 1) {
                refs.add(row.waitRef());
                if (row.waitKind().equals("QUESTION") || row.waitKind().equals("REPEATED_CALL")) {
                    jdbc.update("UPDATE ai_chat_question SET state='CANCELLED',resolved_at=NOW(6) "
                            + "WHERE id=? AND state='PENDING'", row.waitRef());
                }
            }
        }
        return refs;
    }

    /** Crash recovery: a record in RESUMING may already have executed tools and is never retried. */
    public int interruptResuming() {
        List<String> interruptedSessions = jdbc.query(
                "SELECT DISTINCT session_id FROM ai_chat_continuation WHERE state='RESUMING'",
                (rs, n) -> rs.getString(1));
        int updated = jdbc.update("UPDATE ai_chat_continuation SET state='INTERRUPTED',payload_json=NULL,"
                + "resolved_at=NOW(6),version=version+1 WHERE state='RESUMING'");
        if (chatTurns != null) {
            interruptedSessions.forEach(sessionId ->
                    chatTurns.markRunFailed(sessionId, null, "INTERRUPTED"));
        }
        return updated;
    }

    public int expireDue() {
        // Compare in one clock domain: the JVM writes expires_at, the database clock may differ.
        List<Row> waiting = jdbc.query("SELECT * FROM ai_chat_continuation WHERE state='WAITING' "
                + "ORDER BY expires_at LIMIT 200", (rs, n) -> row(rs));
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        int expired = 0;
        for (Row row : waiting) {
            if (row.expiresAt().isAfter(now)) continue;
            if ("RISK_CONFIRMATION".equals(row.waitKind())) continue; // dispatch_confirmation owns this deadline
            if ("PLAN_CONFIRMATION".equals(row.waitKind())) {
                jdbc.update("UPDATE ai_chat_continuation SET state='READY',answer_json=?,version=version+1 "
                                + "WHERE id=? AND state='WAITING'", "{\"status\":\"EXPIRED\"}", row.id());
                continue;
            }
            markExpired(row.id());
            if (chatTurns != null) {
                chatTurns.markWaitClosed(row.sessionId(), "CANCELLED", "WAIT_EXPIRED");
            }
            expired++;
        }
        return expired;
    }

    public List<String> readyIds(int limit) {
        return jdbc.query("SELECT id FROM ai_chat_continuation WHERE state='READY' "
                        + "ORDER BY created_at ASC LIMIT ?", (rs, n) -> rs.getString(1), Math.max(1, limit));
    }

    /**
     * A finished WAITING_INPUT run with no continuation can never resume. Older failures
     * (or a continuation marked STALE) used to leave the sidebar showing "等待你回复" forever.
     * Persist the terminal fact so every reader sees the same ended state.
     */
    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${ai.chat.orphan-waiting-repair-ms:60000}",
            initialDelayString = "${ai.chat.orphan-waiting-repair-initial-ms:15000}")
    public void repairOrphanedWaitingRuns() {
        try {
            List<String> orphanedSessions = jdbc.query(
                    "SELECT DISTINCT r.session_id FROM ai_chat_run_snapshot r "
                            + "WHERE r.status='WAITING_INPUT' AND r.finished=TRUE "
                            + "AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation c "
                            + "WHERE c.session_id=r.session_id AND c.state IN ('WAITING','READY','RESUMING'))",
                    (rs, n) -> rs.getString(1));
            int updated = jdbc.update("UPDATE ai_chat_run_snapshot r SET r.status='FAILED' "
                    + "WHERE r.status='WAITING_INPUT' AND r.finished=TRUE "
                    + "AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation c "
                    + "WHERE c.session_id=r.session_id AND c.state IN ('WAITING','READY','RESUMING'))");
            if (updated > 0) log.warn("CHAT_ORPHANED_WAITING_RUNS_REPAIRED count={}", updated);
            if (chatTurns != null) {
                orphanedSessions.forEach(sessionId ->
                        chatTurns.markRunFailed(sessionId, null, "ORPHAN_WAITING"));
            }
        } catch (RuntimeException failure) {
            log.warn("CHAT_ORPHANED_WAITING_RUNS_REPAIR_FAILED exception={}",
                    failure.getClass().getSimpleName());
        }
    }

    /** Expiry is a business deadline, not permission to call the model. */
    public LocalDateTime questionExpiry(String questionId) {
        List<LocalDateTime> rows = jdbc.query("SELECT expires_at FROM ai_chat_question WHERE id=?",
                (rs, n) -> rs.getTimestamp(1).toLocalDateTime(), questionId);
        return rows.isEmpty() ? LocalDateTime.now(ZoneOffset.UTC).plus(defaultQuestionTtl()) : rows.get(0);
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
                rs.getTimestamp("expires_at").toLocalDateTime());
    }
}
