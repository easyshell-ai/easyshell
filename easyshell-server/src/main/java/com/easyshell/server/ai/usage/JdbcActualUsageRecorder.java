package com.easyshell.server.ai.usage;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

/** Independent transactions retain observations even when the chat transaction rolls back. */
@Service
public class JdbcActualUsageRecorder implements ActualUsageRecorder {
    private final JdbcTemplate jdbc;

    public JdbcActualUsageRecorder(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(Observation observation) {
        Objects.requireNonNull(observation);
        var time = LocalDateTime.ofInstant(observation.startedAt(), ZoneOffset.UTC);
        try {
            jdbc.update("INSERT INTO ai_chat_actual_usage(invocation_id,session_id,agent_identity_id,provider,model,"
                            + "started_at,outcome,input_tokens,output_tokens) VALUES(?,?,?,?,?,?,?,?,?)",
                    observation.invocationId(), observation.sessionId(), observation.agentIdentityId(),
                    observation.provider(), observation.model(), time, observation.outcome().name(),
                    observation.inputTokens(), observation.outputTokens());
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
        return a.sessionId().equals(b.sessionId()) && Objects.equals(a.agentIdentityId(), b.agentIdentityId())
                && Objects.equals(a.provider(), b.provider()) && Objects.equals(a.model(), b.model())
                && a.startedAt().equals(b.startedAt());
    }
}
