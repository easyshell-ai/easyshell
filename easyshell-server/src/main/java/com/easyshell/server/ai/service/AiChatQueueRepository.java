package com.easyshell.server.ai.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** JDBC repository for the Flyway-owned chat queue; no second Hibernate truth. */
@Repository
public class AiChatQueueRepository {
    public static final String DELIVERY_QUEUE = "queue";
    public static final String DELIVERY_STEER = "steer";

    private final JdbcTemplate jdbc;

    public AiChatQueueRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Row(long id, String sessionId, long userId, String sourceIp, String requestJson,
                      String state, int attempts, Instant nextAttemptAt, String lastError,
                      Instant createdAt, Instant updatedAt, String delivery) {
        /** Legacy test/constructor shape: every row written before MD-3 was a queue row. */
        public Row(long id, String sessionId, long userId, String sourceIp, String requestJson,
                   String state, int attempts, Instant nextAttemptAt, String lastError,
                   Instant createdAt, Instant updatedAt) {
            this(id, sessionId, userId, sourceIp, requestJson, state, attempts, nextAttemptAt,
                    lastError, createdAt, updatedAt, DELIVERY_QUEUE);
        }
    }

    public long insert(String sessionId, long userId, String sourceIp, String requestJson, Instant nextAttemptAt) {
        return insert(sessionId, userId, sourceIp, requestJson, nextAttemptAt, DELIVERY_QUEUE);
    }

