package com.easyshell.server.ai.orchestrator;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/** Resolve an original answer and one invocation in the same database read view. */
@Component
final class RequestAttemptStore {
    private final JdbcTemplate jdbc;

    RequestAttemptStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    record Row(String sessionId, long messageId, String runId, String turnId, int attemptNo, int iteration,
               int retry, String invocationId, String provider, String model, boolean received, String outcome,
               Long inputTokens, Long outputTokens, String snapshotJson, String snapshotSha256, int total, Long revision) {}

    // A second binding disqualifies the answer even if it lacks a turn, actor or evidence.
    // A suspended attempt keeps its own answer when the turn moves to another run.
    private static final String ORIGINAL = """
            WHERE s.id=? AND m.id=? AND t.user_id=? AND m.role='assistant' AND s.parent_session_id IS NULL
              AND m.tool_call_id IS NULL AND m.tool_name IS NULL
              AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt b WHERE b.session_id=s.id
                              AND b.assistant_message_id=m.id AND b.run_id<>a.run_id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot b WHERE b.session_id=s.id
                              AND b.assistant_message_id=m.id AND b.run_id<>a.run_id)
              AND (r.run_id IS NULL OR (r.session_id=s.id AND r.assistant_message_id=m.id))
              AND ((c.session_id IS NULL AND NOT EXISTS (
                     SELECT 1 FROM ai_chat_context_revision x WHERE x.session_id=s.id))
                   OR (v.session_id=s.id AND h.source_session_id=s.id))
              AND NOT EXISTS (SELECT 1 FROM ai_chat_draft_receipt d WHERE d.run_id=a.run_id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_draft_event d WHERE d.run_id=a.run_id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_input i WHERE i.run_id=a.run_id
                              AND (i.input_kind IN ('DELEGATION','DRAFT_RECEIPT')
                                   OR i.execution_user_id<>t.user_id OR NOT (%s AND %s)))
            """.formatted(exact("i.session_id", "s.id", 256), exact("i.run_id", "a.run_id", 256));

    // Keep the indexed equalities. Also exclude collation aliases from the count and offset,
    // including aliases on rows other than the selected one. Only the winner loads MEDIUMTEXT.
    private static String exact(String left, String right, int bytes) {
        return "OCTET_LENGTH(%1$s)=OCTET_LENGTH(%2$s) AND CAST(%1$s AS BINARY(%3$s))=CAST(%2$s AS BINARY(%3$s))"
                .formatted(left, right, bytes);
    }

    private static final String QUERY = """
            SELECT p.*,%s AS snapshot_json,e.snapshot_sha256,e.response_received,
                   u.provider,u.model,u.outcome,u.input_tokens,u.output_tokens
            FROM (
                SELECT s.id,m.session_id AS message_session,m.role,a.session_id AS attempt_session,
                       a.run_id,a.turn_id,a.attempt_no,t.id AS turn_key,t.session_id AS turn_session,
                       r.run_id AS saved_run,r.session_id AS saved_session,c.session_id AS context_session,
                       v.session_id AS revision_session,c.revision,h.session_id AS entry_session,h.source_session_id,
                       q.session_id AS request_session,q.run_id AS request_run,q.turn_id AS request_turn,
                       q.invocation_id,q.iteration_no,q.retry_no,
                       usage_row.session_id AS usage_session,usage_row.invocation_id AS usage_id,
                       COUNT(*) OVER () AS total,
                       COUNT(*) OVER (PARTITION BY q.iteration_no,q.retry_no) AS position_count
            FROM ai_chat_message m
            JOIN ai_chat_session s ON s.id=m.session_id
            JOIN ai_chat_run_attempt a ON a.session_id=s.id AND a.assistant_message_id=m.id
            JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=s.id
            JOIN ai_chat_request_evidence q ON q.session_id=s.id AND q.turn_id=t.id AND q.attempt_no=a.attempt_no
                AND q.run_id=a.run_id AND q.actor_id=t.user_id
            JOIN ai_chat_actual_usage usage_row ON usage_row.invocation_id=q.invocation_id AND usage_row.session_id=s.id
            LEFT JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id
            LEFT JOIN ai_chat_context_state c ON c.session_id=s.id
            LEFT JOIN ai_chat_context_revision v ON v.session_id=c.session_id AND v.revision=c.revision
            LEFT JOIN ai_chat_context_entry h ON h.session_id=c.session_id AND h.revision=c.revision
                AND h.source_message_id=m.id
            %s
                AND %s AND %s AND %s
                AND %s AND %s
                ORDER BY q.iteration_no,q.retry_no LIMIT 1 OFFSET ?
            ) p
            JOIN ai_chat_request_evidence e ON e.invocation_id=p.invocation_id
            JOIN ai_chat_actual_usage u ON u.invocation_id=p.invocation_id
            WHERE p.position_count=1
            """.formatted("%s", ORIGINAL, exact("q.session_id", "s.id", 256), exact("q.turn_id", "t.id", 256),
                exact("q.run_id", "a.run_id", 256), exact("usage_row.session_id", "s.id", 256),
                exact("usage_row.invocation_id", "q.invocation_id", 512));
    private static final String READ = QUERY.formatted("e.snapshot_json");
    private static final String RECHECK = QUERY.formatted("NULL");

