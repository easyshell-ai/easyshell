package com.easyshell.server.monitor.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.monitor.service.MonitorProbeEvidenceVerifier.Evidence;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/** Rechecks the same stored probe revision within the socket-send claim transaction. */
@Component
@RequiredArgsConstructor
public class MonitorDispatchGuard {
    public static final String SOURCE = "monitor_probe";
    private final JdbcTemplate jdbc;
    private final MonitorProbeEvidenceVerifier evidence;

    /** The risk gate holds the probe lock and JPA has flushed both the task and the sole job. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void bind(String taskId, String evidenceRef) {
        Evidence ref = Evidence.parse(evidenceRef);
        if (ref == null || ref.runId() == null || ref.version() == null || jdbc.update("""
                INSERT INTO monitor_probe_dispatch(task_id,evidence_ref,run_id,job_id,agent_id,generation,send_deadline)
                SELECT t.id,?,r.id,j.id,j.agent_id,j.target_generation,r.send_deadline
                FROM monitor_probe_run r JOIN monitor_probe p ON p.id=r.probe_id
                JOIN task t ON t.id=? JOIN job j ON j.task_id=t.id
                WHERE r.id=? AND p.id=? AND r.probe_version=? AND p.version=r.probe_version
                  AND p.retired_at IS NULL AND (p.enabled=TRUE OR (p.managed=TRUE AND r.run_intent='TRIAL'))
                  AND p.collection_revision=r.collection_revision AND r.status='RUNNING'
                  AND r.dispatch_state='UNBOUND' AND r.bound_task_id IS NULL AND r.send_deadline>CURRENT_TIMESTAMP(6)
                  AND t.source=? AND t.total_count=1 AND t.timeout_seconds=r.dispatch_timeout
                  AND t.created_by=r.dispatch_actor_id AND t.created_by=p.created_by
                  AND j.agent_id=r.dispatch_agent_id AND j.target_generation=r.dispatch_generation
                  AND j.agent_id=? AND j.target_generation=?
                  AND NOT EXISTS (SELECT 1 FROM job other WHERE other.task_id=t.id AND other.id<>j.id)
                """, evidenceRef, taskId, ref.runId(), ref.probeId(), ref.version(), SOURCE,
                ref.agentId(), ref.generation()) != 1 || jdbc.update("""
                UPDATE monitor_probe_run SET dispatch_state='BOUND',bound_task_id=?,next_check_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND dispatch_state='UNBOUND' AND status='RUNNING' AND send_deadline>CURRENT_TIMESTAMP(6)
                """, taskId, ref.runId()) != 1) {
            throw new BusinessException(409, "MONITOR_RUN_NOT_BINDABLE");
        }
    }

    /** Called after the job lock. Expiry competes on that same lock, before any probe lock. */
    public boolean allowSend(String taskId, String jobId, String agentId, long generation, int timeout) {
        List<Dispatch> bindings = jdbc.query("""
                SELECT t.source,d.evidence_ref,d.job_id,d.run_id,
                       CASE WHEN d.run_id IS NOT NULL THEN t.script_content END AS script_content,
                       t.created_by,t.timeout_seconds,t.script_type
                FROM task t LEFT JOIN monitor_probe_dispatch d ON t.id=d.task_id WHERE t.id=?
                """, (rs, row) -> new Dispatch(rs.getString("source"), rs.getString("evidence_ref"),
                rs.getString("job_id"), rs.getObject("run_id", Long.class), rs.getString("script_content"),
                rs.getLong("created_by"), rs.getInt("timeout_seconds"), rs.getString("script_type")), taskId);
        if (bindings.size() != 1) return false;
        Dispatch binding = bindings.get(0);
        if (!SOURCE.equals(binding.source())) return binding.ref() == null;
        Evidence ref = Evidence.parse(binding.ref());
        if (ref == null || ref.runId() == null || !Objects.equals(ref.runId(), binding.runId())
                || !jobId.equals(binding.jobId()) || binding.timeout() != timeout || binding.actorId() <= 0) return false;
        var context = new DispatchEvidenceVerifier.DispatchContext(binding.script(), binding.actorId(),
                List.of(new TaskTargetSnapshot.Target(agentId, generation)), binding.timeout(), taskId, binding.type());
        return evidence.verifyAtSend(binding.ref(), context) != null && !jdbc.queryForList("""
                SELECT r.id FROM monitor_probe_run r JOIN monitor_probe_dispatch d ON d.task_id=r.bound_task_id
                JOIN monitor_probe p ON p.id=r.probe_id JOIN sys_user u ON u.id=r.dispatch_actor_id
                WHERE r.id=? AND r.probe_id=? AND r.probe_version=p.version AND r.collection_revision=p.collection_revision
                  AND p.retired_at IS NULL AND (p.enabled=TRUE OR (p.managed=TRUE AND r.run_intent='TRIAL'))
                  AND r.dispatch_state='BOUND' AND r.status='RUNNING' AND d.run_id=r.id
                  AND d.task_id=? AND d.job_id=? AND r.dispatch_actor_id=? AND u.status=1 AND r.dispatch_timeout=?
                  AND d.agent_id=? AND r.dispatch_agent_id=d.agent_id AND d.generation=? AND r.dispatch_generation=d.generation
                  AND d.send_deadline=r.send_deadline AND r.send_deadline>CURRENT_TIMESTAMP(6)
                  AND NOT EXISTS (SELECT 1 FROM job other WHERE other.task_id=d.task_id AND other.id<>d.job_id)
                """, Long.class, ref.runId(), ref.probeId(), taskId, jobId, binding.actorId(), timeout,
                agentId, generation).isEmpty();
    }

    private record Dispatch(String source, String ref, String jobId, Long runId,
                            String script, long actorId, int timeout, String type) {}
}
