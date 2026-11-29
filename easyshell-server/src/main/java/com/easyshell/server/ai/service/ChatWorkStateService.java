package com.easyshell.server.ai.service;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;

/** Per-user work lifecycle and read watermark; never conflates user Done with run terminal state. */
@Service
public class ChatWorkStateService {
    static final int MAX_DESCENDANT_SESSIONS = 1000;
    // App display clock for started/done; unread uses stable message IDs, not timestamps.
    private static final ZoneId APP_ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatNotificationService notifications;

    public ChatWorkStateService(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record WorkView(String sessionId, String state, String startedAt, String doneAt, String viewedAt,
                           int unreadCount, int failedRunCount, int aggregateUnreadCount,
                           int aggregateFailedRunCount, int activeDescendantCount,
                           Long startedAtEpochMs) {}
    private record Session(String id, String parentId) {}
    private record StateRow(String sessionId, String state, LocalDateTime startedAt, LocalDateTime doneAt,
                            LocalDateTime viewedAt, Long lastViewedMessageId) {}

    /** A real user submission reopens the work item and marks the submitted user message read. */
    public void touchUserMessage(String sessionId, Long userId) {
        LocalDateTime now = LocalDateTime.now(APP_ZONE);
        Long watermark = maxMessageId(sessionId);
        transaction.executeWithoutResult(status -> {
            int updated = jdbc.update("UPDATE ai_chat_work_state SET state='IN_WORK', "
                            + "started_at=COALESCE(started_at,?), done_at=NULL, viewed_at=NOW(6), "
                            + "last_viewed_message_id=?, updated_at=NOW(6) WHERE user_id=? AND session_id=?",
                    now, watermark, userId, sessionId);
            if (updated == 0) {
                try {
                    jdbc.update("INSERT INTO ai_chat_work_state(user_id,session_id,state,started_at,viewed_at,"
                                    + "last_viewed_message_id,updated_at) VALUES(?,?,'IN_WORK',?,NOW(6),?,NOW(6))",
                            userId, sessionId, now, watermark);
                } catch (DuplicateKeyException race) {
                    jdbc.update("UPDATE ai_chat_work_state SET state='IN_WORK', started_at=COALESCE(started_at,?), "
                                    + "done_at=NULL, viewed_at=NOW(6), last_viewed_message_id=?, updated_at=NOW(6) "
                                    + "WHERE user_id=? AND session_id=?",
                            now, watermark, userId, sessionId);
                }
            }
        });
        if (notifications != null) notifications.markSessionRead(userId, sessionId);
    }

    /** Opening a session marks it read but does not put it into user work. */
    public void view(String sessionId, Long userId) {
        Long watermark = maxMessageId(sessionId);
        transaction.executeWithoutResult(status -> {
            int updated = jdbc.update("UPDATE ai_chat_work_state SET viewed_at=NOW(6), "
                    + "last_viewed_message_id=?, updated_at=NOW(6) WHERE user_id=? AND session_id=?",
                    watermark, userId, sessionId);
            if (updated == 0) {
                try {
                    jdbc.update("INSERT INTO ai_chat_work_state(user_id,session_id,state,viewed_at,"
                                    + "last_viewed_message_id,updated_at) VALUES(?,?,'IDLE',NOW(6),?,NOW(6))",
                            userId, sessionId, watermark);
                } catch (DuplicateKeyException race) {
                    jdbc.update("UPDATE ai_chat_work_state SET viewed_at=NOW(6), last_viewed_message_id=?, "
                            + "updated_at=NOW(6) WHERE user_id=? AND session_id=?", watermark, userId, sessionId);
                }
            }
        });
        if (notifications != null) notifications.markSessionRead(userId, sessionId);
    }

    public void done(String sessionId, Long userId) {
        LocalDateTime now = LocalDateTime.now(APP_ZONE);
        Long watermark = maxMessageId(sessionId);
        transaction.executeWithoutResult(status -> {
            int updated = jdbc.update("UPDATE ai_chat_work_state SET state='DONE', done_at=?, "
                            + "viewed_at=NOW(6), last_viewed_message_id=?, updated_at=NOW(6) "
                            + "WHERE user_id=? AND session_id=?", now, watermark, userId, sessionId);
            if (updated == 0) {
                try {
                    jdbc.update("INSERT INTO ai_chat_work_state(user_id,session_id,state,done_at,viewed_at,"
                                    + "last_viewed_message_id,updated_at) VALUES(?,?,'DONE',?,NOW(6),?,NOW(6))",
                            userId, sessionId, now, watermark);
                } catch (DuplicateKeyException race) {
                    jdbc.update("UPDATE ai_chat_work_state SET state='DONE', done_at=?, viewed_at=NOW(6), "
                                    + "last_viewed_message_id=?, updated_at=NOW(6) WHERE user_id=? AND session_id=?",
                            now, watermark, userId, sessionId);
                }
            }
        });
        if (notifications != null) notifications.markSessionRead(userId, sessionId);
    }

    public void reopen(String sessionId, Long userId) {
        LocalDateTime now = LocalDateTime.now(APP_ZONE);
        Long watermark = maxMessageId(sessionId);
        transaction.executeWithoutResult(status -> {
            int updated = jdbc.update("UPDATE ai_chat_work_state SET state='IN_WORK', "
                            + "started_at=COALESCE(started_at,?), done_at=NULL, viewed_at=NOW(6), "
                            + "last_viewed_message_id=?, updated_at=NOW(6) WHERE user_id=? AND session_id=?",
                    now, watermark, userId, sessionId);
            if (updated == 0) {
                try {
                    jdbc.update("INSERT INTO ai_chat_work_state(user_id,session_id,state,started_at,viewed_at,"
                                    + "last_viewed_message_id,updated_at) VALUES(?,?,'IN_WORK',?,NOW(6),?,NOW(6))",
                            userId, sessionId, now, watermark);
                } catch (DuplicateKeyException race) {
                    jdbc.update("UPDATE ai_chat_work_state SET state='IN_WORK', started_at=COALESCE(started_at,?), "
                                    + "done_at=NULL, viewed_at=NOW(6), last_viewed_message_id=?, updated_at=NOW(6) "
                                    + "WHERE user_id=? AND session_id=?",
                            now, watermark, userId, sessionId);
                }
            }
        });
        if (notifications != null) notifications.markSessionRead(userId, sessionId);
    }

    public List<WorkView> list(Long userId) {
        List<Session> sessions = jdbc.query("SELECT id,parent_session_id FROM ai_chat_session",
                (rs, n) -> new Session(rs.getString(1), rs.getString(2)));
        Map<String, List<String>> children = new HashMap<>();
        for (Session session : sessions) {
            if (session.parentId() != null) children.computeIfAbsent(session.parentId(), ignored -> new ArrayList<>()).add(session.id());
        }
        Map<String, StateRow> states = new LinkedHashMap<>();
        jdbc.query("SELECT session_id,state,started_at,done_at,viewed_at,last_viewed_message_id "
                        + "FROM ai_chat_work_state WHERE user_id=? ORDER BY updated_at DESC",
                (rs, n) -> new StateRow(rs.getString(1), rs.getString(2),
                        local(rs.getTimestamp(3)), local(rs.getTimestamp(4)), local(rs.getTimestamp(5)),
                        (Long) rs.getObject(6)),
                userId).forEach(row -> states.put(row.sessionId(), row));
        List<WorkView> result = new ArrayList<>();
        for (StateRow row : states.values()) {
            int unread = unread(row.sessionId(), row.lastViewedMessageId());
            int failed = failed(row.sessionId(), row.viewedAt());
            int aggUnread = unread, aggFailed = failed;
            int activeDescendants = 0;
            Set<String> seen = new HashSet<>();
            ArrayDeque<String> queue = new ArrayDeque<>(children.getOrDefault(row.sessionId(), List.of()));
            List<String> descendants = new ArrayList<>();
            while (!queue.isEmpty() && descendants.size() < MAX_DESCENDANT_SESSIONS) {
                String id = queue.removeFirst();
                if (!seen.add(id)) continue;
                Session session = sessions.stream().filter(item -> item.id().equals(id)).findFirst().orElse(null);
                if (session == null) continue;
                descendants.add(id);
                StateRow child = states.get(id);
                Long watermark = child == null ? row.lastViewedMessageId() : child.lastViewedMessageId();
                LocalDateTime viewed = child == null ? row.viewedAt() : child.viewedAt();
                aggUnread += unread(id, watermark);
                aggFailed += failed(id, viewed);
                queue.addAll(children.getOrDefault(id, List.of()));
            }
            if (!descendants.isEmpty()) {
                String placeholders = String.join(",", Collections.nCopies(descendants.size(), "?"));
                Integer active = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_snapshot WHERE session_id IN ("
                        + placeholders + ") AND finished=FALSE", Integer.class, descendants.toArray());
                activeDescendants = active == null ? 0 : active;
            }
            result.add(new WorkView(row.sessionId(), row.state(), text(row.startedAt()), text(row.doneAt()),
                    text(row.viewedAt()), unread, failed, aggUnread, aggFailed, activeDescendants,
                    epoch(row.startedAt())));
        }
        return result;
    }

    private int unread(String sessionId, Long watermark) {
        long after = watermark == null ? 0L : watermark;
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message WHERE session_id=? "
                + "AND id>? AND role IN ('user','assistant')", Integer.class, sessionId, after);
        return count == null ? 0 : count;
    }

    private int failed(String sessionId, LocalDateTime viewedAt) {
        if (viewedAt == null) return 0;
        // Run snapshots use the database (UTC) clock; viewed_at is written by NOW(6).
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_snapshot WHERE session_id=? "
                        + "AND finished=TRUE AND status IN ('FAILED','INTERRUPTED') AND created_at>?",
                Integer.class, sessionId, Timestamp.valueOf(viewedAt));
        return count == null ? 0 : count;
    }

    private Long maxMessageId(String sessionId) {
        return jdbc.query("SELECT MAX(id) FROM ai_chat_message WHERE session_id=?",
                rs -> rs.next() ? (Long) rs.getObject(1) : null, sessionId);
    }

    private static LocalDateTime local(Timestamp value) { return value == null ? null : value.toLocalDateTime(); }
    private static String text(LocalDateTime value) { return value == null ? null : value.toString(); }
    private static Long epoch(LocalDateTime value) {
        return value == null ? null : value.atZone(APP_ZONE).toInstant().toEpochMilli();
    }
}
