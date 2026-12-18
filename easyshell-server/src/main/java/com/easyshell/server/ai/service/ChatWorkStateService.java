package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.IntSupplier;

/** Per-user work lifecycle and read watermark; never conflates user Done with run terminal state. */
@Service
public class ChatWorkStateService {
    static final int MAX_DESCENDANT_SESSIONS = 1000;
    // MAX(id) is sampled before the write transaction. Compare against the locked row
    // on both update paths so an older (even empty) sample never marks messages unread.
    private static final String MARK_READ = """
            viewed_at=CASE WHEN viewed_at > NOW(6) THEN viewed_at ELSE NOW(6) END,
            last_viewed_message_id=CASE
                WHEN last_viewed_message_id IS NULL OR last_viewed_message_id < ? THEN ?
                ELSE last_viewed_message_id END,
            updated_at=NOW(6) WHERE user_id=? AND session_id=?
            """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final TransactionTemplate read;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatNotificationService notifications;

    public ChatWorkStateService(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.read = new TransactionTemplate(transactions);
        this.read.setReadOnly(true);
        this.read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public record WorkView(String sessionId, String state, String startedAt, String doneAt, String viewedAt,
                           int unreadCount, int failedRunCount, int aggregateUnreadCount,
                           int aggregateFailedRunCount, int activeDescendantCount,
                           Long startedAtEpochMs) {}
    private record StateRow(String sessionId, String state, LocalDateTime startedAt, LocalDateTime doneAt,
                            LocalDateTime viewedAt) {}

    /** A real user submission reopens the work item and marks the submitted user message read. */
    public void touchUserMessage(String sessionId, Long userId) {
        reopen(sessionId, userId);
    }

    /** Opening a session marks it read but does not put it into user work. */
    public void view(String sessionId, Long userId) {
        Long watermark = maxMessageId(sessionId);
        write(sessionId, userId,
                () -> jdbc.update("UPDATE ai_chat_work_state SET " + MARK_READ,
                        watermark, watermark, userId, sessionId),
                () -> jdbc.update("INSERT INTO ai_chat_work_state(user_id,session_id,state,viewed_at,"
                                + "last_viewed_message_id,updated_at) VALUES(?,?,'IDLE',NOW(6),?,NOW(6))",
                        userId, sessionId, watermark));
    }

    public void done(String sessionId, Long userId) {
        LocalDateTime now = LocalDateTime.now();
        Long watermark = maxMessageId(sessionId);
        write(sessionId, userId,
                () -> jdbc.update("UPDATE ai_chat_work_state SET state='DONE', done_at=?, " + MARK_READ,
                        now, watermark, watermark, userId, sessionId),
                () -> jdbc.update("INSERT INTO ai_chat_work_state(user_id,session_id,state,done_at,viewed_at,"
                                + "last_viewed_message_id,updated_at) VALUES(?,?,'DONE',?,NOW(6),?,NOW(6))",
                        userId, sessionId, now, watermark));
    }

    public void reopen(String sessionId, Long userId) {
        LocalDateTime now = LocalDateTime.now();
        Long watermark = maxMessageId(sessionId);
        write(sessionId, userId,
                () -> jdbc.update("UPDATE ai_chat_work_state SET state='IN_WORK', "
                                + "started_at=COALESCE(started_at,?), done_at=NULL, " + MARK_READ,
                        now, watermark, watermark, userId, sessionId),
                () -> jdbc.update("INSERT INTO ai_chat_work_state(user_id,session_id,state,started_at,viewed_at,"
                                + "last_viewed_message_id,updated_at) VALUES(?,?,'IN_WORK',?,NOW(6),?,NOW(6))",
                        userId, sessionId, now, watermark));
    }

    private void write(String sessionId, Long userId, IntSupplier update, Runnable insert) {
        transaction.executeWithoutResult(status -> {
            if (update.getAsInt() == 0) {
                try {
                    insert.run();
                } catch (DuplicateKeyException race) {
                    update.getAsInt();
                }
            }
        });
        if (notifications != null) notifications.markSessionRead(userId, sessionId);
    }

    public List<WorkView> list(Long userId) {
        // A concurrent VIEW must not mix old timestamps with counts at the new watermark.
        return read.execute(status -> readList(userId));
    }

    private List<WorkView> readList(Long userId) {
        Map<String, String> parents = new LinkedHashMap<>();
        Map<String, StateRow> states = new LinkedHashMap<>();
        // Lite history includes shared and archived sessions. Only the descendant links
        // are creator-scoped; starting from existing sessions hides truly orphaned states.
        jdbc.query("""
                SELECT s.id, CASE WHEN s.user_id=? THEN s.parent_session_id END AS parent_id,
                       w.state, w.started_at, w.done_at, w.viewed_at, w.updated_at
                FROM ai_chat_work_state w
                JOIN ai_chat_session s ON s.id=w.session_id
                WHERE w.user_id=?
                UNION ALL
                SELECT s.id, s.parent_session_id, NULL, NULL, NULL, NULL, NULL
                FROM ai_chat_session s
                WHERE s.user_id=? AND s.parent_session_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_work_state w WHERE w.user_id=? AND w.session_id=s.id)
                ORDER BY updated_at DESC, id
                """, rs -> {
            String id = rs.getString("id");
            parents.put(id, rs.getString("parent_id"));
            String state = rs.getString("state");
            if (state != null) {
                states.put(id, new StateRow(id, state, rs.getObject("started_at", LocalDateTime.class),
                        rs.getObject("done_at", LocalDateTime.class), rs.getObject("viewed_at", LocalDateTime.class)));
            }
        }, userId, userId, userId, userId);
        if (states.isEmpty()) return List.of();

        var counts = new ChatWorkCounts(jdbc, userId, parents, states.keySet());
        List<WorkView> result = new ArrayList<>(states.size());
        for (StateRow row : states.values()) {
            var own = counts.own(row.sessionId());
            var total = counts.total(row.sessionId());
            result.add(new WorkView(row.sessionId(), row.state(), text(row.startedAt()), text(row.doneAt()),
                    text(row.viewedAt()), own.unread(), own.failed(), total.unread(), total.failed(),
                    total.active() - own.active(), epoch(row.startedAt())));
        }
        return result;
    }

    private Long maxMessageId(String sessionId) {
        return jdbc.query("SELECT MAX(id) FROM ai_chat_message WHERE session_id=?",
                rs -> rs.next() ? (Long) rs.getObject(1) : null, sessionId);
    }

    private static String text(LocalDateTime value) { return StorageTime.iso(value); }
    private static Long epoch(LocalDateTime value) {
        return value == null ? null : StorageTime.instant(value).toEpochMilli();
    }
}
