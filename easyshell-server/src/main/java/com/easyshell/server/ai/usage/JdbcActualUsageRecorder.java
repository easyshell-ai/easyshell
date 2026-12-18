package com.easyshell.server.ai.usage;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Objects;

/** Independent transactions retain observations even when the chat transaction rolls back. */
@Service
public class JdbcActualUsageRecorder implements ActualUsageRecorder {
    private static final int MEDIUMTEXT_MAX_BYTES = 16_777_215;
    private final JdbcTemplate jdbc;

    public JdbcActualUsageRecorder(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void admit(Observation running, Request request) {
        if (running.outcome() != Outcome.RUNNING) throw new IllegalArgumentException("USAGE_RUNNING_REQUIRED");
        String digest = snapshotDigest(request.snapshotJson());
        Attempt attempt = lockAttempt(running.sessionId(), request);
        // Admission authorizes a dispatch exactly once. Never attach evidence to an old usage row.
        try {
            insertUsage(running);
        } catch (DuplicateKeyException duplicate) {
            throw new IllegalStateException("USAGE_INVOCATION_CONFLICT", duplicate);
        }
        jdbc.update("""
                INSERT INTO ai_chat_request_evidence(invocation_id,session_id,actor_id,run_id,turn_id,
                    attempt_no,iteration_no,retry_no,snapshot_json,snapshot_sha256)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, running.invocationId(), running.sessionId(), request.actorId(), request.runId(),
                attempt.turnId(), attempt.number(), request.iteration(), request.retry(), request.snapshotJson(), digest);
    }

    private record Attempt(String turnId, int number) {}

    private Attempt lockAttempt(String sessionId, Request request) {
        return jdbc.query("""
                SELECT s.id, t.session_id AS turn_session, a.session_id AS attempt_session,
                       t.id AS turn_id, a.turn_id AS attempt_turn, t.active_run_id, a.run_id, a.attempt_no,
                       t.status AS turn_status, a.status AS attempt_status
                FROM ai_chat_run_attempt a
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.active_run_id=a.run_id AND t.session_id=a.session_id
                JOIN ai_chat_session s ON s.id=t.session_id
                WHERE a.run_id=? AND s.id=? AND t.user_id=? AND a.attempt_no>0
                  AND a.finished_at IS NULL AND t.finished_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt newer
                                  WHERE newer.turn_id=t.id AND newer.attempt_no>a.attempt_no)
                FOR UPDATE
                """, rs -> {
            // MySQL may accept case or accent aliases on both the lookup and the joins.
            if (!rs.next() || !sessionId.equals(rs.getString("id"))
                    || !sessionId.equals(rs.getString("turn_session"))
                    || !sessionId.equals(rs.getString("attempt_session"))
                    || !request.runId().equals(rs.getString("run_id"))
                    || !request.runId().equals(rs.getString("active_run_id"))
                    || !rs.getString("turn_id").equals(rs.getString("attempt_turn"))
                    || !"RUNNING".equals(rs.getString("turn_status"))
                    || !"RUNNING".equals(rs.getString("attempt_status")))
                throw new IllegalStateException("USAGE_ATTEMPT_CONFLICT");
            return new Attempt(rs.getString("turn_id"), rs.getInt("attempt_no"));
        }, request.runId(), sessionId, request.actorId());
    }

    private static String snapshotDigest(String snapshot) {
        byte[] bytes = snapshot.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MEDIUMTEXT_MAX_BYTES) throw new IllegalArgumentException("USAGE_SNAPSHOT_TOO_LARGE");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void received(String invocationId) {
        jdbc.update("""
                UPDATE ai_chat_request_evidence SET response_received=TRUE
                WHERE invocation_id=? AND response_received=FALSE
                  AND CAST(invocation_id AS BINARY(512))=CAST(? AS BINARY(512))
                """, invocationId, invocationId);
    }

    private void insertUsage(Observation observation) {
        jdbc.update("INSERT INTO ai_chat_actual_usage(invocation_id,session_id,agent_identity_id,provider,model,"
                        + "started_at,outcome,input_tokens,output_tokens) VALUES(?,?,?,?,?,?,?,?,?)",
                observation.invocationId(), observation.sessionId(), observation.agentIdentityId(),
                observation.provider(), observation.model(), LocalDateTime.ofInstant(observation.startedAt(), ZoneOffset.UTC),
                observation.outcome().name(), observation.inputTokens(), observation.outputTokens());
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(Observation observation) {
        Objects.requireNonNull(observation);
        try {
            insertUsage(observation);
            return;
        } catch (DuplicateKeyException duplicate) {
            // The unique invocation id serializes concurrent first observations. Lock the latest
            // committed row before deciding whether this is a retry, completion or conflict.
        }
        Observation previous = jdbc.queryForObject("SELECT * FROM ai_chat_actual_usage WHERE invocation_id=? FOR UPDATE",
                (rs, n) -> new Observation(rs.getString("invocation_id"), rs.getString("session_id"),
                        rs.getString("agent_identity_id"), rs.getString("provider"), rs.getString("model"),
                        rs.getObject("started_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        Outcome.valueOf(rs.getString("outcome")), (Long) rs.getObject("input_tokens"),
                        (Long) rs.getObject("output_tokens")), observation.invocationId());
        if (observation.equals(previous)) return;
        if (!sameInvocation(previous, observation)) throw new IllegalStateException("USAGE_INVOCATION_CONFLICT");
        // A delayed RUNNING retry must not erase a terminal observation. UNKNOWN may be corrected
        // only by genuine late provider usage; reported and not-sent outcomes are immutable.
        if (observation.outcome() == Outcome.RUNNING) return;
        if (previous.outcome() != Outcome.RUNNING
                && !(previous.outcome() == Outcome.UNKNOWN && observation.outcome() == Outcome.REPORTED))
            throw new IllegalStateException("USAGE_TERMINAL_CONFLICT");
        jdbc.update("UPDATE ai_chat_actual_usage SET outcome=?,input_tokens=?,output_tokens=? WHERE invocation_id=?",
                observation.outcome().name(), observation.inputTokens(), observation.outputTokens(), observation.invocationId());
    }

    private static boolean sameInvocation(Observation a, Observation b) {
        return a.invocationId().equals(b.invocationId()) && a.sessionId().equals(b.sessionId())
                && Objects.equals(a.agentIdentityId(), b.agentIdentityId())
                && Objects.equals(a.provider(), b.provider()) && Objects.equals(a.model(), b.model())
                && a.startedAt().equals(b.startedAt());
    }
}
