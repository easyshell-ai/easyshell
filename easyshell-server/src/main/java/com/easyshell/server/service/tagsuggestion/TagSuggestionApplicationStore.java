package com.easyshell.server.service.tagsuggestion;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Reason;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Status;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

@Repository
@RequiredArgsConstructor
class TagSuggestionApplicationStore {
    private final JdbcTemplate jdbc;

    record Receipt(String id, String proposalId, long actorId, String digest, Instant expiresAt) {}

    record Target(String id, String candidateId, String agentId, long generation, String hostname, String tagName) {}

    record Work(String id, Status status, int attempts, boolean retryable) {}

    record Result(Target target, Status status, Long tagId, Reason reason, boolean retryable, boolean currentHost) {}

    Receipt find(String id) {
        return jdbc.query("""
                SELECT id, proposal_id, actor_id, selection_digest, expires_at
                FROM host_tag_suggestion_application WHERE id=?
                """, (rs, row) -> new Receipt(rs.getString("id"), rs.getString("proposal_id"), rs.getLong("actor_id"),
                rs.getString("selection_digest"), readExpiry(rs)), id).stream().findFirst().orElse(null);
    }

    Instant proposalExpiry(String id, long actorId, boolean lock) {
        return jdbc.query("""
                SELECT expires_at FROM host_tag_suggestion_proposal WHERE id=? AND actor_id=?
                """ + (lock ? " FOR UPDATE" : ""), (rs, row) -> readExpiry(rs), id, actorId)
                .stream().findFirst().orElse(null);
    }

    void insert(Receipt receipt, List<Target> targets) {
        jdbc.update("""
                INSERT INTO host_tag_suggestion_application(id, proposal_id, actor_id, selection_digest, expires_at)
                VALUES(?,?,?,?,?)
                """, receipt.id(), receipt.proposalId(), receipt.actorId(), receipt.digest(), utc(receipt.expiresAt()));
        jdbc.batchUpdate("""
                INSERT INTO host_tag_suggestion_application_item
                    (id, application_id, candidate_id, agent_id, generation, hostname, tag_name, status)
                VALUES(?,?,?,?,?,?,?,'PENDING')
                """, targets, targets.size(), (statement, target) -> {
            statement.setString(1, target.id());
            statement.setString(2, receipt.id());
            statement.setString(3, target.candidateId());
            statement.setString(4, target.agentId());
            statement.setLong(5, target.generation());
            statement.setString(6, target.hostname());
            statement.setString(7, target.tagName());
        });
    }

    List<Work> work(String applicationId) {
        return jdbc.query("""
                SELECT id, status, attempts, retryable FROM host_tag_suggestion_application_item
                WHERE application_id=? ORDER BY candidate_id, agent_id
                """, (rs, row) -> new Work(rs.getString("id"), Status.valueOf(rs.getString("status")),
                rs.getInt("attempts"), rs.getBoolean("retryable")), applicationId);
    }

    boolean lockUnexpiredReceipt(String id, Instant now) {
        return !jdbc.queryForList("""
                SELECT id FROM host_tag_suggestion_application WHERE id=? AND expires_at>? FOR UPDATE NOWAIT
                """, String.class, id, utc(now)).isEmpty();
    }

    Target lockTarget(String applicationId, Work work) {
        return jdbc.query("""
                SELECT id, candidate_id, agent_id, generation, hostname, tag_name
                FROM host_tag_suggestion_application_item
                WHERE id=? AND application_id=? AND attempts=? AND status=? FOR UPDATE NOWAIT
                """, (rs, row) -> readTarget(rs), work.id(), applicationId, work.attempts(), work.status().name())
                .stream().findFirst().orElse(null);
    }

    long lockCurrentGeneration(String agentId) {
        return jdbc.query("""
                SELECT generation, active FROM host_identity WHERE agent_id=? FOR UPDATE NOWAIT
                """, (rs, row) -> rs.getBoolean("active") ? rs.getLong("generation") : 0L, agentId)
                .stream().findFirst().orElse(0L);
    }

    boolean lockActiveActor(long actorId) {
        return jdbc.queryForList("SELECT status FROM sys_user WHERE id=? FOR UPDATE NOWAIT",
                Integer.class, actorId).equals(List.of(1));
    }

    Reason lockAgentLifecycle(String agentId) {
        return jdbc.query("""
                SELECT lifecycle_state, registered_at, last_heartbeat, agent_version FROM agent
                WHERE id=? FOR UPDATE NOWAIT
                """, rs -> {
            if (!rs.next() || !hasRegistrationEvidence(rs)) return Reason.TAG_SUGGESTIONS_HOST_CHANGED;
            return "DELETING".equals(rs.getString("lifecycle_state")) ? Reason.TAG_SUGGESTIONS_HOST_DELETING : null;
        }, agentId);
    }

    void finish(Work work, Status status, Long tagId, Reason reason) {
        int updated = jdbc.update("""
                UPDATE host_tag_suggestion_application_item SET status=?, tag_id=?, reason=?, retryable=?, attempts=attempts+1
                WHERE id=? AND attempts=?
                """, status.name(), tagId, reason == null ? null : reason.name(), reason != null && reason.retryable(),
                work.id(), work.attempts());
        if (updated != 1) throw new IllegalStateException("Tag suggestion receipt item no longer matches the attempt");
    }

    List<Result> results(String applicationId) {
        return jdbc.query("""
                SELECT i.*, a.registered_at, a.last_heartbeat, a.agent_version,
                    CASE WHEN h.active=TRUE AND h.generation=i.generation AND a.id IS NOT NULL
                    AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING') THEN TRUE ELSE FALSE END AS current_host
                FROM host_tag_suggestion_application_item i
                LEFT JOIN host_identity h ON h.agent_id=i.agent_id
                LEFT JOIN agent a ON a.id=i.agent_id
                WHERE i.application_id=? ORDER BY i.candidate_id, i.agent_id
                """, (rs, row) -> {
            String reason = rs.getString("reason");
            return new Result(readTarget(rs), Status.valueOf(rs.getString("status")), rs.getObject("tag_id", Long.class),
                    reason == null ? null : Reason.valueOf(reason), rs.getBoolean("retryable"),
                    rs.getBoolean("current_host") && hasRegistrationEvidence(rs));
        }, applicationId);
    }

    void pruneExpired(Instant now) {
        var ids = jdbc.queryForList("""
                SELECT id FROM host_tag_suggestion_application
                WHERE expires_at<=? ORDER BY expires_at,id LIMIT 16 FOR UPDATE SKIP LOCKED
                """, String.class, utc(now));
        for (String id : ids) {
            jdbc.update("DELETE FROM host_tag_suggestion_application WHERE id=?", id);
        }
    }

    private static Target readTarget(ResultSet rs) throws SQLException {
        return new Target(rs.getString("id"), rs.getString("candidate_id"), rs.getString("agent_id"),
                rs.getLong("generation"), rs.getString("hostname"), rs.getString("tag_name"));
    }

    private static boolean hasRegistrationEvidence(ResultSet rs) throws SQLException {
        return Agent.hasRegistrationEvidence(rs.getObject("registered_at") != null, rs.getObject("last_heartbeat") != null,
                rs.getString("agent_version"));
    }

    private static Instant readExpiry(ResultSet rs) throws SQLException {
        return rs.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime utc(Instant time) {
        return LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }
}
