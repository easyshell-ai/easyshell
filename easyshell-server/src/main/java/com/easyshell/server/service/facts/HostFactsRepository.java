package com.easyshell.server.service.facts;

import com.easyshell.server.service.JobSendLedger;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Repository
class HostFactsRepository {
    // The run ID also orders attempts. Runs for one identity are inserted under its identity lock.
    private static final String RUN_COLUMNS =
            "r.id, r.agent_id, r.generation, r.actor_id, r.task_id, r.probe_version, r.status, "
                    + "r.reason, r.started_at, r.deadline_at, r.finished_at";

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    HostFactsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    boolean lockActiveActorNowait(long actor) {
        try {
            var statuses = jdbc.queryForList("SELECT status FROM sys_user WHERE id=? FOR UPDATE NOWAIT",
                    Integer.class, actor);
            return statuses.equals(List.of(1));
        } catch (DataAccessException failure) {
            throw nowaitFailure("Host facts actor is busy", failure);
        }
    }

    boolean isActiveActor(long actor) {
        return !jdbc.queryForList("SELECT 1 FROM sys_user WHERE id=? AND status=1",
                Integer.class, actor).isEmpty();
    }

    boolean lockCurrentGeneration(String agentId, long generation) {
        return lockCurrentGeneration(agentId, generation, false);
    }

    boolean lockCurrentGenerationNowait(String agentId, long generation) {
        return lockCurrentGeneration(agentId, generation, true);
    }

    private boolean lockCurrentGeneration(String agentId, long generation, boolean nowait) {
        try {
            return jdbc.queryForList("""
                    SELECT agent_id FROM host_identity
                    WHERE agent_id=? AND generation=? AND active=1 AND generation>0 FOR UPDATE
                    """ + (nowait ? " NOWAIT" : ""), String.class, agentId, generation).equals(List.of(agentId));
        } catch (DataAccessException failure) {
            throw nowait ? nowaitFailure("Host facts identity is busy", failure) : failure;
        }
    }

    private static DataAccessException nowaitFailure(String message, DataAccessException failure) {
        // MySQL ER_LOCK_NOWAIT and H2 LOCK_TIMEOUT_1 use different SQL states.
        if (failure.getCause() instanceof SQLException sql
                && (sql.getErrorCode() == 3572 || sql.getErrorCode() == 50200)) {
            return new CannotAcquireLockException(message, failure);
        }
        return failure;
    }

    void markTaskSource(String taskId, long actor, String source) {
        if (jdbc.update("UPDATE task SET source=? WHERE id=? AND created_by=?", source, taskId, actor) != 1) {
            throw new IllegalStateException("Host facts task binding failed");
        }
    }

