package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    @Value("${ai.chat.suspend-on-input.enabled:false}")
    private boolean suspendEnabled;

    @Value("${ai.question.default-ttl:PT24H}")
    private Duration defaultQuestionTtl = Duration.ofHours(24);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatNotificationService notifications;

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
                      String contextFingerprint, String answerJson, String parentContinuationId,
                      LocalDateTime createdAt, LocalDateTime expiresAt) { }

    public record Ready(String id, String waitKind) { }

    public boolean suspendEnabled() { return suspendEnabled; }

    public Duration defaultQuestionTtl() {
        long seconds = Math.max(60, Math.min(604800, defaultQuestionTtl.toSeconds()));
        return Duration.ofSeconds(seconds);
    }

    /** Called before a suspension record is written; there may only be one active record per session. */
    public String createWaiting(String sessionId, Long userId, String suspendedRunId, String loopKind,
                                String waitKind, String waitRef, String pendingToolCallId,
                                String pendingToolName, ContinuationPayload payload,
                                String fingerprint, LocalDateTime expiresAt) {
        if (!suspendEnabled) throw new IllegalStateException("Suspension is disabled");
        return transaction.execute(status -> {
            List<String> active = jdbc.query("SELECT id FROM ai_chat_continuation WHERE session_id=? "
                            + "AND state IN ('WAITING','READY','RESUMING') FOR UPDATE",
                    (rs, n) -> rs.getString(1), sessionId);
            if (!active.isEmpty()) throw new BusinessException(409, "SESSION_ALREADY_WAITING");
            String id = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,"
                            + "wait_kind,wait_ref,pending_tool_call_id,pending_tool_name,state,version,"
                            + "payload_version,payload_json,context_fingerprint,created_at,expires_at) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,'WAITING',1,?,?,?,NOW(6),?)",
                    id, sessionId, userId, suspendedRunId == null ? "" : suspendedRunId, loopKind,
                    waitKind, waitRef, pendingToolCallId, pendingToolName, ContinuationPayload.CURRENT_VERSION,
                    write(payload), fingerprint, expiresAt);
            return id;
        });
    }

    public Row find(String id) {
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE id=?", (rs, n) -> row(rs), id);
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
        List<Row> rows = jdbc.query("SELECT * FROM ai_chat_continuation WHERE wait_ref=? FOR UPDATE",
                (rs, n) -> row(rs), waitRef);
        if (rows.isEmpty()) return null;
        Row row = rows.get(0);
        if (!WAITING.equals(row.state())) return null;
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
                        + "AND state IN ('WAITING','READY')", (rs, n) -> row(rs), sessionId);
        List<String> refs = new ArrayList<>();
        for (Row row : active) {
            int updated = jdbc.update("UPDATE ai_chat_continuation SET state='CANCELLED',payload_json=NULL,"
                            + "resolved_at=NOW(6),version=version+1 WHERE id=? AND state IN ('WAITING','READY')",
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
        return jdbc.update("UPDATE ai_chat_continuation SET state='INTERRUPTED',payload_json=NULL,"
                + "resolved_at=NOW(6),version=version+1 WHERE state='RESUMING'");
    }

    public int expireDue() {
        // Compare in one clock domain: the JVM writes expires_at, the database clock may differ.
        List<Row> waiting = jdbc.query("SELECT * FROM ai_chat_continuation WHERE state='WAITING' "
                + "ORDER BY expires_at LIMIT 200", (rs, n) -> row(rs));
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        int expired = 0;
        for (Row row : waiting) {
            if (!row.expiresAt().isAfter(now)) {
                markExpired(row.id());
                expired++;
            }
        }
        return expired;
    }

    public List<String> readyIds(int limit) {
        return jdbc.query("SELECT id FROM ai_chat_continuation WHERE state='READY' "
                        + "ORDER BY created_at ASC LIMIT ?", (rs, n) -> rs.getString(1), Math.max(1, limit));
    }

    /** Expiry is a business deadline, not permission to call the model. */
    public LocalDateTime questionExpiry(String questionId) {
        List<LocalDateTime> rows = jdbc.query("SELECT expires_at FROM ai_chat_question WHERE id=?",
                (rs, n) -> rs.getTimestamp(1).toLocalDateTime(), questionId);
        return rows.isEmpty() ? LocalDateTime.now(ZoneOffset.UTC).plus(defaultQuestionTtl()) : rows.get(0);
    }

    public String fingerprint(AiToolContext context, String agentKey, String agentHash,
                              Collection<String> toolNames, String provider, String model) {
        try {
            var canonical = new java.util.TreeMap<String, Object>();
            canonical.put("userId", context.userId());
            canonical.put("executionMode", context.executionMode().name());
            canonical.put("scope", ContinuationPayload.scope(context.scope()));
            canonical.put("agentKey", agentKey == null ? "" : agentKey);
            canonical.put("agentHash", agentHash == null ? "" : agentHash);
            canonical.put("tools", toolNames == null ? List.of() : toolNames.stream().sorted().toList());
            canonical.put("provider", provider == null ? "" : provider);
            canonical.put("model", model == null ? "" : model);
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(json.writeValueAsString(canonical).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot compute continuation fingerprint", failure);
        }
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
                rs.getString("context_fingerprint"), rs.getString("answer_json"),
                rs.getString("parent_continuation_id"),
                rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("expires_at").toLocalDateTime());
    }
}
