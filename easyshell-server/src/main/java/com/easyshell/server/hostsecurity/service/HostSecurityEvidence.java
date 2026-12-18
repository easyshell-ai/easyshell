package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTargetId;
import com.easyshell.server.hostsecurity.service.HostSecurityDispatchEvidence.TaskMetadata;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.DispatchProvenanceCodec;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Read-side qualification of existing evidence. Nothing here creates or runs tasks. */
@Service
public class HostSecurityEvidence {
    private static final int TASK_BATCH = 500;
    private final HostSecurityDispatchEvidence dispatchEvidence;
    private final TaskTargetSnapshotRepository snapshots;
    private final DispatchProvenanceCodec provenance;

    public HostSecurityEvidence(HostSecurityDispatchEvidence dispatchEvidence,
                                TaskTargetSnapshotRepository snapshots, DispatchProvenanceCodec provenance) {
        this.dispatchEvidence = dispatchEvidence;
        this.snapshots = snapshots;
        this.provenance = provenance;
    }

    public record Evidence(String taskId, String jobId, HostSecurityScanTargetId target) { }
    private record TaskAgent(String taskId, String agentId) { }

    public Optional<Evidence> find(HostSecurityScan scan, List<HostSecurityScanTarget> frozen,
                                   HostSecurityScanTargetId target, String taskId, String jobId) {
        return evidence(scan, frozen, taskId).stream().filter(row -> row.target().equals(target)
                && (jobId == null || jobId.equals(row.jobId()))).findFirst();
    }

    public List<Evidence> evidence(HostSecurityScan scan, List<HostSecurityScanTarget> frozen) {
        return evidence(scan, frozen, null);
    }

    private List<Evidence> evidence(HostSecurityScan scan, List<HostSecurityScanTarget> frozen, String requestedTaskId) {
        if (scan.getId() == null || scan.getAiSessionId() == null || scan.getActorUserId() == null
                || frozen == null || frozen.isEmpty()) return List.of();
        var scope = frozen.stream().map(HostSecurityScanTarget::getId).collect(Collectors.toSet());
        var ids = dispatchEvidence.dispatchedTaskIds(scan.getId(), scan.getAiSessionId(), scan.getActorUserId(),
                requestedTaskId);
        var result = new ArrayList<Evidence>();
        for (int start = 0; start < ids.size(); start += TASK_BATCH) {
            var batch = ids.subList(start, Math.min(start + TASK_BATCH, ids.size()));
            result.addAll(batchEvidence(scan, scope, batch));
        }
        return List.copyOf(result);
    }

    private List<Evidence> batchEvidence(HostSecurityScan scan, Set<HostSecurityScanTargetId> scope, List<String> ids) {
        var batch = new HashSet<>(ids);
        var complete = snapshots.findAllComplete(batch);
        if (complete.isEmpty()) return List.of();
        var qualified = new HashSet<String>();
        for (var task : dispatchEvidence.taskMetadata(complete.keySet())) {
            var snapshot = complete.get(task.id());
            if (snapshot != null && inScope(scan, scope, task, snapshot)) qualified.add(task.id());
        }
        if (qualified.isEmpty()) return List.of();

        // The left join produces at least one row per job. A second job (even failed or unbound)
        // or a second matching RESULT both make the task/agent pair ambiguous.
        var jobs = dispatchEvidence.jobReceipts(qualified).stream()
                .collect(Collectors.groupingBy(job -> new TaskAgent(job.taskId(), job.agentId())));
        var result = new ArrayList<Evidence>();
        for (String id : ids) {
            if (!qualified.contains(id)) continue;
            for (var target : complete.get(id).targets()) {
                var matching = jobs.get(new TaskAgent(id, target.agentId()));
                if (matching == null || matching.size() != 1) continue;
                var job = matching.get(0);
                if (job.jobId() == null || job.jobId().isBlank() || job.generation() == null
                        || job.generation() != target.generation() || !Integer.valueOf(2).equals(job.status())
                        || !Integer.valueOf(0).equals(job.exitCode()) || !job.successfulReceipt()) continue;
                result.add(new Evidence(id, job.jobId(), targetId(scan, target)));
            }
        }
        return result;
    }

    private boolean inScope(HostSecurityScan scan, Set<HostSecurityScanTargetId> scope,
                            TaskMetadata task, TaskTargetSnapshot snapshot) {
        if (!task.id().equals(snapshot.taskId()) || !scan.getActorUserId().equals(task.createdBy())
                || !"shell".equals(task.scriptType())) return false;
        try {
            var origin = provenance.decode(task.provenanceJson());
            if (!origin.resourceBound() || origin.source().type() != DispatchSource.Type.CHAT_SESSION
                    || !scan.getAiSessionId().equals(origin.sessionId())
                    || !scan.getActorUserId().equals(origin.actorUserId())) return false;
            var allowed = new HashSet<>(origin.allowedTargets());
            return snapshot.targets().stream().allMatch(target -> allowed.contains(target)
                    && scope.contains(targetId(scan, target)));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static HostSecurityScanTargetId targetId(HostSecurityScan scan, TaskTargetSnapshot.Target target) {
        return new HostSecurityScanTargetId(scan.getId(), target.agentId(), target.generation());
    }
}
