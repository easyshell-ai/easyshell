package com.easyshell.server.ai.context;

import com.easyshell.server.ai.config.PromptSettings;
import com.easyshell.server.ai.model.vo.AiChatMessageVO.TaskOrigin;
import com.easyshell.server.ai.ops.ConfigurationTask;
import com.easyshell.server.ai.ops.OpsStartOrigin;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    record Launch(TaskOrigin origin, long plan, long version, OpsStartOrigin start) {
        String content(String stored) {
            return start == null ? "" : ConfigurationTask.displayObjective(stored, plan, version, start);
        }
    }

    List<ChatHistoryWindow.Row> window(String session, Long revision, Long excludeRevision, Long beforeId, int limit) {
        return new ChatHistoryWindow(jdbc).entries(session, revision, excludeRevision, beforeId, limit);
    }

    boolean containsAssistant(String session, Long revision, long assistantId) {
        return new ChatHistoryWindow(jdbc).containsAssistant(session, revision, assistantId);
    }

    /** Prove a contiguous append-only suffix; older readers refresh rather than scanning unbounded revisions. */
    Long appendBaseRevision(State state) {
        long end = state.revision();
        if (end == 0) return 0L;
        long floor = Math.max(0, end - 256);
        return jdbc.queryForObject("""
                SELECT COUNT(*), MAX(CASE WHEN operation<>'APPEND' THEN revision END)
                  FROM ai_chat_context_revision WHERE session_id=? AND revision>? AND revision<=?
                """, (rs, row) -> {
            if (rs.getLong(1) != end - floor) return end;
            return Math.max(floor, rs.getLong(2));
        }, state.sessionId(), floor, end);
    }

    /** Only a unique answer binding and a received response establish the model. Never read prompt bodies. */
    Map<Long, String> actualModels(String session, List<Long> ids) {
        var models = new HashMap<Long, String>();
        for (int offset = 0; offset < ids.size(); offset += 500) {
            var batch = ids.subList(offset, Math.min(offset + 500, ids.size()));
            var sql = """
                    SELECT a.assistant_message_id,a.session_id,a.run_id,a.turn_id,t.id AS turn_key,
                           t.session_id AS turn_session,e.session_id AS request_session,e.run_id AS request_run,
                           e.turn_id AS request_turn,e.invocation_id,u.invocation_id AS usage_id,
                           u.session_id AS usage_session,u.model
                      FROM (
                          SELECT assistant_message_id,session_id,run_id,turn_id,attempt_no,
                                 COUNT(*) OVER (PARTITION BY assistant_message_id) AS bindings
                            FROM ai_chat_run_attempt
                           WHERE session_id=? AND assistant_message_id IN (%s)
                      ) a
                      JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=a.session_id
                      JOIN ai_chat_request_evidence e ON e.session_id=a.session_id AND e.turn_id=a.turn_id
                           AND e.attempt_no=a.attempt_no AND e.run_id=a.run_id AND e.actor_id=t.user_id
                      JOIN ai_chat_actual_usage u ON u.invocation_id=e.invocation_id AND u.session_id=e.session_id
                     WHERE a.bindings=1 AND e.response_received=TRUE AND u.outcome IN ('RUNNING','UNKNOWN','REPORTED')
                       AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot r WHERE r.session_id=a.session_id
                           AND r.assistant_message_id=a.assistant_message_id AND r.run_id<>a.run_id)
                    """.formatted(String.join(",", Collections.nCopies(batch.size(), "?")));
            var args = new ArrayList<Object>(batch.size() + 1);
            args.add(session);
            args.addAll(batch);
            jdbc.query(sql, rs -> {
                // Database collations can accept case and accent aliases for identifiers.
                if (!session.equals(rs.getString("session_id")) || !session.equals(rs.getString("turn_session"))
                        || !session.equals(rs.getString("request_session")) || !session.equals(rs.getString("usage_session"))
                        || !rs.getString("turn_id").equals(rs.getString("turn_key"))
                        || !rs.getString("turn_id").equals(rs.getString("request_turn"))
                        || !rs.getString("run_id").equals(rs.getString("request_run"))
                        || !rs.getString("invocation_id").equals(rs.getString("usage_id"))) return;
                String model = rs.getString("model");
                models.merge(rs.getLong("assistant_message_id"), model == null ? "" : model,
                        (previous, next) -> previous.equals(next) ? previous : "");
            }, args.toArray());
        }
        models.values().removeIf(String::isBlank);
        models.replaceAll((id, model) -> PromptSettings.safeText(model));
        return models;
    }

    /** Read only on-page input references, never the current plan definition. */
    Map<Entry, Launch> launches(List<Entry> sources) {
        var result = new HashMap<Entry, Launch>();
        var sourceById = new HashMap<Long, Entry>();
        sources.forEach(entry -> sourceById.put(entry.sourceMessageId(), entry));
        for (int offset = 0; offset < sources.size(); offset += 500) {
            var batch = sources.subList(offset, Math.min(offset + 500, sources.size()));
            var sql = """
                    SELECT i.session_id,i.message_id,i.input_kind,i.source_ref,i.execution_user_id,
                           i.requested_by AS requester,i.run_id,o.session_id AS started,o.run_id AS first_run,
                           o.actor_id,o.plan_id,o.plan_version,o.trigger_kind,o.requested_by,o.wake_version,o.incident_id
                      FROM ai_chat_input i LEFT JOIN ai_ops_start o ON o.session_id=i.session_id
                     WHERE i.message_id IN (%s) AND i.delivery='DIRECT' AND i.input_kind NOT IN ('CHAT','REVIEW')
                    """.formatted(String.join(",", Collections.nCopies(batch.size(), "?")));
            jdbc.query(sql, rs -> {
                var key = sourceById.get(rs.getLong("message_id"));
                result.put(key, rs.getString("session_id").equals(key.sourceSessionId())
                        ? launch(rs) : new Launch(TaskOrigin.UNKNOWN, 0, 0, null));
            }, batch.stream().map(Entry::sourceMessageId).toArray());
        }
        return result;
    }

    private static Launch launch(java.sql.ResultSet row) throws java.sql.SQLException {
        TaskOrigin kind;
        try {
            kind = TaskOrigin.valueOf(row.getString("input_kind"));
        } catch (IllegalArgumentException unknown) {
            kind = TaskOrigin.UNKNOWN;
        }
        if (kind != TaskOrigin.OPS_MANUAL && kind != TaskOrigin.OPS_CONFIGURE) return new Launch(kind, 0, 0, null);
        var start = OpsStartOrigin.read(row, "wake_version");
        long actor = row.getLong("execution_user_id");
        long plan = row.getLong("plan_id");
        var expected = kind == TaskOrigin.OPS_MANUAL ? OpsStartOrigin.Kind.MANUAL_RUN : OpsStartOrigin.Kind.AUTO_CONFIGURE;
        if (start.kind() != expected || !start.validFor(actor, null) || row.getObject("incident_id") != null
                || actor != row.getLong("actor_id") || actor != row.getLong("requester")
                || !row.getString("session_id").equals(row.getString("started"))
                || !row.getString("run_id").equals(row.getString("first_run"))
                || !Long.toString(plan).equals(row.getString("source_ref"))) return new Launch(TaskOrigin.UNKNOWN, 0, 0, null);
        return new Launch(kind, plan, row.getLong("plan_version"), start);
    }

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
        return publish(current, next, restore);
    }

    /** Caller holds the session lock. Copy the immutable prefix without loading it into the JVM. */
    void append(State current, long messageId, long actor) {
        String session = current.sessionId();
        if (!jdbc.queryForList("""
                SELECT source_message_id FROM ai_chat_context_entry
                WHERE session_id=? AND revision=? AND source_message_id=?
                """, Long.class, session, current.revision(), messageId).isEmpty()) return;
        long next = Math.incrementExact(current.revision());
        recordRevision(session, next, actor, "APPEND");
        int ordinal = jdbc.update("""
                INSERT INTO ai_chat_context_entry(session_id,revision,ordinal,source_session_id,source_message_id)
                SELECT session_id,?,ordinal,source_session_id,source_message_id FROM ai_chat_context_entry
                WHERE session_id=? AND revision=?
                """, next, session, current.revision());
        jdbc.update(INSERT_ENTRY + "(?,?,?,?,?)", session, next, ordinal, session, messageId);
        publish(current, next, null);
    }

    private State publish(State current, long next, Long restore) {
        if (jdbc.update("UPDATE ai_chat_context_state SET revision=?,restore_revision=? WHERE session_id=? AND revision=?",
                next, restore, current.sessionId(), current.revision()) != 1) {
            throw new IllegalStateException("Chat context changed without session lock");
        }
        return new State(current.sessionId(), next, restore, current.branchSourceSessionId(),
                current.branchFromMessageId(), current.branchBoundary());
    }

    private static final String INSERT_ENTRY = """
            INSERT INTO ai_chat_context_entry(session_id,revision,ordinal,source_session_id,source_message_id) VALUES
            """;

    private void recordRevision(String sessionId, long revision, long actor, String operation) {
        jdbc.update("INSERT INTO ai_chat_context_revision(session_id,revision,operation,created_by) VALUES (?,?,?,?)",
                sessionId, revision, operation, actor);
    }

    private void snapshot(String sessionId, long revision, List<Entry> entries, long actor, String operation) {
        recordRevision(sessionId, revision, actor, operation);
        for (int start = 0; start < entries.size(); start += 500) {
            int count = Math.min(500, entries.size() - start);
            Object[] args = new Object[count * 5];
            for (int i = 0; i < count; i++) {
                Entry entry = entries.get(start + i);
                args[5 * i] = sessionId;
                args[5 * i + 1] = revision;
                args[5 * i + 2] = start + i;
                args[5 * i + 3] = entry.sourceSessionId();
                args[5 * i + 4] = entry.sourceMessageId();
            }
            jdbc.update(INSERT_ENTRY + String.join(",", Collections.nCopies(count, "(?,?,?,?,?)")), args);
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
