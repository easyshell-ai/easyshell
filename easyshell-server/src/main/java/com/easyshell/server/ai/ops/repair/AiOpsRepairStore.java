package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.ops.repair.AiOpsRepairEvidence.Frozen;
import com.easyshell.server.ai.ops.repair.AiOpsRepairEvidence.Sample;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Binding;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

@Component
@RequiredArgsConstructor
class AiOpsRepairStore {
    final JdbcTemplate jdbc;
    private final ObjectMapper json;

    record Execution(String script, String type, Map<String, String> parameters, Long scriptId, Integer libraryVersion) {
        Execution {
            parameters = Collections.unmodifiableMap(new TreeMap<>(parameters));
        }
    }
    record Intent(String title, String cause, Execution execution, int timeout, Frozen evidence) {}
    record Attempt(long id, Binding binding, String invocation, String revision, String state, Intent intent,
                   String pendingTask, String dispatchedTask, Long authorizationId, Long assetId,
                   String jobId, LocalDateTime receiptAt, LocalDateTime createdAt, boolean reuseEligibleAtSend,
                   Long activeIncidentId) {
        boolean pending() {
            return "PENDING".equals(state) && dispatchedTask == null
                    && Long.valueOf(binding.incidentId()).equals(activeIncidentId);
        }
    }
    record Authorization(long id, long originId, long actorId, String agentId, long generation, String state,
                         Long assetId, boolean currentConsent) {}
    record Asset(long id, Long scriptId, Integer libraryVersion, Execution execution) {}
    record Receipt(String jobId, int jobStatus, String sendState, Integer resultStatus, Integer exitCode, LocalDateTime finishedAt) {
        boolean success() {
            return jobStatus == 2 && "RESULT".equals(sendState) && Integer.valueOf(2).equals(resultStatus)
                    && Integer.valueOf(0).equals(exitCode) && finishedAt != null;
        }
    }

    Optional<Attempt> attempt(long id, boolean lock) {
        return one("SELECT * FROM ai_ops_repair_attempt WHERE id=?" + (lock ? " FOR UPDATE" : ""), this::attempt, id);
    }

    Optional<Attempt> byInvocation(String invocation) {
        return one("SELECT * FROM ai_ops_repair_attempt WHERE invocation_id=?", this::attempt, invocation);
    }

    Optional<Attempt> lockPending(String task) {
        return one("SELECT * FROM ai_ops_repair_attempt WHERE pending_task_id=? FOR UPDATE", this::attempt, task)
                .filter(row -> task.equals(row.pendingTask()));
    }

    Map<String, Attempt> reviewRows(List<String> ids) {
        var result = new java.util.HashMap<String, Attempt>();
        for (int start = 0; start < ids.size(); start += 500) {
            var batch = ids.subList(start, Math.min(start + 500, ids.size()));
            var requested = java.util.Set.copyOf(batch);
            jdbc.query("""
                    SELECT a.id,a.actor_id,a.session_id,a.plan_id,a.incident_id,a.agent_id,a.generation,a.invocation_id,
                           a.scope_revision,a.state,a.intent_json,a.pending_task_id,a.dispatched_task_id,a.authorization_id,
                           a.asset_id,a.job_id,a.receipt_at,a.created_at,a.reuse_eligible_at_send,a.active_incident_id,
                           s.id AS root_id,i.session_id AS incident_session,i.agent_id AS incident_host
                    FROM ai_ops_repair_attempt a JOIN ai_ops_incident i ON i.id=a.incident_id AND i.plan_id=a.plan_id
                        AND i.actor_id=a.actor_id AND i.generation=a.generation
                    JOIN ai_chat_session s ON s.id=a.session_id AND s.user_id=a.actor_id AND s.parent_session_id IS NULL
                    WHERE a.pending_task_id IN (%s)
                    """.formatted(String.join(",", Collections.nCopies(batch.size(), "?"))), rs -> {
                String task = rs.getString("pending_task_id");
                String session = rs.getString("session_id");
                if (!requested.contains(task) || !session.equals(rs.getString("root_id"))
                        || !session.equals(rs.getString("incident_session"))
                        || !rs.getString("agent_id").equals(rs.getString("incident_host"))) return;
                try {
                    result.put(task, attempt(rs, 0));
                } catch (IllegalStateException invalid) {
                    // A malformed intent cannot supply review evidence.
                }
            }, batch.toArray());
        }
        return result;
    }

