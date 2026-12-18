package com.easyshell.server.ai.service.stream;

import com.easyshell.server.ai.service.ChatAskSuspensions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/** JDBC mapping keeps this Flyway-owned table outside Hibernate schema generation. */
@Repository
public class ChatRunRepository {
    private final JdbcTemplate jdbc;

    public ChatRunRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Row(String id, String sessionId, String status, long oldest, long latest,
                      String content, boolean truncated, String events, boolean finished, Long assistantMessageId) {
        Row withMessage(Long messageId) {
            return new Row(id, sessionId, status, oldest, latest, content, truncated, events, finished, messageId);
        }
    }

    public void interruptActive() {
        ChatAskSuspensions.recover(jdbc);
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='INTERRUPTED', finished=TRUE WHERE finished=FALSE");
    }

    void interruptAdmission(String continuationId, String runId) {
        if (continuationId == null) {
            jdbc.update("UPDATE ai_chat_run_snapshot SET status='INTERRUPTED',finished=TRUE "
                    + "WHERE run_id=? AND finished=FALSE", runId);
            return;
        }
        jdbc.update("""
                UPDATE ai_chat_run_snapshot r SET status='INTERRUPTED',finished=TRUE
                WHERE r.run_id=? AND r.finished=FALSE AND EXISTS (
                    SELECT 1 FROM ai_chat_continuation c
                    WHERE c.session_id=r.session_id AND c.successor_run_id=r.run_id AND c.state='RESUMED'
                    AND c.id=?
                )
                """, runId, continuationId);
    }

    Long saveDelegated(Row row, Supplier<Long> writeMessage) {
        if (row.assistantMessageId() != null || !jdbc.queryForList("""
                SELECT id FROM ai_chat_session WHERE id=? AND parent_session_id IS NOT NULL FOR UPDATE
                """, String.class, row.sessionId()).equals(List.of(row.sessionId()))) {
            throw new IllegalStateException("Missing delegated session");
        }
        var existing = query("SELECT * FROM ai_chat_run_snapshot WHERE run_id=? FOR UPDATE", row.id());
        if (existing.size() != 1 || !row.sessionId().equals(existing.get(0).sessionId())) {
            throw new IllegalStateException("Missing delegated run");
        }
        Row current = existing.get(0);
        var bindings = jdbc.query("""
                SELECT assistant_message_id FROM ai_chat_run_attempt
                WHERE run_id=? AND session_id=? FOR UPDATE
                """, (rs, n) -> rs.getObject(1, Long.class), row.id(), row.sessionId());
        if (bindings.size() != 1 || !java.util.Objects.equals(bindings.get(0), current.assistantMessageId())) {
            throw new IllegalStateException("Missing or conflicting delegated attempt");
        }
        if (current.finished()) {
            // The commit reply may have been lost. Never insert another message or audit.
            Long id = current.assistantMessageId();
            if (row.withMessage(id).equals(current)) return id;
            throw new IllegalStateException("Conflicting delegated outcome");
        }
        Long id = writeMessage.get();
        if (current.assistantMessageId() != null && !current.assistantMessageId().equals(id)) {
            throw new IllegalStateException("Delegated message already bound");
        }
        if (id != null && current.assistantMessageId() == null && (id <= 0 || jdbc.update("""
                UPDATE ai_chat_run_attempt SET assistant_message_id=?
                WHERE run_id=? AND session_id=? AND assistant_message_id IS NULL
                  AND EXISTS (SELECT 1 FROM ai_chat_message WHERE id=? AND session_id=? AND role='assistant')
                """, id, row.id(), row.sessionId(), id, row.sessionId()) != 1)) {
            throw new IllegalStateException("Invalid delegated message binding");
        }
        if (id != null) {
            jdbc.update("""
                    UPDATE ai_chat_evidence_ref SET message_id=?,answer_final=?,
                        turn_id=(SELECT turn_id FROM ai_chat_run_attempt WHERE session_id=? AND run_id=?)
                    WHERE session_id=? AND run_id=? AND message_id IS NULL AND kind='TRACE'
                    """, id, "COMPLETED".equals(row.status()), row.sessionId(), row.id(), row.sessionId(), row.id());
        }
        save(row.withMessage(id));
        return id;
    }

