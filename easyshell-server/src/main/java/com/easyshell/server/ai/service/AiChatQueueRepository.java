package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
    private static final String STEER_RUN_ID = "_steerRunId";
    private static final String REPORT_RUN_ID = "_reportRunId";
    static final String INVESTIGATION_PROTECTED = "INVESTIGATION_SESSION_PROTECTED";
    private static final String USER_ITEM = " AND NOT EXISTS (SELECT 1 FROM ai_chat_subagent_notification n "
            + "WHERE n.queue_item_id=ai_chat_queued_message.id)";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final AiSessionAccess access;

    public AiChatQueueRepository(JdbcTemplate jdbc) { this(jdbc, null); }

    @org.springframework.beans.factory.annotation.Autowired
    public AiChatQueueRepository(JdbcTemplate jdbc, AiSessionAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    boolean investigation(String sessionId) {
        return access != null && access.isInvestigation(sessionId);
    }

    void requireUserDelivery(String sessionId) {
        if (investigation(sessionId)) throw new BusinessException(409, INVESTIGATION_PROTECTED);
    }

    public record Row(long id, String sessionId, long userId, String sourceIp, String requestJson,
                      String state, int attempts, Instant nextAttemptAt, String lastError,
                      Instant createdAt, Instant updatedAt, String delivery, String steerRunId, boolean reportSteer) {
        public Row(long id, String sessionId, long userId, String sourceIp, String requestJson,
                   String state, int attempts, Instant nextAttemptAt, String lastError,
                   Instant createdAt, Instant updatedAt, String delivery) {
            this(id, sessionId, userId, sourceIp, requestJson, state, attempts, nextAttemptAt,
                    lastError, createdAt, updatedAt, delivery, null, false);
        }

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
        // Background reports also use this entry point. They may only join their own actor's run.
        if (DELIVERY_STEER.equals(delivery)) {
            var target = activeSteerTarget(sessionId).filter(run -> run.userId() == userId);
            if (target.isPresent()) {
                return insertRow(sessionId, userId, sourceIp, bindSteer(requestJson, REPORT_RUN_ID, target.get().runId()),
                        nextAttemptAt, DELIVERY_STEER);
            }
            delivery = DELIVERY_QUEUE;
        }
        return insertRow(sessionId, userId, sourceIp, requestJson, nextAttemptAt, delivery);
    }

    long insertSteer(SteerTarget target, String sourceIp, String requestJson, Instant nextAttemptAt) {
        requireUserDelivery(target.sessionId());
        return insertRow(target.sessionId(), target.userId(), sourceIp, bindSteer(requestJson, STEER_RUN_ID, target.runId()),
                nextAttemptAt, DELIVERY_STEER);
    }

    private long insertRow(String sessionId, long userId, String sourceIp, String requestJson,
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
        return list(userId, sessionId, false);
    }

    List<Row> list(long userId, String sessionId, boolean userItemsOnly) {
        String query = "SELECT * FROM ai_chat_queued_message WHERE user_id=?" + (userItemsOnly ? USER_ITEM : "");
        if (sessionId == null || sessionId.isBlank()) {
            return jdbc.query(query + " ORDER BY session_id,id", this::map, userId);
        }
        return jdbc.query(query + " AND session_id=? ORDER BY id", this::map, userId, sessionId);
    }

    boolean isSubagentReport(long id) {
        return !jdbc.queryForList("SELECT 1 FROM ai_chat_subagent_notification WHERE queue_item_id=? LIMIT 1",
                Integer.class, id).isEmpty();
    }

    /** Resolve by queue id alone first: a corrupt association must never fall through as human input. */
    Optional<String> reportContext(Row row) {
        var reports = jdbc.query("SELECT * FROM ai_chat_subagent_notification WHERE queue_item_id=? LIMIT 2",
                (rs, n) -> new SubagentTerminalNotificationService.Notification(
                        rs.getString("notification_id"), rs.getString("parent_session_id"),
                        rs.getString("child_session_id"), rs.getString("child_run_id"), rs.getLong("user_id"),
                        rs.getString("source_ip"), rs.getString("agent_name"), rs.getString("description"),
                        rs.getString("terminal_status"), rs.getString("result_body"), rs.getString("state"), row.id()),
                row.id());
        if (reports.isEmpty() && !row.reportSteer()) return Optional.empty();
        if (reports.size() != 1 || !row.sessionId().equals(reports.get(0).parentSessionId())
                || row.userId() != reports.get(0).userId() || !"DELIVERED".equals(reports.get(0).state())) {
            throw new BusinessException(400, "Invalid background report association");
        }
        return Optional.of(SubagentTerminalNotificationService.renderSyntheticMessage(reports.get(0)));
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

    record SteerTarget(String sessionId, String runId, long userId) { }

    /**
     * A shared session's owner is not necessarily the actor of its running turn. Keep unmatched
     * snapshots and turns in the result so a second candidate cannot be hidden by an inner join.
     */
    Optional<SteerTarget> activeSteerTarget(String sessionId) {
        var rows = jdbc.query("""
                SELECT a.run_id, t.user_id
                FROM ai_chat_run_snapshot r
                LEFT JOIN ai_chat_turn t ON t.session_id=r.session_id AND t.status='RUNNING'
                LEFT JOIN ai_chat_run_attempt a ON a.session_id=r.session_id AND a.turn_id=t.id
                    AND a.run_id=r.run_id AND a.run_id=t.active_run_id
                    AND a.status='RUNNING' AND a.finished_at IS NULL
                    AND t.finished_at IS NULL AND r.status='RUNNING'
                WHERE r.session_id=? AND r.finished=FALSE LIMIT 2
                """, (rs, n) -> new SteerTarget(sessionId, rs.getString(1), rs.getLong(2)), sessionId);
        if (rows.size() != 1) return Optional.empty();
        var target = rows.get(0);
        return target.runId() == null || target.runId().isBlank() || target.userId() <= 0
                ? Optional.empty() : Optional.of(target);
    }

    boolean wasRunActor(String sessionId, String runId, long userId) {
        return !jdbc.queryForList("""
                SELECT 1 FROM ai_chat_run_attempt a JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=a.session_id
                WHERE a.session_id=? AND a.run_id=? AND t.user_id=?
                """, Integer.class, sessionId, runId, userId).isEmpty();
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

    List<Row> pendingSteers(SteerTarget target, boolean forUpdate) {
        boolean reportsOnly = forUpdate ? restrictSteersLocked(target.sessionId()) : investigation(target.sessionId());
        return jdbc.query("""
                SELECT q.*, EXISTS(SELECT 1 FROM ai_chat_subagent_notification n
                    WHERE n.queue_item_id=q.id) AS linked_report
                FROM ai_chat_queued_message q WHERE q.session_id=? AND q.user_id=?
                    AND q.delivery='steer' AND q.state='PENDING' ORDER BY q.id
                """ + (forUpdate ? " FOR UPDATE" : ""), rs -> {
            var rows = new java.util.ArrayList<Row>();
            while (rs.next()) {
                var row = map(rs, rows.size());
                // Legacy promotions without a trusted outbox binding must wait for independent dispatch.
                if ((!reportsOnly || row.reportSteer()) && target.runId().equals(row.steerRunId())
                        && row.reportSteer() == rs.getBoolean("linked_report")) {
                    rows.add(row);
                }
            }
            return rows;
        }, target.sessionId(), target.userId());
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

    /** Returns true for a protected transcript. Only outbox-linked items may remain pending. */
    boolean restrictSteersLocked(String sessionId) {
        if (!investigation(sessionId)) return false;
        jdbc.update("UPDATE ai_chat_queued_message SET state='FAILED', last_error=?, updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE session_id=? AND delivery='steer' AND state='PENDING'" + USER_ITEM,
                INVESTIGATION_PROTECTED, sessionId);
        return true;
    }

    public int steerPendingToQueuePending(String sessionId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET delivery='queue', state='PENDING', "
                        + "next_attempt_at=CURRENT_TIMESTAMP(6), last_error=NULL, updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE session_id=? AND delivery='steer' AND state='PENDING'", sessionId);
    }

    public void deferSteer(long id) {
        jdbc.update("UPDATE ai_chat_queued_message SET delivery='queue', next_attempt_at=CURRENT_TIMESTAMP(6), "
                + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND delivery='steer' AND state='PENDING'", id);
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

    /** Conditional queue→steer transition; zero rows means another actor changed the row. */
    public int promoteToSteer(long id, long userId) {
        var rows = jdbc.query("SELECT * FROM ai_chat_queued_message WHERE id=? AND user_id=? "
                + "AND delivery='queue' AND state='PENDING'" + USER_ITEM + " FOR UPDATE", this::map, id, userId);
        if (rows.isEmpty()) return 0;
        var row = rows.get(0);
        if (investigation(row.sessionId())) return 0;
        var target = activeSteerTarget(row.sessionId()).orElse(null);
        if (target == null || target.userId() != userId) return 0;
        return jdbc.update("UPDATE ai_chat_queued_message SET delivery='steer', request_json=?, updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'",
                bindSteer(row.requestJson(), STEER_RUN_ID, target.runId()), id, userId);
    }

    public boolean take(long id, long userId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='SENDING', updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'" + USER_ITEM, id, userId) == 1;
    }

    /** Make a pending queue row due now; the single server dispatcher still owns the send. */
    public int dispatchNow(long id, long userId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET next_attempt_at=CURRENT_TIMESTAMP(6), "
                + "last_error=NULL, updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'" + USER_ITEM, id, userId);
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
                + "WHERE id=? AND user_id=? AND state='FAILED'" + USER_ITEM, id, userId);
    }

    public int edit(long id, long userId, String requestJson) {
        return jdbc.update("UPDATE ai_chat_queued_message SET request_json=?, updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'" + USER_ITEM, requestJson, id, userId);
    }

    /** Only queue SENDING may be recovered. Steer SENDING means history was already written. */
    public int recoverStaleSending(Instant before) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='PENDING', next_attempt_at=CURRENT_TIMESTAMP(6), "
                + "attempts=attempts+1, last_error='恢复中断的发送', updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE delivery='queue' AND state='SENDING' AND updated_at<?", Timestamp.from(before));
    }

    // The run binding is server-only queue metadata. Strip it before any queue fallback is
    // deserialized as an AiChatRequest, including after restart, retries and explicit edits.
    private static String bindSteer(String requestJson, String binding, String runId) {
        try {
            return JSON.readValue(requestJson, ObjectNode.class).put(binding, runId).toString();
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("Invalid steer request", invalid);
        }
    }

    private Row map(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String requestJson = rs.getString("request_json");
        String runId = null;
        boolean reportSteer = false;
        if (requestJson.contains(STEER_RUN_ID) || requestJson.contains(REPORT_RUN_ID)) {
            try {
                if (JSON.readTree(requestJson) instanceof ObjectNode request) {
                    var human = request.remove(STEER_RUN_ID);
                    var report = request.remove(REPORT_RUN_ID);
                    reportSteer = report != null;
                    if (human == null && report != null) runId = report.textValue();
                    if (report == null && human != null) runId = human.textValue();
                    requestJson = request.toString();
                }
            } catch (JsonProcessingException invalid) {
                // Malformed rows remain visible for removal but have no steer binding.
            }
        }
        return new Row(rs.getLong("id"), rs.getString("session_id"), rs.getLong("user_id"),
                rs.getString("source_ip"), requestJson, rs.getString("state"),
                rs.getInt("attempts"), toInstant(rs.getTimestamp("next_attempt_at")),
                rs.getString("last_error"), toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")), rs.getString("delivery"), runId, reportSteer);
    }

    private Instant toInstant(Timestamp value) { return value == null ? Instant.EPOCH : value.toInstant(); }

    private String trim(String value) {
        if (value == null) return null;
        return value.length() <= 500 ? value : value.substring(0, 500);
    }
}
