package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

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
    private static final String NO_SUBMISSION = " AND NOT EXISTS (SELECT 1 FROM ai_chat_submission "
            + "WHERE user_id=? AND key_digest=?)";
    private static final String UNCLAIMED = " AND claim_token IS NULL" + NO_SUBMISSION;
    private static final String SENDING = " WHERE id=? AND user_id=? AND session_id=? AND delivery='queue' "
            + "AND state='SENDING' AND COALESCE(claim_token,'')=?";
    private static final String STALE_CUTOFF = "TIMESTAMPADD(SECOND,-600,CURRENT_TIMESTAMP(6))";
    private static final String STALE = " AND updated_at<" + STALE_CUTOFF;
    private static final String UNKNOWN = "发送结果未知，已停止自动重派以避免重复执行";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final AiSessionAccess access;
    private final UserRefreshGenerationRepository generations;

    public AiChatQueueRepository(JdbcTemplate jdbc) { this(jdbc, null); }

    public AiChatQueueRepository(JdbcTemplate jdbc, AiSessionAccess access) {
        this(jdbc, access, new UserRefreshGenerationRepository(jdbc));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiChatQueueRepository(JdbcTemplate jdbc, AiSessionAccess access, UserRefreshGenerationRepository generations) {
        this.jdbc = jdbc;
        this.access = access;
        this.generations = generations;
    }

    long deliveryGeneration(long actor) {
        return generations.read(actor);
    }

    record DeliverySession(String id, long owner, String parentId, boolean archived,
                           String provider, String resourceAgentId, Long workspaceClusterId, boolean generation) {}

    /** Lock and read the same current row, even when the caller already loaded a managed session. */
    Optional<DeliverySession> lockSession(String id) {
        return jdbc.query("""
                SELECT id,user_id,parent_session_id,archived_at,provider,resource_agent_id,workspace_cluster_id,
                       EXISTS(SELECT 1 FROM host_security_script_generation g WHERE g.session_id=s.id) AS generation
                FROM ai_chat_session s WHERE id=? FOR UPDATE
                """, (rs, n) -> new DeliverySession(rs.getString("id"), rs.getLong("user_id"),
                rs.getString("parent_session_id"), rs.getObject("archived_at") != null, rs.getString("provider"),
                rs.getString("resource_agent_id"), rs.getObject("workspace_cluster_id", Long.class), rs.getBoolean("generation")), id)
                .stream().findFirst();
    }

    DeliverySession requireSession(String id) {
        return lockSession(id).orElseThrow(() -> new ChatAdmissionRejection(404, "会话不存在"));
    }

    record Receipt(long actor, long generation, String sessionId, String payload,
                   long itemId, String delivery, Instant createdAt) {}

    Optional<Receipt> receipt(String key) {
        return jdbc.query("""
                SELECT actor_id,session_generation,session_id,request_digest,queue_item_id,delivery,created_epoch_us
                FROM ai_chat_delivery_receipt WHERE key_digest=? FOR UPDATE
                """, (rs, n) -> new Receipt(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                rs.getLong(5), rs.getString(6), Instant.EPOCH.plus(rs.getLong(7), java.time.temporal.ChronoUnit.MICROS)),
                key).stream().findFirst();
    }

    void recordReceipt(String key, long actor, long generation, String payload, AiChatQueueItemVO item) {
        try {
            jdbc.update("""
                    INSERT INTO ai_chat_delivery_receipt(key_digest,actor_id,session_generation,session_id,
                        request_digest,queue_item_id,delivery,created_epoch_us) VALUES(?,?,?,?,?,?,?,?)
                    """, key, actor, generation, item.sessionId(), payload, item.id(), item.delivery(),
                    java.time.temporal.ChronoUnit.MICROS.between(Instant.EPOCH, Instant.parse(item.createdAt())));
        } catch (DuplicateKeyException conflict) {
            // A different session can race this key. Roll back its queue row, too.
            throw AiChatQueueAdmission.conflict();
        }
    }

    boolean investigation(String sessionId) {
        return access != null && access.isInvestigation(sessionId);
    }

    boolean requiresReview(String sessionId) {
        return ChatSessionLinks.read(jdbc, sessionId).incidentRef() != null;
    }

    void requireUserDelivery(String sessionId) {
        if (investigation(sessionId)) throw new ChatAdmissionRejection(409, INVESTIGATION_PROTECTED);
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
        return insertRow(sessionId, userId, sourceIp, requestJson, nextAttemptAt, DELIVERY_QUEUE, DELIVERY_QUEUE);
    }

    long enqueueSteer(String sessionId, long userId, String sourceIp, String requestJson, Instant nextAttemptAt) {
        return insertRow(sessionId, userId, sourceIp, requestJson, nextAttemptAt, DELIVERY_QUEUE, DELIVERY_STEER);
    }

    public long insert(String sessionId, long userId, String sourceIp, String requestJson,
                       Instant nextAttemptAt, String delivery) {
        // Background reports also use this entry point. They may only join their own actor's run.
        if (DELIVERY_STEER.equals(delivery)) {
            var target = activeSteerTarget(sessionId).filter(run -> run.userId() == userId);
            if (target.isPresent()) {
                return insertRow(sessionId, userId, sourceIp, bindSteer(requestJson, REPORT_RUN_ID, target.get().runId()),
                        nextAttemptAt, DELIVERY_STEER, null);
            }
            delivery = DELIVERY_QUEUE;
        }
        return insertRow(sessionId, userId, sourceIp, requestJson, nextAttemptAt, delivery, null);
    }

    long insertSteer(SteerTarget target, String sourceIp, String requestJson, Instant nextAttemptAt) {
        requireUserDelivery(target.sessionId());
        return insertRow(target.sessionId(), target.userId(), sourceIp, bindSteer(requestJson, STEER_RUN_ID, target.runId()),
                nextAttemptAt, DELIVERY_STEER, DELIVERY_STEER);
    }

    private long insertRow(String sessionId, long userId, String sourceIp, String requestJson,
                           Instant nextAttemptAt, String delivery, String offeredAs) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update((org.springframework.jdbc.core.PreparedStatementCreator) connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO ai_chat_queued_message (session_id,user_id,source_ip,request_json,state,"
                            + "attempts,next_attempt_at,delivery,offered_as,send_now) VALUES (?,?,?,?,'PENDING',0,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, sessionId);
            ps.setLong(2, userId);
            ps.setString(3, sourceIp);
            ps.setString(4, requestJson);
            ps.setTimestamp(5, Timestamp.from(nextAttemptAt));
            ps.setString(6, delivery);
            ps.setString(7, offeredAs);
            if (offeredAs == null) ps.setNull(8, java.sql.Types.BOOLEAN);
            else ps.setBoolean(8, false);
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

    Optional<String> reportContext(Row row) {
        return report(row).map(SubagentTerminalNotificationService::renderSyntheticMessage);
    }

    /** Resolve by queue id alone first: a corrupt association must never fall through as human input. */
    Optional<SubagentTerminalNotificationService.Notification> report(Row row) {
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
        return Optional.of(reports.get(0));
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
        return dueAfter(now, 0, limit);
    }

    List<Row> dueAfter(Instant now, long afterId, int limit) {
        return jdbc.query("SELECT * FROM ai_chat_queued_message WHERE delivery='queue' AND state='PENDING' "
                + "AND next_attempt_at<=? AND id>? ORDER BY id LIMIT ?", this::map, Timestamp.from(now), afterId, limit);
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

    /** The token is never part of a row returned by find/list or of the client payload. */
    public record Claim(Row row, String token) {
        boolean server() {
            return token != null && !token.isEmpty() && !"CLIENT".equals(token);
        }

        String binding(String requestDigest, String report) {
            // Bind both the immutable dispatch input and the actual submission digest (which
            // may include one live cancellation). Recovery never needs the decision itself.
            try {
                return AiChatSubmissionService.digest(JSON.writeValueAsBytes(new Object[]{
                        token, row.id(), row.userId(), row.sessionId(), row.sourceIp(), row.requestJson(),
                        row.steerRunId(), row.reportSteer(), report, requestDigest
                }));
            } catch (JsonProcessingException invalid) {
                throw new IllegalStateException("Cannot bind queue claim", invalid);
            }
        }
    }

    /** Session and candidate are locked by the caller. */
    Claim claimQueue(Row row) {
        return claimQueue(row, false);
    }

    Claim claimQueue(Row row, boolean sendNow) {
        String token = UUID.randomUUID().toString();
        if (jdbc.update("UPDATE ai_chat_queued_message SET state='SENDING',claim_token=?,updated_at=CURRENT_TIMESTAMP(6),"
                        + "send_now=CASE WHEN ? THEN TRUE ELSE send_now END "
                        + "WHERE id=? AND user_id=? AND session_id=? AND delivery='queue' AND state='PENDING'" + UNCLAIMED,
                token, sendNow, row.id(), row.userId(), row.sessionId(), row.userId(), AiChatSubmissionService.queueKeyDigest(row.id())) == 1) {
            return new Claim(row, token);
        }
        // A pre-upgrade public key cannot prove dispatch, even with a matching DTO digest.
        jdbc.update("UPDATE ai_chat_queued_message SET state='FAILED',last_error=?,updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE id=? AND user_id=? AND session_id=? AND delivery='queue' AND state='PENDING' "
                        + "AND claim_token IS NULL AND EXISTS (SELECT 1 FROM ai_chat_submission WHERE user_id=? AND key_digest=?)",
                UNKNOWN, row.id(), row.userId(), row.sessionId(), row.userId(), AiChatSubmissionService.queueKeyDigest(row.id()));
        return null;
    }

    /** Verify custody for reservation, admission or release. Only the first two authorize delivery. */
    DeliverySession requireOwner(Claim claim, String report) {
        var row = claim.row();
        var session = requireSession(row.sessionId());
        var current = lockedClaim(claim, false);
        if (!claim.server() || current == null
                || !row.sessionId().equals(current.sessionId()) || !row.requestJson().equals(current.requestJson())
                || !Objects.equals(row.sourceIp(), current.sourceIp()) || !Objects.equals(row.steerRunId(), current.steerRunId())
                || row.reportSteer() != current.reportSteer() || !Objects.equals(reportContext(current).orElse(null), report)) {
            throw new IllegalStateException("Chat queue claim lost");
        }
        return session;
    }

    private Row lockedClaim(Claim claim, boolean stale) {
        var row = claim.row();
        return jdbc.query("SELECT * FROM ai_chat_queued_message" + SENDING + (stale ? STALE : "") + " FOR UPDATE",
                this::map, row.id(), row.userId(), row.sessionId(), claim.token()).stream().findFirst().orElse(null);
    }

    /** Claim a locked steer in the same transaction that writes history. */
    public boolean claimSteer(long id) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='SENDING', updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND delivery='steer' AND state='PENDING'", id) == 1;
    }

    void recordSteer(SteerTarget target, Row row, AiChatMessage message,
                     SubagentTerminalNotificationService.Notification report) {
        if (report != null) {
            ChatInputs.report(jdbc, report, target.runId(), message, ChatInputs.Delivery.STEER);
        } else {
            var origin = new ChatInputs.Origin(ChatInputs.Kind.CHAT, target.userId(), null);
            ChatInputs.queued(jdbc, target.sessionId(), target.userId(), target.runId(), message, row.id(),
                    ChatInputs.Delivery.STEER, origin);
        }
    }

    void recordHistory(SubagentTerminalNotificationService.Notification report, AiChatMessage message) {
        ChatInputs.report(jdbc, report, null, message, ChatInputs.Delivery.HISTORY);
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

    public int deleteSteerSending(long id) {
        return jdbc.update("DELETE FROM ai_chat_queued_message WHERE id=? AND delivery='steer' AND state='SENDING'", id);
    }

    boolean confirmSteerSending(SteerTarget target, ChatSteerService.SteerItem item) {
        boolean human = target != null && !item.report() && item.text() != null && !item.text().isBlank()
                && matchesHumanOffer(target, item);
        if (deleteSteerSending(item.rowId()) != 1) return false;
        if (human) ChatInputs.acknowledgeSteer(jdbc, target, item);
        return true;
    }

    private boolean matchesHumanOffer(SteerTarget target, ChatSteerService.SteerItem item) {
        return Boolean.TRUE.equals(jdbc.query("""
                SELECT session_id,request_json,offered_as FROM ai_chat_queued_message
                WHERE id=? AND user_id=? AND delivery='steer' AND state='SENDING' AND send_now=FALSE
                """ + USER_ITEM + " FOR UPDATE", rs -> {
            if (!rs.next() || !target.sessionId().equals(rs.getString("session_id"))
                    || !DELIVERY_STEER.equals(rs.getString("offered_as"))) return false;
            return matchesHumanSteer(rs.getString("request_json"), target.sessionId(), target.runId(), item.text());
        }, item.rowId(), target.userId()));
    }

    static boolean matchesHumanSteer(String requestJson, String sessionId, String runId, String text) {
        if (requestJson == null || sessionId == null || runId == null || text == null) return false;
        try {
            var request = JSON.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(requestJson);
            return request != null && !request.has(REPORT_RUN_ID) && runId.equals(request.path(STEER_RUN_ID).textValue())
                    && (!request.has("sessionId") || sessionId.equals(request.path("sessionId").textValue()))
                    && (!request.hasNonNull("attachmentIds") || request.path("attachmentIds").isArray()
                            && request.path("attachmentIds").isEmpty())
                    && !request.hasNonNull("incidentRef") && !request.hasNonNull("connectorId")
                    && text.equals(request.path("message").textValue());
        } catch (JsonProcessingException malformed) {
            return false;
        }
    }

    /**
     * The session is locked, but its successor may already have started or even ended.
     * Resolve both server-only bindings in one locking read. Unbound legacy rows belong
     * to startup recovery, never to an arbitrary run's terminal callback.
     */
    void finishSteersLocked(String sessionId, String runId, String sendingError, String pendingError) {
        if (runId == null || runId.isBlank()) return;
        var ids = jdbc.query("""
                SELECT * FROM ai_chat_queued_message
                WHERE session_id=? AND delivery='steer' AND state IN ('PENDING','SENDING')
                ORDER BY id FOR UPDATE
                """, rs -> {
            var bound = new java.util.ArrayList<Long>();
            while (rs.next()) {
                var row = map(rs, bound.size());
                if (runId.equals(row.steerRunId())) bound.add(row.id());
            }
            return bound;
        }, sessionId);
        if (ids.isEmpty()) return;
        var rows = new SteerRows(sessionId, ids);
        rows.failSending(sendingError);
        rows.settlePending(pendingError);
    }

    /** A null id filter is reserved for session-wide protection and restart recovery. */
    private final class SteerRows {
        private final String sessionId;
        private final List<Long> ids;

        SteerRows(String sessionId, List<Long> ids) {
            this.sessionId = sessionId;
            this.ids = ids;
        }

        private int update(String change, String condition, Object... values) {
            String sql = "UPDATE ai_chat_queued_message SET " + change + ", updated_at=CURRENT_TIMESTAMP(6)"
                    + " WHERE session_id=? AND delivery='steer' AND " + condition;
            var args = new java.util.ArrayList<>();
            java.util.Collections.addAll(args, values);
            args.add(sessionId);
            if (ids != null) {
                sql += " AND id IN (" + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")";
                args.addAll(ids);
            }
            return jdbc.update(sql, args.toArray());
        }

        int failSending(String error) {
            return update("state='FAILED', last_error=?", "state='SENDING'", trim(error));
        }

        boolean restrict() {
            if (!investigation(sessionId)) return false;
            update("state='FAILED', last_error=?", "state='PENDING'" + USER_ITEM, INVESTIGATION_PROTECTED);
            return true;
        }

        int requeue() {
            return update("delivery='queue', next_attempt_at=CURRENT_TIMESTAMP(6), last_error=NULL", "state='PENDING'");
        }

        void settlePending(String error) {
            if (!restrict() && error != null) {
                update("delivery='queue', state='FAILED', last_error=?", "state='PENDING'" + USER_ITEM, trim(error));
            }
            // An unclaimed report is not human input. Its outbox row is already DELIVERED,
            // so the inbox is now the only place that can resume delivery after a restart.
            requeue();
        }
    }

    public int failSteerSending(String sessionId, String error) {
        return new SteerRows(sessionId, null).failSending(error);
    }

    /** Returns true for a protected transcript. Only outbox-linked items may remain pending. */
    boolean restrictSteersLocked(String sessionId) {
        return new SteerRows(sessionId, null).restrict();
    }

    void recoverPendingSteers(String sessionId, String error) {
        new SteerRows(sessionId, null).settlePending(error);
    }

    public void deferSteer(long id) {
        jdbc.update("UPDATE ai_chat_queued_message SET delivery='queue', next_attempt_at=CURRENT_TIMESTAMP(6), "
                + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND delivery='steer' AND state='PENDING'", id);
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
        return jdbc.update("UPDATE ai_chat_queued_message SET delivery='steer', send_now=TRUE, request_json=?, updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'" + UNCLAIMED,
                bindSteer(row.requestJson(), STEER_RUN_ID, target.runId()), id, userId, userId,
                AiChatSubmissionService.queueKeyDigest(id));
    }

    public boolean take(long id, long userId) {
        // Legacy acknowledgements carry only the id. Never issue a second client lease on the same id.
        return jdbc.update("UPDATE ai_chat_queued_message SET state='SENDING',claim_token='CLIENT',updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING' AND attempts=0" + USER_ITEM + UNCLAIMED,
                id, userId, userId, AiChatSubmissionService.queueKeyDigest(id)) == 1;
    }

    int completeTaken(long id, long userId) {
        return jdbc.update("DELETE FROM ai_chat_queued_message WHERE id=? AND user_id=? "
                + "AND delivery='queue' AND state='SENDING' AND claim_token='CLIENT'" + USER_ITEM, id, userId);
    }

    int releaseTaken(long id, long userId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='PENDING',claim_token=NULL,attempts=attempts+1,"
                        + "next_attempt_at=TIMESTAMPADD(SECOND,2,CURRENT_TIMESTAMP(6)),last_error='客户端发送未完成，已回到队列',"
                        + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND user_id=? AND delivery='queue' "
                        + "AND state='SENDING' AND claim_token='CLIENT'" + USER_ITEM, id, userId);
    }

    /** Make a pending queue row due now; the single server dispatcher still owns the send. */
    public int dispatchNow(long id, long userId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET next_attempt_at=CURRENT_TIMESTAMP(6), send_now=TRUE, "
                + "last_error=NULL, updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'" + USER_ITEM + UNCLAIMED,
                id, userId, userId, AiChatSubmissionService.queueKeyDigest(id));
    }

    /** Neither a dispatcher lease nor a committed steer can be removed by the client. */
    public int delete(long id, long userId) {
        return jdbc.update("DELETE FROM ai_chat_queued_message WHERE id=? AND user_id=? "
                + "AND state IN ('PENDING','FAILED')" + USER_ITEM, id, userId);
    }

    /** The root lock excludes new claims. Keep delivery receipts and submission keys after deletion. */
    @Transactional(propagation = Propagation.MANDATORY)
    void discardDraftsLocked(String sessionId, long userId) {
        jdbc.update("DELETE FROM ai_chat_queued_message WHERE session_id=? AND user_id=? "
                + "AND state IN ('PENDING','FAILED')" + USER_ITEM, sessionId, userId);
        // An in-flight delivery, another actor's draft or a report must roll back the entire deletion.
        if (!jdbc.queryForList("SELECT id FROM ai_chat_queued_message WHERE session_id=? LIMIT 1 FOR UPDATE",
                Long.class, sessionId).isEmpty()) {
            throw new BusinessException(409, "CHAT_DELIVERY_PENDING", "Session still has an outstanding delivery");
        }
    }

    int complete(Claim claim) {
        if (!claim.server()) return 0;
        var row = claim.row();
        return jdbc.update("DELETE FROM ai_chat_queued_message" + SENDING,
                row.id(), row.userId(), row.sessionId(), claim.token());
    }

    int release(Claim claim, Instant nextAttemptAt, String error) {
        if (!claim.server()) return 0;
        var row = claim.row();
        return jdbc.update("UPDATE ai_chat_queued_message SET state='PENDING',claim_token=NULL,attempts=attempts+1, "
                        + "next_attempt_at=?, last_error=?, updated_at=CURRENT_TIMESTAMP(6)" + SENDING + NO_SUBMISSION,
                Timestamp.from(nextAttemptAt), trim(error), row.id(), row.userId(), row.sessionId(), claim.token(),
                row.userId(), AiChatSubmissionService.queueKeyDigest(row.id()));
    }

    /** Only for rejection before a claim (including protected investigations). */
    public int fail(long id, String error) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='FAILED', last_error=?, "
                + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND delivery='queue' "
                + "AND state='PENDING' AND claim_token IS NULL", trim(error), id);
    }

    int fail(Claim claim, String error) {
        if (!claim.server()) return 0;
        var row = claim.row();
        return jdbc.update("UPDATE ai_chat_queued_message SET state='FAILED',claim_token=NULL,last_error=?, "
                        + "updated_at=CURRENT_TIMESTAMP(6)" + SENDING,
                trim(error), row.id(), row.userId(), row.sessionId(), claim.token());
    }

    /** Unclaimed steers move to queue before failure. A remaining failed steer may already be in history. */
    public int retry(long id, long userId) {
        return jdbc.update("UPDATE ai_chat_queued_message SET state='PENDING', "
                        + "next_attempt_at=CURRENT_TIMESTAMP(6), last_error=NULL, updated_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE id=? AND user_id=? AND delivery='queue' AND state='FAILED'" + USER_ITEM + UNCLAIMED,
                id, userId, userId, AiChatSubmissionService.queueKeyDigest(id));
    }

    public int edit(long id, long userId, String requestJson) {
        return jdbc.update("UPDATE ai_chat_queued_message SET request_json=?, updated_at=CURRENT_TIMESTAMP(6) "
                + "WHERE id=? AND user_id=? AND delivery='queue' AND state='PENDING'" + USER_ITEM + UNCLAIMED,
                requestJson, id, userId, userId, AiChatSubmissionService.queueKeyDigest(id));
    }

    List<Claim> staleSending() {
        return staleSending(null, 20).claims();
    }

    record StaleCursor(Instant cutoff, Instant updatedAt, long id) {}
    record StalePage(List<Claim> claims, StaleCursor next) {}

    /** Freeze the database cutoff per sweep. Only a locked claim can authorize recovery. */
    StalePage staleSending(StaleCursor after, int limit) {
        String range = after == null ? STALE
                : " AND updated_at<? AND (updated_at>? OR (updated_at=? AND id>?))";
        Object[] args = after == null ? new Object[]{limit}
                : new Object[]{Timestamp.from(after.cutoff()), Timestamp.from(after.updatedAt()),
                        Timestamp.from(after.updatedAt()), after.id(), limit};
        return jdbc.query("SELECT q.*," + STALE_CUTOFF + " AS sweep_cutoff FROM ai_chat_queued_message q "
                + "WHERE delivery='queue' AND state='SENDING'" + range + " ORDER BY updated_at,id LIMIT ?", rs -> {
            var claims = new ArrayList<Claim>();
            StaleCursor next = null;
            while (rs.next()) {
                var row = map(rs, claims.size());
                claims.add(new Claim(row, Objects.toString(rs.getString("claim_token"), "")));
                if (claims.size() == limit) {
                    Instant cutoff = after == null ? rs.getTimestamp("sweep_cutoff").toInstant() : after.cutoff();
                    next = new StaleCursor(cutoff, row.updatedAt(), row.id());
                }
            }
            return new StalePage(claims, next);
        }, args);
    }

    private record Submission(String state, String run, String session, String digest, String binding) {}

    /** Caller holds the session lock. A negative lookup is useful only while holding the
     * same queue lock that protects insertion of the independent UNKNOWN reservation. */
    String reconcile(Claim candidate, boolean stale) {
        var row = lockedClaim(candidate, stale);
        if (row == null) return null;
        var claim = new Claim(row, candidate.token());
        var entry = jdbc.query("""
                SELECT state,run_id,session_id,request_digest,queue_binding FROM ai_chat_submission
                WHERE user_id=? AND key_digest=? FOR UPDATE
                """, (rs, n) -> new Submission(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5)), row.userId(), AiChatSubmissionService.queueKeyDigest(row.id()))
                .stream().findFirst().orElse(null);
        if (!claim.server()) {
            // An unmarked pre-upgrade sender could have been a browser using its own key.
            // Never replay automatically or grant another take. A known client lease also
            // keeps its marker, blocking retry even in the absence of a server ledger entry.
            jdbc.update("UPDATE ai_chat_queued_message SET state='FAILED',attempts=attempts+1,last_error=?,updated_at=CURRENT_TIMESTAMP(6)"
                            + SENDING, UNKNOWN, row.id(), row.userId(), row.sessionId(), claim.token());
        } else if (entry == null && stale) {
            release(claim, Instant.now(), "恢复中断的发送");
        } else if (entry != null && "ASSOCIATED".equals(entry.state()) && row.sessionId().equals(entry.session())
                && entry.run() != null && !entry.run().isBlank() && entry.binding() != null
                && matches(claim, entry)) {
            if (complete(claim) == 1) return entry.run();
        } else {
            fail(claim, UNKNOWN);
        }
        return null;
    }

    private boolean matches(Claim claim, Submission submission) {
        try {
            return claim.binding(submission.digest(), reportContext(claim.row()).orElse(null)).equals(submission.binding());
        } catch (BusinessException invalidReport) {
            return false;
        }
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
