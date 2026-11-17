package com.easyshell.server.ai.context;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** All writes join the caller's session-row transaction. Revisions and entries are append-only. */
@Repository
public class AiMessageContextRepository {
    private final JdbcTemplate jdbc;
    public AiMessageContextRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record State(String sessionId, long revision, Long restoreRevision, String branchSourceSessionId,
                        Long branchFromMessageId, String branchBoundary) { }
    public record Entry(String sourceSessionId, long sourceMessageId) { }
    public record ForkKey(String requestDigest, String resultSessionId) { }

    public Optional<State> state(String sessionId) {
        return jdbc.query("SELECT * FROM ai_chat_context_state WHERE session_id=?", (rs, n) ->
                new State(rs.getString("session_id"), rs.getLong("revision"),
                        rs.getObject("restore_revision", Long.class), rs.getString("branch_source_session_id"),
                        rs.getObject("branch_from_message_id", Long.class), rs.getString("branch_boundary")),
                sessionId).stream().findFirst();
    }

    public void initialize(State state, List<Entry> entries, long actor, String operation) {
        jdbc.update("INSERT INTO ai_chat_context_state(session_id,revision,restore_revision,branch_source_session_id,"
                        + "branch_from_message_id,branch_boundary) VALUES (?,?,?,?,?,?)", state.sessionId(),
                state.revision(), state.restoreRevision(), state.branchSourceSessionId(), state.branchFromMessageId(),
                state.branchBoundary());
        snapshot(state.sessionId(), state.revision(), entries, actor, operation);
    }

    public List<Entry> entries(String sessionId, long revision) {
        return jdbc.query("SELECT source_session_id,source_message_id FROM ai_chat_context_entry "
                        + "WHERE session_id=? AND revision=? ORDER BY ordinal", (rs, n) ->
                        new Entry(rs.getString(1), rs.getLong(2)), sessionId, revision);
    }

    public State advance(State current, List<Entry> entries, Long restore, long actor, String operation) {
        long next = Math.incrementExact(current.revision());
        snapshot(current.sessionId(), next, entries, actor, operation);
        if (jdbc.update("UPDATE ai_chat_context_state SET revision=?,restore_revision=? WHERE session_id=? AND revision=?",
                next, restore, current.sessionId(), current.revision()) != 1) {
            throw new IllegalStateException("Chat context changed without session lock");
        }
        return new State(current.sessionId(), next, restore, current.branchSourceSessionId(),
                current.branchFromMessageId(), current.branchBoundary());
    }

    private void snapshot(String sessionId, long revision, List<Entry> entries, long actor, String operation) {
        jdbc.update("INSERT INTO ai_chat_context_revision(session_id,revision,operation,created_by) VALUES (?,?,?,?)",
                sessionId, revision, operation, actor);
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            jdbc.update("INSERT INTO ai_chat_context_entry(session_id,revision,ordinal,source_session_id,source_message_id) "
                    + "VALUES (?,?,?,?,?)", sessionId, revision, i, entry.sourceSessionId(), entry.sourceMessageId());
        }
    }

    public boolean hasUnfinishedRun(String sessionId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_snapshot WHERE session_id=? AND finished=FALSE",
                Long.class, sessionId);
        return count != null && count > 0;
    }

    public boolean hasRetainedHistory(String sessionId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_context_entry WHERE source_session_id=? AND session_id<>?",
                Long.class, sessionId, sessionId);
        return count != null && count > 0;
    }

    public void deleteContext(String sessionId) {
        jdbc.update("DELETE FROM ai_chat_context_entry WHERE session_id=?", sessionId);
        jdbc.update("DELETE FROM ai_chat_context_revision WHERE session_id=?", sessionId);
        jdbc.update("DELETE FROM ai_chat_context_fork_key WHERE result_session_id=?", sessionId);
        jdbc.update("DELETE FROM ai_chat_context_state WHERE session_id=?", sessionId);
    }

    /** Full-history summarizers cannot safely publish a result for a changed or inherited context. */
    public boolean hasChangedHistory(String sessionId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_context_revision WHERE session_id=? "
                + "AND operation IN ('REVERT','RESTORE','FORK')", Long.class, sessionId);
        return count != null && count > 0;
    }

    public Optional<ForkKey> forkKey(long actor, String keyDigest) {
        return jdbc.query("SELECT request_digest,result_session_id FROM ai_chat_context_fork_key "
                + "WHERE actor_user_id=? AND key_digest=?", (rs, n) -> new ForkKey(rs.getString(1), rs.getString(2)),
                actor, keyDigest).stream().findFirst();
    }

    public void saveForkKey(long actor, String key, String requestDigest, String resultId) {
        jdbc.update("INSERT INTO ai_chat_context_fork_key(actor_user_id,key_digest,request_digest,result_session_id) "
                + "VALUES (?,?,?,?)", actor, key, requestDigest, resultId);
    }
}