    public long insert(String sessionId, long userId, String sourceIp, String requestJson,
                       Instant nextAttemptAt, String delivery) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update((org.springframework.jdbc.core.PreparedStatementCreator) connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO ai_chat_queued_message (session_id,user_id,source_ip,request_json,state,"
                            + "attempts,next_attempt_at,delivery) VALUES (?,?,?,?,'PENDING',0,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, sessionId);
            ps.setLong(2, userId);
            ps.setString(3, sourceIp);
            ps.setString(4, requestJson);
            ps.setTimestamp(5, Timestamp.from(nextAttemptAt));
            ps.setString(6, delivery);
            return ps;
        }, key);
        Number id = null;
        for (var entry : key.getKeys().entrySet()) {
            if ("id".equalsIgnoreCase(entry.getKey()) && entry.getValue() instanceof Number number) {
                id = number;
                break;
            }
        }
        if (id == null) {
            id = key.getKeys().values().stream().filter(Number.class::isInstance)
                    .map(Number.class::cast).findFirst().orElse(null);
        }
        if (id == null) throw new IllegalStateException("Chat queue insert did not return an id");
        return id.longValue();
    }

    public List<Row> list(long userId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return jdbc.query("SELECT * FROM ai_chat_queued_message WHERE user_id=? ORDER BY session_id,id",
                    this::map, userId);
        }
        return jdbc.query("SELECT * FROM ai_chat_queued_message WHERE user_id=? AND session_id=? ORDER BY id",
                this::map, userId, sessionId);
    }

    public Optional<Row> find(long id, long userId) {
        return jdbc.query("SELECT * FROM ai_chat_queued_message WHERE id=? AND user_id=?",
                this::map, id, userId).stream().findFirst();
    }

    public int pendingCount(String sessionId, long userId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_queued_message "
                + "WHERE session_id=? AND user_id=? AND state IN ('PENDING','SENDING')", Integer.class, sessionId, userId);
        return count == null ? 0 : count;
    }

    /** Only queue rows may be dispatched by the background sender. */
    public List<Row> due(Instant now, int limit) {
        return jdbc.query("SELECT * FROM ai_chat_queued_message WHERE delivery='queue' AND state='PENDING' "
                + "AND next_attempt_at<=? ORDER BY id LIMIT ?", this::map, Timestamp.from(now), limit);
    }

    /** One queue row for a session; never a steer row. */
    public List<Row> firstQueueForSessionForUpdate(String sessionId, Instant now, int limit) {
        return jdbc.query("SELECT * FROM ai_chat_queued_message WHERE session_id=? AND delivery='queue' "
                        + "AND state='PENDING' AND (attempts=0 OR next_attempt_at<=?) ORDER BY id LIMIT ? FOR UPDATE",
                this::map, sessionId, Timestamp.from(now), limit);
    }

    /**
     * A session is busy while a run is unfinished or an AI-34 question/confirmation is
     * still active. Keep the continuation states in sync with
     * {@link AiChatContinuationService#findActiveBySession(String)}.
     */
    public boolean hasActiveRun(String sessionId) {
        return hasUnfinishedRun(sessionId) || hasActiveContinuation(sessionId);
    }

    /** The chat-run mutation lease only: an unfinished model run in this process. */
    public boolean hasUnfinishedRun(String sessionId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_snapshot "
                + "WHERE session_id=? AND finished=FALSE", Integer.class, sessionId);
        return count != null && count > 0;
    }

    /** WAITING/READY/RESUMING match AiChatContinuationService.findActiveBySession. */
    public boolean hasActiveContinuation(String sessionId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_continuation "
                + "WHERE session_id=? AND state IN ('WAITING','READY','RESUMING')", Integer.class, sessionId);
        return count != null && count > 0;
    }

    /** Queue-only claim: the dispatcher must never take a steer row. */
    public boolean claimQueue(long id) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='SENDING', updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND delivery='queue' AND state='PENDING'", id) == 1;
    }

    /** Legacy alias retained for isolated tests; production paths use claimQueue/claimSteer. */
    public boolean claim(long id) {
        return claimQueue(id);
    }

    /** Steer-only claim after Phase A wrote history and selected the row FOR UPDATE. */
    public boolean claimSteer(long id) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='SENDING', updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND delivery='steer' AND state='PENDING'", id) == 1;
    }

    public List<Row> steerPendingForUpdate(String sessionId) {
        return jdbc.query("SELECT * FROM ai_chat_queued_message WHERE session_id=? AND delivery='steer' "
                + "AND state='PENDING' ORDER BY id FOR UPDATE", this::map, sessionId);
    }

    public int markSteerSending(long id) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='SENDING', updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND delivery='steer' AND state='PENDING'", id);
    }

    public int deleteSteerSending(long id) {
        return jdbc.update("DELETE FROM ai_chat_queued_message WHERE id=? AND delivery='steer' AND state='SENDING'", id);
    }

    public int failSteerSending(String sessionId, String error) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='FAILED', last_error=?, "
                        + "updated_at=CURRENT_TIMESTAMP(6) WHERE session_id=? AND delivery='steer' AND state='SENDING'",
                trim(error), sessionId);
    }

    public int steerPendingToQueuePending(String sessionId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET delivery='queue', state='PENDING', "
                        + "next_attempt_at=CURRENT_TIMESTAMP(6), last_error=NULL, updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE session_id=? AND delivery='steer' AND state='PENDING'", sessionId);
    }

    public int steerPendingToQueueFailed(String sessionId, String error) {
        return jdbc.update("UPDATE ai_chat_queued_message SET delivery='queue', state='FAILED', last_error=?, "
                        + "updated_at=CURRENT_TIMESTAMP(6) WHERE session_id=? AND delivery='steer' AND state='PENDING'",
                trim(error), sessionId);
    }

    public int failSteerPending(String sessionId, String error) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='FAILED', last_error=?, "
                        + "updated_at=CURRENT_TIMESTAMP(6) WHERE session_id=? AND delivery='steer' AND state='PENDING'",
                trim(error), sessionId);
    }

    public int failSteer(long id, String error) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='FAILED', last_error=?, "
                        + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND delivery='steer' AND state='PENDING'",
                trim(error), id);
    }

    public List<String> sessionsWithSteerWork() {
        return jdbc.queryForList("SELECT DISTINCT session_id FROM ai_chat_queued_message "
                + "WHERE delivery='steer' AND state IN ('PENDING','SENDING')", String.class);
    }

    public boolean hasSteerPending(String sessionId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_queued_message "
                + "WHERE session_id=? AND delivery='steer' AND state='PENDING'", Integer.class, sessionId);
        return count != null && count > 0;
    }

    /** Conditional queue→steer transition; zero rows means another actor changed the row. */
    public int promoteToSteer(long id, long userId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET delivery='steer', updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'", id, userId);
    }

    public boolean take(long id, long userId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='SENDING', updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'", id, userId) == 1;
    }

    /** Make a pending queue row due now; the single server dispatcher still owns the send. */
    public int dispatchNow(long id, long userId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET next_attempt_at=CURRENT_TIMESTAMP(6), "
                + "last_error=NULL, updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'", id, userId);
    }

    /**
     * Delete a row the user still owns. A steer row already claimed by Phase A is history
     * and cannot be removed here; both queue and steer rows otherwise may be deleted.
     */
    public int delete(long id, long userId) {
        return jdbc.update("DELETE FROM ai_chat_queued_message WHERE id=? AND user_id=? "
                + "AND NOT (delivery='steer' AND state='SENDING')", id, userId);
    }

    /** Only a queue dispatcher claim can be completed. */
    public int complete(long id) {
        return jdbc.update("DELETE FROM ai_chat_queued_message WHERE id=? AND delivery='queue' AND state='SENDING'", id);
    }

    public int release(long id, Instant nextAttemptAt, String error) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='PENDING', attempts=attempts+1, "
                        + "next_attempt_at=?, last_error=?, updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE id=? AND delivery='queue' AND state='SENDING'",
                Timestamp.from(nextAttemptAt), trim(error), id);
    }

    public int fail(long id, String error) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='FAILED', last_error=?, "
                + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND delivery='queue' "
                + "AND state IN ('PENDING','SENDING')", trim(error), id);
    }

    /**
     * Retry is allowed only for FAILED rows. A failed steer becomes a queue retry so it
     * can never be delivered twice through the steer history path.
     */
    public int retry(long id, long userId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET delivery='queue', state='PENDING', "
                + "next_attempt_at=CURRENT_TIMESTAMP(6), last_error=NULL, updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND state='FAILED'", id, userId);
    }

    public int edit(long id, long userId, String requestJson) {
        return jdbc.update("UPDATE ai_chat_queued_message SET request_json=?, updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'", requestJson, id, userId);
    }

    /** Only queue SENDING may be recovered. Steer SENDING means history was already written. */
    public int recoverStaleSending(Instant before) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='PENDING', next_attempt_at=CURRENT_TIMESTAMP(6), "
                + "attempts=attempts+1, last_error='恢复中断的发送', updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE delivery='queue' AND state='SENDING' AND updated_at<?", Timestamp.from(before));
    }

    private Row map(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Row(rs.getLong("id"), rs.getString("session_id"), rs.getLong("user_id"),
                rs.getString("source_ip"), rs.getString("request_json"), rs.getString("state"),
                rs.getInt("attempts"), toInstant(rs.getTimestamp("next_attempt_at")),
                rs.getString("last_error"), toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")), rs.getString("delivery"));
    }

    private Instant toInstant(Timestamp value) { return value == null ? Instant.EPOCH : value.toInstant(); }

    private String trim(String value) {
        if (value == null) return null;
        return value.length() <= 500 ? value : value.substring(0, 500);
    }
}