    Optional<Attempt> byDispatched(String task) {
        return one("SELECT * FROM ai_ops_repair_attempt WHERE dispatched_task_id=? FOR UPDATE", this::attempt, task);
    }

    Optional<Attempt> latestForOwner(long actor, long incidentId) {
        // An owned incident without a repair has an empty detail. A missing or foreign incident has none.
        return jdbc.query("""
                SELECT a.* FROM ai_ops_incident i
                  LEFT JOIN ai_ops_repair_attempt a ON a.incident_id=i.id AND a.actor_id=i.actor_id
                    AND a.plan_id=i.plan_id AND a.session_id=i.session_id
                 WHERE i.id=? AND i.actor_id=? ORDER BY a.id DESC LIMIT 1
                """, rs -> {
            if (!rs.next()) throw new BusinessException(404, "AI_OPS_INCIDENT_NOT_FOUND");
            return rs.getObject("id") == null ? Optional.empty() : Optional.of(attempt(rs, 0));
        }, incidentId, actor);
    }

    long create(Binding binding, String invocation, String revision, Intent intent) {
        return insert("""
                INSERT INTO ai_ops_repair_attempt
                   (incident_id,active_incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,generation,
                    scope_revision,state,intent_json,before_json,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,'PROPOSED',?,?,?)
                """, binding.incidentId(), binding.incidentId(), invocation, binding.planId(), binding.sessionId(),
                binding.actorId(), binding.agentId(), binding.generation(), revision, json(intent),
                json(intent.evidence().baseline()), LocalDateTime.now());
    }

    private Attempt attempt(ResultSet rs, int n) throws SQLException {
        var binding = new Binding(rs.getLong("actor_id"), rs.getString("session_id"), rs.getLong("plan_id"),
                rs.getLong("incident_id"), rs.getString("agent_id"), rs.getLong("generation"));
        return new Attempt(rs.getLong("id"), binding, rs.getString("invocation_id"), rs.getString("scope_revision"),
                rs.getString("state"), read(rs.getString("intent_json"), Intent.class), rs.getString("pending_task_id"),
                rs.getString("dispatched_task_id"), rs.getObject("authorization_id", Long.class),
                rs.getObject("asset_id", Long.class), rs.getString("job_id"),
                rs.getObject("receipt_at", LocalDateTime.class), rs.getObject("created_at", LocalDateTime.class),
                rs.getBoolean("reuse_eligible_at_send"), rs.getObject("active_incident_id", Long.class));
    }

    // A missing cutover must never make pre-upgrade authorizations eligible.
    private static final String CURRENT_CONSENT =
            "g.id > (SELECT last_legacy_id FROM ai_ops_repair_consent_cutover WHERE id=1)";

    Optional<Authorization> authorization(long id, boolean lock) {
        return one("SELECT g.*, " + CURRENT_CONSENT + " AS current_consent FROM ai_ops_repair_authorization g "
                + "WHERE g.id=?" + (lock ? " FOR UPDATE" : ""), this::authorization, id);
    }

    /** A shared script version can have many independent approvals. Only follow the exact original host proof. */
    Optional<Long> grantForExperience(Binding binding, long experienceId) {
        var ids = jdbc.queryForList("""
                SELECT g.id FROM ai_ops_repair_experience e
                  JOIN ai_ops_repair_attempt a ON a.id=e.origin_attempt_id AND a.id=e.verified_attempt_id
                  JOIN ai_ops_repair_authorization g ON g.originating_attempt_id=a.id AND g.id=a.authorization_id
                    AND g.actor_id=a.actor_id AND g.agent_id=a.agent_id AND g.generation=a.generation
                    AND g.asset_id=a.asset_id
                 WHERE e.id=? AND e.scope_kind='HOST' AND a.state='VERIFIED' AND g.state='ACTIVE'
                   AND a.actor_id=? AND a.agent_id=? AND a.generation=? AND a.incident_id<>?
                   AND a.pending_task_id IS NOT NULL AND a.reuse_eligible_at_send=TRUE
                """ + " AND " + CURRENT_CONSENT + " FOR UPDATE", Long.class, experienceId, binding.actorId(),
                binding.agentId(), binding.generation(), binding.incidentId());
        return ids.size() == 1 ? Optional.of(ids.get(0)) : Optional.empty();
    }

