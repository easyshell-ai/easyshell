package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/** Durable invocation attribution; this service does not admit or dispatch work. */
@Repository
public class HostSecurityDispatchEvidence {
    private final JdbcTemplate jdbc;

    public HostSecurityDispatchEvidence(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record RunBinding(long scanId, String runId, String sessionId, long actorUserId) { }
    public record TaskBinding(String taskId, boolean pendingConfirmation) { }
    public record TaskMetadata(String id, Long createdBy, String scriptType, String provenanceJson) { }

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

    public List<TaskBinding> tasks(long scanId, String sessionId, long actorUserId, String requestedTaskId) {
        return jdbc.query("SELECT e.task_id,e.pending_confirmation FROM host_security_dispatch_evidence e "
                        + "JOIN ai_resource_tool_call c ON c.invocation_id=e.invocation_id AND c.state='SUCCEEDED' "
                        + "LEFT JOIN dispatch_confirmation d ON e.pending_confirmation=TRUE AND d.pending_task_id=e.task_id "
                        + "WHERE e.scan_id=? AND e.session_id=? AND e.actor_user_id=? "
                        + (requestedTaskId == null ? "" : "AND (e.task_id=? OR d.dispatched_task_id=?)"),
                (rs, row) -> new TaskBinding(rs.getString(1), rs.getBoolean(2)),
                requestedTaskId == null ? new Object[]{scanId, sessionId, actorUserId}
                        : new Object[]{scanId, sessionId, actorUserId, requestedTaskId, requestedTaskId});
    }

    public Optional<TaskMetadata> taskMetadata(String taskId) {
        return jdbc.query("SELECT id,created_by,script_type,provenance_json FROM task WHERE id=?", (rs, row) ->
                new TaskMetadata(rs.getString("id"), rs.getObject("created_by", Long.class),
                        rs.getString("script_type"), rs.getString("provenance_json")), taskId)
                .stream().findFirst();
    }
}
