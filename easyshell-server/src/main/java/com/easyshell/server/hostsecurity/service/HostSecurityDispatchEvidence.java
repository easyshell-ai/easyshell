package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Durable invocation attribution; this service does not admit or dispatch work. */
@Repository
public class HostSecurityDispatchEvidence {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate sql;

    public HostSecurityDispatchEvidence(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.sql = new NamedParameterJdbcTemplate(jdbc);
    }

    public record RunBinding(long scanId, String runId, String sessionId, long actorUserId) { }
    record TaskMetadata(String id, Long createdBy, String scriptType, String provenanceJson) { }
    record JobReceipt(String taskId, String agentId, String jobId, Long generation, Integer status,
                      Integer exitCode, boolean successfulReceipt) { }

    /** The caller supplies the ID of its executing server run, never the session's latest run. */
    @Transactional(propagation = Propagation.MANDATORY)
    public RunBinding boundRun(String runId, String sessionId, Long actorUserId) {
        if (runId == null) return null;
        // The unique active-session key prevents a wide locking scan. Lock before TaskService
        // acquires Agent locks, matching the lock order of finding writes and terminal projection.
        return jdbc.query("SELECT id FROM host_security_scan WHERE active_session_id=? AND ai_run_id=? "
                        + "AND ai_session_id=? AND actor_user_id=? AND status='RUNNING' FOR UPDATE",
                (rs, row) -> new RunBinding(rs.getLong(1), runId, sessionId, actorUserId),
                sessionId, runId, sessionId, actorUserId).stream().findFirst().orElse(null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void append(RunBinding binding, String invocationId, String taskId, boolean pendingConfirmation) {
        if (jdbc.update("INSERT INTO host_security_dispatch_evidence(invocation_id,scan_id,run_id,session_id,"
                        + "actor_user_id,task_id,pending_confirmation) VALUES(?,?,?,?,?,?,?)",
                invocationId, binding.scanId(), binding.runId(), binding.sessionId(), binding.actorUserId(),
                taskId, pendingConfirmation) != 1) {
            throw new BusinessException(409, "INVESTIGATION_EVIDENCE_WRITE_FAILED");
        }
    }

    public List<String> dispatchedTaskIds(long scanId, String sessionId, long actorUserId, String requestedTaskId) {
        var ids = new LinkedHashSet<String>();
        jdbc.query("""
                SELECT e.session_id, e.invocation_id, c.invocation_id AS call_id, c.state,
                       e.task_id, e.pending_confirmation, d.pending_task_id, d.status, d.dispatched_task_id
                  FROM host_security_dispatch_evidence e
                  JOIN ai_resource_tool_call c ON c.invocation_id=e.invocation_id AND c.state='SUCCEEDED'
                  LEFT JOIN dispatch_confirmation d ON e.pending_confirmation=TRUE AND d.pending_task_id=e.task_id
                       AND d.submitted_by=e.actor_user_id AND d.consumed_at IS NOT NULL
                 WHERE e.scan_id=? AND e.session_id=? AND e.actor_user_id=?
                """ + (requestedTaskId == null ? "" : " AND (e.task_id=? OR d.dispatched_task_id=?)"), rs -> {
            // Indexed equality can be case/accent insensitive. Compare the stored identities before attribution.
            if (!sessionId.equals(rs.getString("session_id")) || !"SUCCEEDED".equals(rs.getString("state"))
                    || !rs.getString("invocation_id").equals(rs.getString("call_id"))) return;
            String id = rs.getString("task_id");
            if (rs.getBoolean("pending_confirmation")) {
                if (!id.equals(rs.getString("pending_task_id")) || !"approved".equals(rs.getString("status"))) return;
                id = rs.getString("dispatched_task_id");
            }
            if (id != null && !id.isBlank() && (requestedTaskId == null || requestedTaskId.equals(id))) ids.add(id);
        }, requestedTaskId == null ? new Object[]{scanId, sessionId, actorUserId}
                : new Object[]{scanId, sessionId, actorUserId, requestedTaskId, requestedTaskId});
        return List.copyOf(ids);
    }

    List<TaskMetadata> taskMetadata(Set<String> taskIds) {
        return sql.query("""
                SELECT id, created_by, script_type,
                       CASE WHEN CHAR_LENGTH(provenance_json)<=131072 THEN provenance_json END AS proof
                  FROM task WHERE id IN (:ids)
                """, Map.of("ids", taskIds), (rs, row) -> new TaskMetadata(rs.getString("id"),
                rs.getObject("created_by", Long.class), rs.getString("script_type"), rs.getString("proof")));
    }

    // Keep every job, including those without a receipt. Do not collapse matching attempts with DISTINCT.
    List<JobReceipt> jobReceipts(Set<String> taskIds) {
        return sql.query("""
                SELECT j.task_id, j.agent_id, j.id, j.target_generation, j.status, j.exit_code,
                       a.job_id, a.task_id AS receipt_task, a.agent_id AS receipt_agent, a.state
                  FROM job j LEFT JOIN job_send_attempt a ON a.job_id=j.id AND a.task_id=j.task_id
                       AND a.agent_id=j.agent_id AND a.generation=j.target_generation
                       AND a.state='RESULT' AND a.result_status=2 AND a.result_exit_code=0
                 WHERE j.task_id IN (:ids)
                """, Map.of("ids", taskIds), (rs, row) -> {
            String task = rs.getString("task_id");
            String agent = rs.getString("agent_id");
            String job = rs.getString("id");
            boolean receipt = "RESULT".equals(rs.getString("state")) && job.equals(rs.getString("job_id"))
                    && task.equals(rs.getString("receipt_task")) && agent.equals(rs.getString("receipt_agent"));
            return new JobReceipt(task, agent, job, rs.getObject("target_generation", Long.class),
                    rs.getObject("status", Integer.class), rs.getObject("exit_code", Integer.class), receipt);
        });
    }
}
