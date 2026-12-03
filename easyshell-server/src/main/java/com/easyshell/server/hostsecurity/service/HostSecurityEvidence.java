package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTargetId;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.DispatchProvenanceCodec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Read-side qualification of existing evidence. Nothing here creates or runs tasks. */
@Service
public class HostSecurityEvidence {
    private final HostSecurityDispatchEvidence dispatchEvidence;
    private final JdbcTemplate jdbc;
    private final TaskRepository tasks;
    private final TaskTargetSnapshotRepository snapshots;
    private final JobRepository jobs;
    private final DispatchConfirmationRepository confirmations;
    private final DispatchProvenanceCodec provenance;

    public HostSecurityEvidence(HostSecurityDispatchEvidence dispatchEvidence, JdbcTemplate jdbc, TaskRepository tasks,
                                TaskTargetSnapshotRepository snapshots, JobRepository jobs,
                                DispatchConfirmationRepository confirmations,
                                DispatchProvenanceCodec provenance) {
        this.dispatchEvidence = dispatchEvidence;
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.snapshots = snapshots;
        this.jobs = jobs;
        this.confirmations = confirmations;
        this.provenance = provenance;
    }

    public record Evidence(String taskId, String jobId, HostSecurityScanTargetId target) { }

    public Optional<Evidence> find(HostSecurityScan scan, List<HostSecurityScanTarget> frozen,
                                   HostSecurityScanTargetId target, String taskId, String jobId) {
        return evidence(scan, frozen, taskId).stream().filter(row -> row.target().equals(target)
                && (jobId == null || jobId.equals(row.jobId()))).findFirst();
    }

    public List<Evidence> evidence(HostSecurityScan scan, List<HostSecurityScanTarget> frozen) {
        return evidence(scan, frozen, null);
    }

    private List<Evidence> evidence(HostSecurityScan scan, List<HostSecurityScanTarget> frozen, String requestedTaskId) {
        if (scan.getAiSessionId() == null || scan.getActorUserId() == null || frozen == null || frozen.isEmpty()) {
            return List.of();
        }
        var result = new ArrayList<Evidence>();
        var seenTasks = new java.util.HashSet<String>();
        for (var binding : dispatchEvidence.tasks(scan.getId(), scan.getAiSessionId(), scan.getActorUserId(), requestedTaskId)) {
            String taskId = dispatchedTask(binding, scan);
            if (taskId == null || requestedTaskId != null && !requestedTaskId.equals(taskId)
                    || !seenTasks.add(taskId)) continue;
            result.addAll(taskEvidence(scan, frozen, taskId));
        }
        return result.stream().distinct().toList();
    }

    private String dispatchedTask(HostSecurityDispatchEvidence.TaskBinding binding, HostSecurityScan scan) {
        if (!binding.pendingConfirmation()) return binding.taskId();
        String pending = binding.taskId();
        return confirmations.findByPendingTaskId(pending)
                .filter(row -> "approved".equals(row.getStatus()) && row.getConsumedAt() != null
                        && pending.equals(row.getPendingTaskId()) && Objects.equals(scan.getActorUserId(), row.getSubmittedBy()))
                .map(row -> row.getDispatchedTaskId()).orElse(null);
    }

    private List<Evidence> taskEvidence(HostSecurityScan scan, List<HostSecurityScanTarget> frozen, String taskId) {
        var task = tasks.findById(taskId).orElse(null);
        if (task == null || !taskId.equals(task.getId()) || !Objects.equals(scan.getActorUserId(), task.getCreatedBy())
                || !"shell".equals(task.getScriptType())) return List.of();
        var snapshot = snapshots.findComplete(taskId).orElse(null);
        if (snapshot == null || !taskId.equals(snapshot.taskId())) return List.of();
        List<TaskTargetSnapshot.Target> allowed;
        try {
            var origin = provenance.decode(task.getProvenanceJson());
            if (!origin.resourceBound() || origin.source().type() != DispatchSource.Type.CHAT_SESSION
                    || !scan.getAiSessionId().equals(origin.sessionId())
                    || !Objects.equals(scan.getActorUserId(), origin.actorUserId())) return List.of();
            allowed = origin.allowedTargets();
        } catch (IllegalArgumentException invalid) {
            return List.of();
        }

        // Reject out-of-scope task batches, even when one member is inside the investigation.
        if (!allowed.containsAll(snapshot.targets()) || snapshot.targets().stream().anyMatch(target ->
                frozen.stream().noneMatch(row -> exactTarget(scan, row.getId(), target.agentId(), target.generation())))) {
            return List.of();
        }
        List<Job> taskJobs = jobs.findByTaskId(taskId);
        var result = new ArrayList<Evidence>();
        for (TaskTargetSnapshot.Target target : snapshot.targets()) {
            var matching = taskJobs.stream().filter(job -> target.agentId().equals(job.getAgentId())).toList();
            if (matching.size() != 1) continue;
            Job job = matching.get(0);
            if (job.getId() == null || job.getId().isBlank() || !taskId.equals(job.getTaskId())
                    || !Objects.equals(target.generation(), job.getTargetGeneration())
                    || !Objects.equals(job.getStatus(), 2) || !Objects.equals(job.getExitCode(), 0)) continue;
            // A successful job projection alone is not the authenticated result receipt.
            Integer receipts = jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt WHERE job_id=? "
                            + "AND task_id=? AND agent_id=? AND generation=? AND state='RESULT' "
                            + "AND result_status=2 AND result_exit_code=0", Integer.class,
                    job.getId(), taskId, target.agentId(), target.generation());
            if (!Integer.valueOf(1).equals(receipts)) continue;
            result.add(new Evidence(taskId, job.getId(),
                    new HostSecurityScanTargetId(scan.getId(), target.agentId(), target.generation())));
        }
        return result;
    }

    private static boolean exactTarget(HostSecurityScan scan, HostSecurityScanTargetId target, String agentId, long generation) {
        return scan.getId().equals(target.getScanId()) && agentId.equals(target.getAgentId())
                && Objects.equals(generation, target.getGeneration());
    }

}
