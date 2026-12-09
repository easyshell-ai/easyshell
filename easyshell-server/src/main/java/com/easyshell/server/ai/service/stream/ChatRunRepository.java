package com.easyshell.server.ai.service.stream;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/** JDBC mapping keeps this Flyway-owned table outside Hibernate schema generation. */
@Repository
public class ChatRunRepository {
    private final JdbcTemplate jdbc;

    public ChatRunRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Row(String id, String sessionId, String status, long oldest, long latest,
                      String content, boolean truncated, String events, boolean finished, Long assistantMessageId) {}

    public void interruptActive() {
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='INTERRUPTED', finished=TRUE WHERE finished=FALSE");
    }

    void interruptAdmission(String continuationId, String runId) {
        jdbc.update("""
                UPDATE ai_chat_run_snapshot r SET status='INTERRUPTED',finished=TRUE
                WHERE r.run_id=? AND r.finished=FALSE AND EXISTS (
                    SELECT 1 FROM ai_chat_continuation c
                    WHERE c.session_id=r.session_id AND c.successor_run_id=r.run_id AND c.state='RESUMED'
                    AND c.id=?
                )
                """, runId, continuationId);
    }

    public void save(Row row) {
        int updated = jdbc.update("UPDATE ai_chat_run_snapshot SET status=?, oldest_sequence=?, latest_sequence=?, "
                        + "content=?, content_truncated=?, events_json=?, finished=?, assistant_message_id=? WHERE run_id=? AND finished=FALSE",
                row.status(), row.oldest(), row.latest(), row.content(), row.truncated(), row.events(), row.finished(), row.assistantMessageId(), row.id());
        if (updated == 0) {
            // A terminal row is immutable, including rows interrupted by a later process.
            if (!find(row.id()).isEmpty()) throw new IllegalStateException("Chat run is already terminal");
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
        return query("SELECT * FROM ai_chat_run_snapshot WHERE session_id=? ORDER BY finished ASC, created_at DESC, run_order DESC LIMIT 1", sessionId);
    }

    public List<Row> finalized(String sessionId, List<Long> assistantMessageIds) {
        if (assistantMessageIds == null || assistantMessageIds.isEmpty()) return List.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(assistantMessageIds.size(), "?"));
        List<Object> args = new java.util.ArrayList<>();
        args.add(sessionId);
        args.addAll(assistantMessageIds);
        return jdbc.query("SELECT * FROM ai_chat_run_snapshot WHERE session_id=? AND finished=TRUE "
                + "AND assistant_message_id IN (" + placeholders + ") ORDER BY run_order",
                (rs, n) -> new Row(rs.getString("run_id"), rs.getString("session_id"),
                        rs.getString("status"), rs.getLong("oldest_sequence"), rs.getLong("latest_sequence"),
                        rs.getString("content"), rs.getBoolean("content_truncated"), rs.getString("events_json"),
                        rs.getBoolean("finished"), rs.getObject("assistant_message_id", Long.class)),
                args.toArray());
    }

    private List<Row> query(String sql, String value) {
        return jdbc.query(sql, (rs, n) -> new Row(rs.getString("run_id"), rs.getString("session_id"),
                rs.getString("status"), rs.getLong("oldest_sequence"), rs.getLong("latest_sequence"),
                rs.getString("content"), rs.getBoolean("content_truncated"), rs.getString("events_json"),
                rs.getBoolean("finished"), rs.getObject("assistant_message_id", Long.class)), value);
    }
}
