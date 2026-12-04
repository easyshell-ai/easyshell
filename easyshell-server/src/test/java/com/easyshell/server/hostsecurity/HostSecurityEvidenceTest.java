package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.service.HostSecurityEvidence;
import com.easyshell.server.hostsecurity.service.HostSecurityDispatchEvidence;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.DispatchProvenanceCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HostSecurityEvidenceTest {
    private final HostSecurityDispatchEvidence dispatchEvidence = mock(HostSecurityDispatchEvidence.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final TaskTargetSnapshotRepository snapshots = mock(TaskTargetSnapshotRepository.class);
    private final JobRepository jobs = mock(JobRepository.class);
    private final DispatchConfirmationRepository confirmations = mock(DispatchConfirmationRepository.class);
    private final DispatchProvenanceCodec codec = new DispatchProvenanceCodec();
    private final HostSecurityEvidence evidence = new HostSecurityEvidence(dispatchEvidence, jdbc, snapshots, jobs,
            confirmations, codec);
    private final HostSecurityScan scan = new HostSecurityScan();
    private final HostSecurityScanTarget target = new HostSecurityScanTarget(11L, "host-1", 3L);
    private final Task task = new Task();
    private final Job job = new Job();

    @BeforeEach
    void setup() {
        scan.setId(11L);
        scan.setActorUserId(7L);
        scan.setAiSessionId("session-1");
        scan.setAiRunId("run-1");

        var directReceipt = List.of(new HostSecurityDispatchEvidence.TaskBinding("task-1", false));
        when(dispatchEvidence.tasks(11L, "session-1", 7L, null)).thenReturn(directReceipt);
        when(dispatchEvidence.tasks(11L, "session-1", 7L, "task-1")).thenReturn(directReceipt);
        task.setId("task-1");
        task.setCreatedBy(7L);
        var hostProof = new ResourceScope("agent-1", ResourceType.HOST, "host-1", 3L, 7L, "local",
                List.of(new ResourceScope.HostTarget("host-1", 3L)));
        task.setProvenanceJson(codec.encode(new DispatchProvenance(2, DispatchProvenance.Mode.HOST_SELECTION,
                7L, DispatchSource.chatSession("session-1", "local"), "session-1", null, null, null, null,
                0, 0, null, List.of(hostProof))));
        when(dispatchEvidence.taskMetadata("task-1")).thenReturn(Optional.of(new HostSecurityDispatchEvidence.TaskMetadata(
                task.getId(), task.getCreatedBy(), task.getScriptType(), task.getProvenanceJson())));
        when(snapshots.findComplete("task-1")).thenReturn(Optional.of(new TaskTargetSnapshot("task-1",
                List.of(new TaskTargetSnapshot.Target("host-1", 3L)))));
        job.setId("job-1");
        job.setTaskId("task-1");
        job.setAgentId("host-1");
        job.setTargetGeneration(3L);
        job.setStatus(2);
        job.setExitCode(0);
        when(jobs.findByTaskId("task-1")).thenReturn(List.of(job));
        when(jdbc.queryForObject(contains("job_send_attempt"), eq(Integer.class), eq("job-1"),
                eq("task-1"), eq("host-1"), eq(3L))).thenReturn(1);
    }

    @Test
    void exactReceiptProvenanceAndJobQualify() {
        assertThat(evidence.find(scan, List.of(target), target.getId(), "task-1", null))
                .contains(new HostSecurityEvidence.Evidence("task-1", "job-1", target.getId()));
        assertThat(evidence.find(scan, List.of(target), target.getId(), "task-1", "missing-job")).isEmpty();
    }

    @Test
    void otherScanActorOrSessionCannotClaimReceipt() {
        scan.setId(12L);
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
        scan.setId(11L);
        scan.setAiSessionId("other-session");
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
        scan.setAiSessionId("session-1");
        scan.setActorUserId(8L);
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
    }

    @Test
    void earlierRunEvidenceRemainsUnderTheSameInvestigationAfterRebinding() {
        scan.setAiRunId("resumed-run");
        assertThat(evidence.evidence(scan, List.of(target))).hasSize(1);
    }

    @Test
    void provenanceSnapshotAndJobMustIndependentlyMatch() {
        task.setCreatedBy(8L);
        when(dispatchEvidence.taskMetadata("task-1")).thenReturn(Optional.of(new HostSecurityDispatchEvidence.TaskMetadata(
                task.getId(), task.getCreatedBy(), task.getScriptType(), task.getProvenanceJson())));
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
        task.setCreatedBy(7L);
        when(dispatchEvidence.taskMetadata("task-1")).thenReturn(Optional.of(new HostSecurityDispatchEvidence.TaskMetadata(
                task.getId(), task.getCreatedBy(), task.getScriptType(), task.getProvenanceJson())));
        assertThat(evidence.evidence(scan, List.of(new HostSecurityScanTarget(11L, "host-1", 4L)))).isEmpty();
        job.setTaskId("other-task");
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
        job.setTaskId("task-1");
        job.setTargetGeneration(4L);
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
        job.setTargetGeneration(3L);
        job.setStatus(6);
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
        job.setStatus(2);
        job.setExitCode(null);
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
        job.setExitCode(0);
        when(jdbc.queryForObject(contains("job_send_attempt"), eq(Integer.class), eq("job-1"),
                eq("task-1"), eq("host-1"), eq(3L))).thenReturn(0);
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
    }

    @Test
    void aConfirmationIsEvidenceOnlyAfterConsumedDispatch() {
        when(dispatchEvidence.tasks(11L, "session-1", 7L, null))
                .thenReturn(List.of(new HostSecurityDispatchEvidence.TaskBinding("task-pending", true)));
        var row = new DispatchConfirmation();
        row.setPendingTaskId("task-pending");
        row.setSubmittedBy(7L);
        row.setStatus("approved");
        row.setDispatchedTaskId("task-1");
        when(confirmations.findByPendingTaskId("task-pending")).thenReturn(Optional.of(row));
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
        row.setConsumedAt(LocalDateTime.now());
        assertThat(evidence.evidence(scan, List.of(target))).hasSize(1);
        row.setPendingTaskId("unrelated-confirmation");
        assertThat(evidence.evidence(scan, List.of(target))).isEmpty();
    }
}