    private Authorization authorization(ResultSet rs, int row) throws SQLException {
        return new Authorization(rs.getLong("id"), rs.getLong("originating_attempt_id"), rs.getLong("actor_id"),
                rs.getString("agent_id"), rs.getLong("generation"), rs.getString("state"),
                rs.getObject("asset_id", Long.class), rs.getBoolean("current_consent"));
    }

    Optional<Asset> asset(long id) {
        return one("SELECT * FROM ai_ops_repair_asset WHERE id=?", this::asset, id);
    }

    // All three knowledge scopes share verified snapshots. A bare asset ID is not a publication.
    static final String VERIFIED_EXPERIENCES = """
              FROM ai_ops_repair_experience e
              JOIN ai_ops_repair_attempt a ON a.id=e.origin_attempt_id AND a.state='VERIFIED'
                AND e.scope_kind IN ('HOST','CLUSTER','GENERAL')
              LEFT JOIN ai_ops_repair_asset v ON v.id=a.asset_id
              LEFT JOIN script s ON s.id=v.script_id
            """;

    Long experienceVersion(Long id) {
        if (id == null) return null;
        return one("SELECT v.id " + VERIFIED_EXPERIENCES + " WHERE v.id=? LIMIT 1",
                (rs, n) -> rs.getLong(1), id).orElse(null);
    }

    Optional<Asset> experienceAsset(long id) {
        return one("SELECT v.id,s.id AS script_id,v.library_version,v.execution_json " + VERIFIED_EXPERIENCES
                + " WHERE v.id=? LIMIT 1", this::asset, id);
    }

    Optional<Asset> latestAsset(String executionDigest) {
        return one("SELECT * FROM ai_ops_repair_asset WHERE execution_digest=? ORDER BY id DESC LIMIT 1",
                this::asset, executionDigest);
    }

    Asset lockAsset(String digest) {
        return one("SELECT * FROM ai_ops_repair_asset WHERE digest=? FOR UPDATE", this::asset, digest).orElseThrow();
    }

    private Asset asset(ResultSet rs, int row) throws SQLException {
        return new Asset(rs.getLong("id"), rs.getObject("script_id", Long.class),
                rs.getObject("library_version", Integer.class), read(rs.getString("execution_json"), Execution.class));
    }

    List<Receipt> receipts(Attempt attempt) {
        return jdbc.query("""
                SELECT j.id,j.status,s.state,s.result_status,s.result_exit_code,s.finished_at
                  FROM job j LEFT JOIN job_send_attempt s
                   ON s.job_id=j.id AND s.task_id=j.task_id AND s.agent_id=j.agent_id AND s.generation=j.target_generation
                 WHERE j.task_id=? AND j.agent_id=? AND j.target_generation=?
                """, (rs, n) -> new Receipt(rs.getString(1), rs.getInt(2), rs.getString(3),
                rs.getObject(4, Integer.class), rs.getObject(5, Integer.class), rs.getObject(6, LocalDateTime.class)),
                attempt.dispatchedTask(), attempt.binding().agentId(), attempt.binding().generation());
    }

    void recordSend(Attempt attempt, List<Sample> samples, boolean reuseEligible) {
        jdbc.update("UPDATE ai_ops_repair_attempt SET send_before_json=?,reuse_eligible_at_send=? WHERE id=?",
                json(samples), reuseEligible, attempt.id());
    }

    <T> Optional<T> one(String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(sql, mapper, args).stream().findFirst();
    }

    long insert(String sql, Object... args) {
        var keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, new String[] {"id"});
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            return statement;
        }, keys);
        return keys.getKey().longValue();
    }

    String json(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot encode repair data", error);
        }
    }

    <T> T read(String value, Class<T> type) {
        if (value == null) return null;
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot decode repair data", error);
        }
    }
}