    Run insertRun(String agentId, long generation, long actor, String taskId, String jobId, String version,
                  LocalDateTime started, LocalDateTime deadline) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO host_facts_run
                        (agent_id, generation, actor_id, task_id, job_id, probe_version, status, started_at, deadline_at)
                    VALUES (?,?,?,?,?,?,'PENDING',?,?)
                    """, Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, agentId);
            statement.setLong(2, generation);
            statement.setLong(3, actor);
            statement.setString(4, taskId);
            statement.setString(5, jobId);
            statement.setString(6, version);
            statement.setObject(7, started);
            statement.setObject(8, deadline);
            return statement;
        }, key);
        return new Run(Objects.requireNonNull(key.getKey()).longValue(), agentId, generation, actor, taskId,
                version, "PENDING", null, started, deadline, null);
    }

    void startSection(Run run, String code) {
        jdbc.update("""
                INSERT INTO host_facts_section
                    (agent_id, generation, section_code, attempt_run_id, last_attempt_at, state, reason)
                VALUES (?,?,?,?,?,'UNOBSERVED','RUN_PENDING')
                ON DUPLICATE KEY UPDATE attempt_run_id=VALUES(attempt_run_id), last_attempt_at=VALUES(last_attempt_at),
                    state=VALUES(state), reason=VALUES(reason), attempt_facts=NULL
                """, run.agentId(), run.generation(), code, run.id(), run.startedAt());
    }

    Run findActorRun(String agentId, long generation, long actor, Long runId) {
        String sql = "SELECT " + RUN_COLUMNS + " FROM host_facts_run r"
                + " WHERE r.agent_id=? AND r.generation=? AND r.actor_id=?";
        var rows = runId == null
                ? jdbc.query(sql + " ORDER BY r.id DESC LIMIT 1", HostFactsRepository::readRun, agentId, generation, actor)
                : jdbc.query(sql + " AND r.id=?", HostFactsRepository::readRun, agentId, generation, actor, runId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<CurrentSection> readCurrent(Collection<String> agentIds) {
        return named.query("""
                SELECT i.agent_id AS live_agent_id, i.generation AS live_generation,
                    p.section_code, p.state AS section_state, p.observed_at, p.last_attempt_at,
                    p.reason AS section_reason, COALESCE(p.complete_facts, p.attempt_facts) AS display_facts,
                    p.attempt_run_id, p.complete_run_id, c.probe_version AS complete_probe_version,
                """ + RUN_COLUMNS + """
                 FROM host_identity i JOIN agent a ON a.id=i.agent_id
                 LEFT JOIN host_facts_section p ON p.agent_id=i.agent_id AND p.generation=i.generation
                  LEFT JOIN host_facts_run r ON r.id=p.attempt_run_id AND p.section_code='OS'
                  LEFT JOIN host_facts_run c ON c.id=p.complete_run_id
                    AND c.agent_id=p.agent_id AND c.generation=p.generation AND c.status='COMPLETED'
                 WHERE i.active=1 AND i.generation>0 AND i.agent_id IN (:agentIds)
                """, Map.of("agentIds", agentIds), (rs, row) -> new CurrentSection(
                rs.getString("live_agent_id"), rs.getLong("live_generation"), rs.getString("section_code"),
                rs.getString("section_state"), time(rs, "observed_at"), time(rs, "last_attempt_at"),
                 rs.getString("section_reason"), rs.getString("display_facts"),
                 rs.getObject("attempt_run_id", Long.class), rs.getObject("complete_run_id", Long.class),
                 rs.getString("complete_probe_version"),
                 rs.getObject("id") == null ? null : readRun(rs, row)));
    }

    /** The OS row always advances atomically with the other section attempt pointers. */
    Run lockLatestRun(String agentId, long generation) {
        var rows = jdbc.query("SELECT " + RUN_COLUMNS + """
                 FROM host_facts_section p
                 JOIN host_facts_run r ON r.id=p.attempt_run_id AND r.agent_id=p.agent_id AND r.generation=p.generation
                 WHERE p.agent_id=? AND p.generation=? AND p.section_code='OS'
                 FOR UPDATE
                """, HostFactsRepository::readRun, agentId, generation);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Only a non-locking current read is safe here: target bindings take parent then
     * identity, and the identity is already held. A stale lease alone does not expire
     * a still-recoverable batch within its sync window. An acquired observation
     * remains protected until the batch leaves its current role, not until grace ends.
     */
    boolean hasProtectedBatchUse(Run run, LocalDateTime now, LocalDateTime receivedAt) {
        return !jdbc.queryForList("""
                SELECT 1 FROM cluster_rule_batch_target t
                JOIN cluster_rule_batch b ON b.id=t.batch_id
                JOIN cluster_rule_current c ON c.cluster_id=b.cluster_id AND c.rule_version=b.rule_version
                    AND c.pause_epoch=b.pause_epoch AND c.executor_id=b.executor_id
                JOIN sys_user executor ON executor.id=b.executor_id AND executor.status=1
                WHERE t.agent_id=? AND t.generation=? AND t.run_id=?
                    AND c.status='ENABLED' AND b.status IN ('SYNCING','APPLYING')
                    AND (b.deadline_at>? OR (b.queued_at<=? AND b.deadline_at>=?)
                         OR (b.status='APPLYING' AND b.lease_token IS NOT NULL AND b.lease_until>?))
                LIMIT 1
                """, Integer.class, run.agentId(), run.generation(), run.id(), now, receivedAt, receivedAt, now)
                .isEmpty();
    }

    Run lockBatchRun(String agentId, long generation, long id) {
        return findBatchRun(agentId, generation, id, true);
    }

    Run findBatchRun(String agentId, long generation, long id) {
        return findBatchRun(agentId, generation, id, false);
    }

    private Run findBatchRun(String agentId, long generation, long id, boolean locked) {
        var rows = jdbc.query("SELECT " + RUN_COLUMNS + """
                 FROM host_facts_run r WHERE r.id=? AND r.agent_id=? AND r.generation=?
                """ + (locked ? " FOR UPDATE" : ""), HostFactsRepository::readRun, id, agentId, generation);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<ExactSection> lockExactSections(Run run) {
        return jdbc.query("""
                SELECT section_code, observed_at, complete_facts
                FROM host_facts_section
                WHERE agent_id=? AND generation=? AND attempt_run_id=? AND complete_run_id=? AND state='COMPLETE'
                ORDER BY section_code FOR UPDATE
                """, (rs, row) -> new ExactSection(rs.getString("section_code"), time(rs, "observed_at"),
                rs.getString("complete_facts")), run.agentId(), run.generation(), run.id(), run.id());
    }

    // An expired UNKNOWN leaves the expiry queue, but a newly visible timely ledger receipt
    // must still make it eligible. The batch never loads job output.
    List<Run> readyRuns(LocalDateTime now, int limit) {
        return jdbc.query("SELECT " + RUN_COLUMNS + """
                 FROM host_facts_run r
                 JOIN job j ON j.id=r.job_id
                 LEFT JOIN job_send_attempt a ON a.job_id=r.job_id
                 WHERE r.status IN ('PENDING','UNKNOWN')
                   AND ((a.state='RESULT' AND a.finished_at<=r.deadline_at)
                     OR (j.status=3 AND j.finished_at IS NOT NULL AND a.job_id IS NULL)
                      OR (r.status='PENDING' AND j.status=6)
                      OR (r.deadline_at<=? AND (r.reason IS NULL OR r.reason<>'DEADLINE_EXPIRED')))
                 ORDER BY r.id LIMIT ?
                """, HostFactsRepository::readRun, now, limit);
    }

    Run lockRun(long id) {
        return jdbc.queryForObject("SELECT " + RUN_COLUMNS + " FROM host_facts_run r WHERE r.id=? FOR UPDATE",
                HostFactsRepository::readRun, id);
    }

    /** The task's script must also be checked with a case-sensitive exact comparison in Java. */
    Proof proof(long id, boolean includeOutput) {
        String output = includeOutput
                ? "CASE WHEN a.state='RESULT' AND a.result_status=2 AND a.result_exit_code=0"
                    + " AND a.finished_at<=r.deadline_at THEN a.result_output END"
                : "NULL";
        var rows = jdbc.query("""
                SELECT t.script_content, t.script_type, t.timeout_seconds, t.source,
                    j.status AS job_status, j.finished_at AS job_finished_at,
                    a.attempt_id, a.auth_kind, a.state AS send_state, a.started_at AS sent_at,
                    a.finished_at AS received_at, a.result_status, a.result_exit_code,
                """ + output + """
                 AS verified_output
                 FROM host_facts_run r
                 JOIN task t ON t.id=r.task_id AND t.created_by=r.actor_id
                    AND t.total_count=1 AND t.script_id IS NULL
                 JOIN task_target_snapshot s ON s.task_id=t.id AND s.completed=1 AND s.target_count=1
                 JOIN task_target_snapshot_item i ON i.task_id=s.task_id AND i.agent_id=r.agent_id
                    AND i.generation=r.generation
                 JOIN job j ON j.id=r.job_id AND j.task_id=r.task_id AND j.agent_id=r.agent_id
                    AND j.target_generation=r.generation
                 LEFT JOIN job_send_attempt a ON a.job_id=j.id
                 WHERE r.id=?
                    AND NOT EXISTS (SELECT 1 FROM task_target_snapshot_item other
                        WHERE other.task_id=s.task_id AND other.agent_id<>i.agent_id)
                    AND NOT EXISTS (SELECT 1 FROM job other WHERE other.task_id=t.id AND other.id<>j.id)
                    AND (a.job_id IS NULL OR (a.task_id=r.task_id AND a.agent_id=r.agent_id AND a.generation=r.generation
                        AND (a.auth_kind='BOUND' OR (a.auth_kind='LEGACY' AND j.bound_required=0))))
                """, (rs, row) -> new Proof(rs.getString("script_content"), rs.getString("script_type"),
                rs.getInt("timeout_seconds"), rs.getString("source"), rs.getInt("job_status"),
                time(rs, "job_finished_at"), rs.getString("attempt_id"), rs.getString("send_state"),
                time(rs, "sent_at"), time(rs, "received_at"), rs.getObject("result_status", Integer.class),
                rs.getObject("result_exit_code", Integer.class), rs.getString("verified_output")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    void finishRun(Run run, String status, String reason, LocalDateTime finishedAt) {
        jdbc.update("UPDATE host_facts_run SET status=?, reason=?, finished_at=? WHERE id=?",
                status, reason, finishedAt, run.id());
    }

    void setAttemptState(Run run, String state, String reason) {
        jdbc.update("UPDATE host_facts_section SET state=?, reason=? WHERE attempt_run_id=?"
                        + " AND agent_id=? AND generation=?",
                state, reason, run.id(), run.agentId(), run.generation());
    }

    void setSection(Run run, String code, String state, String reason, LocalDateTime observedAt, String facts) {
        if ("COMPLETE".equals(state)) {
            jdbc.update("""
                    UPDATE host_facts_section SET state=?, reason=?, complete_run_id=?, observed_at=?, complete_facts=?
                    WHERE agent_id=? AND generation=? AND section_code=? AND attempt_run_id=?
                    """, state, reason, run.id(), observedAt, facts, run.agentId(), run.generation(), code, run.id());
        } else {
            jdbc.update("""
                    UPDATE host_facts_section SET state=?, reason=?, attempt_facts=?
                    WHERE agent_id=? AND generation=? AND section_code=? AND attempt_run_id=?
                    """, state, reason, facts, run.agentId(), run.generation(), code, run.id());
        }
    }

    record Run(long id, String agentId, long generation, long actorId, String taskId, String version,
               String status, String reason, LocalDateTime startedAt, LocalDateTime deadlineAt, LocalDateTime finishedAt) {
        boolean awaitingResult() {
            return "PENDING".equals(status) || "UNKNOWN".equals(status);
        }

        HostFactsView.Run view() {
            return new HostFactsView.Run(id, taskId, status, reason, startedAt.atZone(ZoneId.systemDefault()).toInstant(),
                    finishedAt == null ? null : finishedAt.atZone(ZoneId.systemDefault()).toInstant());
        }
    }

    record CurrentSection(String agentId, long generation, String code, String state, LocalDateTime observedAt,
                          LocalDateTime lastAttemptAt, String reason, String facts, Long attemptRunId,
                          Long completeRunId, String probeVersion, Run latest) {}

    record ExactSection(String code, LocalDateTime observedAt, String facts) {}

    record Proof(String script, String interpreter, int timeoutSeconds, String source, int jobStatus,
                 LocalDateTime jobFinishedAt, String attemptId, String sendState, LocalDateTime sentAt,
                 LocalDateTime receivedAt, Integer resultStatus, Integer exitCode, String output) {
        boolean timelyResult(Run run) {
            return "RESULT".equals(sendState) && sentAt != null && !sentAt.isBefore(run.startedAt())
                    && receivedAt != null && !receivedAt.isBefore(sentAt) && !receivedAt.isAfter(run.deadlineAt());
        }

        boolean successful() {
            return Integer.valueOf(2).equals(resultStatus) && Integer.valueOf(0).equals(exitCode);
        }

        boolean inFlight() {
            return (jobStatus == 0 || jobStatus == 1 || jobStatus == JobSendLedger.UNKNOWN)
                    && (sendState == null || "SEND_STARTED".equals(sendState) || "UNKNOWN".equals(sendState));
        }

        boolean failedBeforeSend() {
            return attemptId == null && jobStatus == 3 && jobFinishedAt != null;
        }
    }

    private static Run readRun(ResultSet rs, int row) throws SQLException {
        return new Run(rs.getLong("id"), rs.getString("agent_id"), rs.getLong("generation"), rs.getLong("actor_id"),
                rs.getString("task_id"), rs.getString("probe_version"), rs.getString("status"), rs.getString("reason"),
                time(rs, "started_at"), time(rs, "deadline_at"), time(rs, "finished_at"));
    }

    private static LocalDateTime time(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class);
    }
}