    Optional<Row> read(String session, long actor, long messageId, int step) {
        return query(READ, session, actor, messageId, step);
    }

    /** The same session lock serializes context changes and deletion. Do not reread the immutable body. */
    void requireCurrent(Row row, long actor, int step) {
        var session = row.sessionId();
        if (!jdbc.queryForList("SELECT id FROM ai_chat_session WHERE id=? FOR UPDATE", String.class, session)
                .equals(java.util.List.of(session))) throw RequestEvidence.invalid();
        var current = query(RECHECK, session, actor, row.messageId(), step).orElseThrow(RequestEvidence::invalid);
        if (!current.invocationId().equals(row.invocationId()) || !current.runId().equals(row.runId())
                || !current.turnId().equals(row.turnId()) || current.attemptNo() != row.attemptNo()
                || !current.snapshotSha256().equals(row.snapshotSha256()) || current.total() != row.total()
                || !java.util.Objects.equals(current.revision(), row.revision())) throw RequestEvidence.invalid();
    }

    private Optional<Row> query(String query, String session, long actor, long messageId, int step) {
        if (session == null || session.isBlank() || session.length() > 64 || actor <= 0 || messageId <= 0 || step < 0)
            return Optional.empty();
        return jdbc.query(query, rs -> {
            if (!rs.next() || !original(rs, session)) return Optional.empty();
            String run = rs.getString("run_id");
            String turn = rs.getString("turn_id");
            String invocation = rs.getString("invocation_id");
            if (run.isBlank() || turn.isBlank() || invocation.isBlank()
                    || !turn.equals(rs.getString("turn_key")) || !turn.equals(rs.getString("request_turn"))
                    || !run.equals(rs.getString("request_run")) || !invocation.equals(rs.getString("usage_id"))
                    || rs.getString("saved_run") != null && (!run.equals(rs.getString("saved_run"))
                        || !session.equals(rs.getString("saved_session")))) return Optional.empty();
            return Optional.of(new Row(session, messageId, run, turn, rs.getInt("attempt_no"),
                    rs.getInt("iteration_no"), rs.getInt("retry_no"), invocation, rs.getString("provider"),
                    rs.getString("model"), rs.getBoolean("response_received"), rs.getString("outcome"),
                    rs.getObject("input_tokens", Long.class), rs.getObject("output_tokens", Long.class),
                    rs.getString("snapshot_json"), rs.getString("snapshot_sha256"), rs.getInt("total"),
                    rs.getObject("revision", Long.class)));
        }, session, messageId, actor, step);
    }

    private static boolean original(ResultSet rs, String session) throws SQLException {
        return "assistant".equals(rs.getString("role")) && session.equals(rs.getString("id"))
                && session.equals(rs.getString("message_session")) && session.equals(rs.getString("attempt_session"))
                && session.equals(rs.getString("turn_session")) && session.equals(rs.getString("request_session"))
                && session.equals(rs.getString("usage_session"))
                && (rs.getString("context_session") == null || session.equals(rs.getString("context_session"))
                    && session.equals(rs.getString("revision_session")) && session.equals(rs.getString("entry_session"))
                    && session.equals(rs.getString("source_session_id")));
    }
}