    public void save(Row row) {
        int updated = jdbc.update("UPDATE ai_chat_run_snapshot SET status=?, oldest_sequence=?, latest_sequence=?, "
                        + "content=?, content_truncated=?, events_json=?, finished=?, assistant_message_id=? "
                        + "WHERE run_id=? AND session_id=? AND finished=FALSE",
                row.status(), row.oldest(), row.latest(), row.content(), row.truncated(), row.events(),
                row.finished(), row.assistantMessageId(), row.id(), row.sessionId());
        if (updated == 0) {
            // A lost commit acknowledgement may cause an exact retry. Never change a terminal
            // row, including one interrupted by a later process.
            var existing = find(row.id());
            if (!existing.isEmpty()) {
                if (row.finished() && row.equals(existing.get(0))) return;
                throw new IllegalStateException("Chat run is terminal or belongs to a different session");
            }
            insert(row);
        }
    }

    void insert(Row row) {
        jdbc.update("INSERT INTO ai_chat_run_snapshot (run_id, session_id, status, oldest_sequence, latest_sequence, "
                        + "content, content_truncated, events_json, finished, assistant_message_id) VALUES (?,?,?,?,?,?,?,?,?,?)",
                row.id(), row.sessionId(), row.status(), row.oldest(), row.latest(), row.content(),
                row.truncated(), row.events(), row.finished(), row.assistantMessageId());
    }

    public List<Row> find(String id) {
        return query("SELECT * FROM ai_chat_run_snapshot WHERE run_id=?", id);
    }

    public List<Row> latest(String sessionId) {
        // Keep both index probes in one read view and fetch the large payload only for the winner.
        return query("""
                SELECT * FROM ai_chat_run_snapshot WHERE run_order = COALESCE(
                    (SELECT run_order FROM ai_chat_run_snapshot WHERE session_id=? AND finished=FALSE
                     ORDER BY created_at DESC, run_order DESC LIMIT 1),
                    (SELECT run_order FROM ai_chat_run_snapshot WHERE session_id=? AND finished=TRUE
                     ORDER BY created_at DESC, run_order DESC LIMIT 1)
                )
                """, sessionId, sessionId);
    }

    public Set<String> nonIdleSessions(List<String> sessionIds) {
        if (sessionIds.isEmpty()) return Set.of();
        String placeholders = String.join(",", Collections.nCopies(sessionIds.size(), "?"));
        var excluded = new HashSet<String>();
        jdbc.query("""
                SELECT session_id, finished, status FROM (
                    SELECT session_id, finished, status, ROW_NUMBER() OVER (
                        PARTITION BY session_id ORDER BY finished ASC, created_at DESC, run_order DESC
                    ) AS position_in_session
                    FROM ai_chat_run_snapshot WHERE session_id IN (%s)
                ) ranked WHERE position_in_session = 1
                """.formatted(placeholders), (RowCallbackHandler) row -> {
            if (!row.getBoolean("finished") || !"COMPLETED".equals(row.getString("status"))) {
                excluded.add(row.getString("session_id"));
            }
        }, sessionIds.toArray());
        return excluded;
    }

    public List<Row> finalized(String sessionId, List<Long> assistantMessageIds) {
        if (assistantMessageIds == null || assistantMessageIds.isEmpty()) return List.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(assistantMessageIds.size(), "?"));
        List<Object> args = new java.util.ArrayList<>();
        args.add(sessionId);
        args.addAll(assistantMessageIds);
        return query("SELECT * FROM ai_chat_run_snapshot WHERE session_id=? AND finished=TRUE "
                + "AND assistant_message_id IN (" + placeholders + ") ORDER BY run_order", args.toArray());
    }

    private List<Row> query(String sql, Object... args) {
        return jdbc.query(sql, (rs, n) -> new Row(rs.getString("run_id"), rs.getString("session_id"),
                rs.getString("status"), rs.getLong("oldest_sequence"), rs.getLong("latest_sequence"),
                rs.getString("content"), rs.getBoolean("content_truncated"), rs.getString("events_json"),
                rs.getBoolean("finished"), rs.getObject("assistant_message_id", Long.class)), args);
    }
}
