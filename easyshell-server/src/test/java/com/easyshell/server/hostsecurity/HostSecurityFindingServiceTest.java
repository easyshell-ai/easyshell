package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingCommand;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingDispositionRequest;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationEvent;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-1 finding service — dedupe, revision, evidence and append-only history")
class HostSecurityFindingServiceTest {

    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostSecurityFindingRepository findings = mock(HostSecurityFindingRepository.class);
    private final HostSecurityObservationRepository observations = mock(HostSecurityObservationRepository.class);
    private final HostSecurityStateEventRepository stateEvents = mock(HostSecurityStateEventRepository.class);
    private final TaskTargetSnapshotRepository taskSnapshots = mock(TaskTargetSnapshotRepository.class);
    private final JobRepository jobs = mock(JobRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final SensitiveDataFilter sensitive = mock(SensitiveDataFilter.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final HostSecurityScanService scanLifecycle = new HostSecurityScanService(scans,
            mock(HostSecurityScanTargetRepository.class), identities, mock(HostSecurityScanAdmissionWriter.class),
            new ObjectMapper(), users, audit, mock(AiChatSessionRepository.class));

    private final HostSecurityFindingService service = new HostSecurityFindingService(scans, scanLifecycle, targets,
            findings, observations, stateEvents, taskSnapshots, jobs, identities, users, sensitive, audit,
            new ObjectMapper());

    private final AtomicLong observationIds = new AtomicLong(200);
    private final List<HostSecurityNotificationEvent> published = new ArrayList<>();
    private HostSecurityScan scan;
    private HostSecurityScanTarget target;

    @BeforeEach
    void setup() {
        service.setEvents(event -> published.add((HostSecurityNotificationEvent) event));
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);

        scan = new HostSecurityScan();
        scan.setId(11L);
        scan.setActorUserId(7L);
        scan.setAiSessionId("session-1");
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        when(scans.findById(11L)).thenReturn(Optional.of(scan));

        target = new HostSecurityScanTarget(11L, "host-1", 3L);
        when(targets.findFrozenTarget(11L, "host-1")).thenReturn(Optional.of(target));
        when(taskSnapshots.findComplete("task-1")).thenReturn(Optional.of(
                new TaskTargetSnapshot("task-1", List.of(new TaskTargetSnapshot.Target("host-1", 3L)))));
        when(identities.lock("host-1")).thenReturn(new HostIdentityService.Identity("host-1", 3L, true));
        when(sensitive.filter(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(findings.saveAndFlush(any(HostSecurityFinding.class))).thenAnswer(invocation -> {
            HostSecurityFinding finding = invocation.getArgument(0);
            if (finding.getId() == null) finding.setId(100L);
            return finding;
        });
        when(observations.save(any(HostSecurityObservation.class))).thenAnswer(invocation -> {
            HostSecurityObservation observation = invocation.getArgument(0);
            observation.setId(observationIds.getAndIncrement());
            return observation;
        });
        when(stateEvents.save(any(HostSecurityStateEvent.class))).thenAnswer(invocation -> {
            HostSecurityStateEvent event = invocation.getArgument(0);
            event.setId(300L);
            return event;
        });
    }

    @Test
    @DisplayName("first observation creates one OPEN finding and one history row")
    void firstObservationCreatesFinding() {
        var result = service.createOrUpdate(command());

        assertThat(result.created()).isTrue();
        assertThat(result.finding().getId()).isEqualTo(100L);
        assertThat(result.finding().getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(result.finding().getAgentId()).isEqualTo("host-1");
        assertThat(result.finding().getGeneration()).isEqualTo(3L);
        assertThat(result.finding().getCreatedBy()).isEqualTo(7L);
        assertThat(result.finding().getFingerprint()).hasSize(64);
        assertThat(result.observationId()).isEqualTo(200L);

        ArgumentCaptor<HostSecurityObservation> observation = ArgumentCaptor.forClass(HostSecurityObservation.class);
        verify(observations).save(observation.capture());
        assertThat(observation.getValue().getFindingRevision()).isZero();
        assertThat(observation.getValue().getTaskId()).isEqualTo("task-1");
        assertThat(observation.getValue().getSessionId()).isEqualTo("session-1");
        assertThat(observation.getValue().isLate()).isFalse();

        ArgumentCaptor<HostSecurityStateEvent> event = ArgumentCaptor.forClass(HostSecurityStateEvent.class);
        verify(stateEvents).save(event.capture());
        assertThat(event.getValue().getFromDisposition()).isNull();
        assertThat(event.getValue().getToDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(event.getValue().getActorUserId()).isEqualTo(7L);
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_FINDING_CREATED"),
                eq("host_security_finding"), eq("100"), anyString(), isNull(), eq("success"));
        verify(targets).save(target);
        assertThat(target.getLastTaskId()).isEqualTo("task-1");
        assertThat(target.getLastSeenAt()).isNotNull();
        assertThat(published).hasSize(1);
        assertThat(published.get(0).eventType()).isEqualTo(HostSecurityNotificationEvent.FINDING_NEW);
        assertThat(published.get(0).eventId()).isEqualTo("finding:100:new");
        assertThat(published.get(0).severity()).isEqualTo(HostSecuritySeverity.HIGH);
        assertThat(published.get(0).summary()).contains("主机 host-1");
    }

    @Test
    @DisplayName("the first accepted finding write starts the scan with an audit event")
    void firstWriteMarksScanRunning() {
        scan.setStatus(HostSecurityScanStatus.PENDING);

        service.createOrUpdate(command());

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        assertThat(scan.getStartedAt()).isNotNull();
        verify(scans).save(scan);
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_SCAN_START"),
                eq("host_security_scan"), eq("11"), eq("from=PENDING"), isNull(), eq("success"));
    }

    @Test
    @DisplayName("same fingerprint appends an observation instead of creating a duplicate")
    void duplicateObservationAppendsOnly() {
        var first = service.createOrUpdate(command());
        HostSecurityFinding existing = first.finding();
        when(findings.findByAgentIdAndGenerationAndFingerprint(anyString(), anyLong(), anyString()))
                .thenReturn(Optional.of(existing));

        var second = service.createOrUpdate(command());

        assertThat(second.created()).isFalse();
        assertThat(second.finding().getId()).isEqualTo(100L);
        verify(findings, times(2)).saveAndFlush(any(HostSecurityFinding.class));
        ArgumentCaptor<HostSecurityObservation> observationsCaptor =
                ArgumentCaptor.forClass(HostSecurityObservation.class);
        verify(observations, times(2)).save(observationsCaptor.capture());
        assertThat(observationsCaptor.getAllValues()).extracting(HostSecurityObservation::getFindingRevision)
                .containsExactly(0L, 0L);
        verify(stateEvents, times(1)).save(any(HostSecurityStateEvent.class));
        assertThat(published).hasSize(2);
        assertThat(published).extracting(HostSecurityNotificationEvent::eventId)
                .containsExactly("finding:100:new", "finding:100:new");
    }

    @Test
    @DisplayName("re-observation of a resolved finding records REOPENED with the old revision")
    void resolvedFindingReopens() {
        HostSecurityFinding existing = finding(100L, 2L, HostSecurityDisposition.RESOLVED, HostSecuritySeverity.MEDIUM);
        existing.setResolvedAt(LocalDateTime.now().minusDays(1));
        when(findings.findByAgentIdAndGenerationAndFingerprint(anyString(), anyLong(), anyString()))
                .thenReturn(Optional.of(existing));
        when(findings.saveAndFlush(any(HostSecurityFinding.class))).thenAnswer(invocation -> {
            HostSecurityFinding finding = invocation.getArgument(0);
            finding.setVersion(3L);
            return finding;
        });

        var result = service.createOrUpdate(command());

        assertThat(result.finding().getDisposition()).isEqualTo(HostSecurityDisposition.REOPENED);
        assertThat(result.finding().getResolvedAt()).isNull();
        ArgumentCaptor<HostSecurityObservation> observation = ArgumentCaptor.forClass(HostSecurityObservation.class);
        verify(observations).save(observation.capture());
        assertThat(observation.getValue().getFindingRevision()).isEqualTo(2L);
        ArgumentCaptor<HostSecurityStateEvent> event = ArgumentCaptor.forClass(HostSecurityStateEvent.class);
        verify(stateEvents).save(event.capture());
        assertThat(event.getValue().getFromDisposition()).isEqualTo(HostSecurityDisposition.RESOLVED);
        assertThat(event.getValue().getToDisposition()).isEqualTo(HostSecurityDisposition.REOPENED);
        assertThat(event.getValue().getExpectedVersion()).isEqualTo(2L);
        assertThat(published).hasSize(1);
        assertThat(published.get(0).eventType()).isEqualTo(HostSecurityNotificationEvent.FINDING_REOPENED);
        assertThat(published.get(0).dedupeKey()).isEqualTo("finding:100:reopened:2");
    }

    @Test
    @DisplayName("evidence task must contain the frozen scan target generation")
    void evidenceTaskGenerationMismatchRejected() {
        when(taskSnapshots.findComplete("task-1")).thenReturn(Optional.of(
                new TaskTargetSnapshot("task-1", List.of(new TaskTargetSnapshot.Target("host-1", 4L)))));

        assertThatThrownBy(() -> service.createOrUpdate(command()))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        verify(findings, never()).saveAndFlush(any());
        verify(observations, never()).save(any());
    }

    @Test
    @DisplayName("a job must belong to the evidence task and exact target generation")
    void evidenceJobMismatchRejected() {
        Job job = new Job();
        job.setId("job-1");
        job.setTaskId("other-task");
        job.setAgentId("host-1");
        job.setTargetGeneration(3L);
        when(jobs.findById("job-1")).thenReturn(Optional.of(job));

        assertThatThrownBy(() -> service.createOrUpdate(commandWithJob()))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        verify(findings, never()).saveAndFlush(any());
    }


    @Test
    @DisplayName("an unknown job id is dropped while the evidence task still validates the finding")
    void unknownJobIdIsDroppedButFindingIsRecorded() {
        when(jobs.findById("host-1")).thenReturn(Optional.empty());

        var result = service.createOrUpdate(commandWithJob());

        assertThat(result.created()).isTrue();
        ArgumentCaptor<HostSecurityObservation> saved = ArgumentCaptor.forClass(HostSecurityObservation.class);
        verify(observations).save(saved.capture());
        assertThat(saved.getValue().getTaskId()).isEqualTo("task-1");
        assertThat(saved.getValue().getJobId()).isNull();
    }

    @Test
    @DisplayName("actor must own the scan; findings cannot be written into another account's scan")
    void actorMismatchRejected() {
        scan.setActorUserId(8L);
        assertThatThrownBy(() -> service.createOrUpdate(command()))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(403);
        verify(findings, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("disposition requires expectedVersion, actor, reason and writes an append-only event")
    void dispositionRequiresExpectedVersion() {
        HostSecurityFinding existing = finding(100L, 4L, HostSecurityDisposition.OPEN, HostSecuritySeverity.HIGH);
        when(findings.findById(100L)).thenReturn(Optional.of(existing));
        when(findings.saveAndFlush(any(HostSecurityFinding.class))).thenAnswer(invocation -> {
            HostSecurityFinding finding = invocation.getArgument(0);
            finding.setVersion(5L);
            return finding;
        });
        HostSecurityFindingDispositionRequest stale = new HostSecurityFindingDispositionRequest();
        stale.setDisposition("RESOLVED");
        stale.setReason("fixed");
        stale.setExpectedVersion(3L);

        assertThatThrownBy(() -> service.dispose(100L, stale, new ActiveUser(7L, "alice"), "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verify(findings, never()).saveAndFlush(any());
        verify(stateEvents, never()).save(any());

        HostSecurityFindingDispositionRequest accepted = new HostSecurityFindingDispositionRequest();
        accepted.setDisposition("ACCEPTED");
        accepted.setReason("business accepted");
        accepted.setExpectedVersion(4L);
        accepted.setAcceptedUntil(LocalDateTime.now().plusDays(7));
        HostSecurityFinding result = service.dispose(100L, accepted, new ActiveUser(7L, "alice"), "127.0.0.1");

        assertThat(result.getDisposition()).isEqualTo(HostSecurityDisposition.ACCEPTED);
        assertThat(result.getAcceptedUntil()).isNotNull();
        ArgumentCaptor<HostSecurityStateEvent> event = ArgumentCaptor.forClass(HostSecurityStateEvent.class);
        verify(stateEvents).save(event.capture());
        assertThat(event.getValue().getFromDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(event.getValue().getToDisposition()).isEqualTo(HostSecurityDisposition.ACCEPTED);
        assertThat(event.getValue().getReason()).isEqualTo("business accepted");
        assertThat(event.getValue().getExpectedVersion()).isEqualTo(4L);
        assertThat(event.getValue().getSource()).isEqualTo(HostSecurityObservationSource.USER);
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_FINDING_DISPOSITION"),
                eq("host_security_finding"), eq("100"), anyString(), eq("127.0.0.1"), eq("success"));
    }

    @Test
    @DisplayName("user reopening a finding publishes a routable notification event")
    void disposeReopenedPublishesNotification() {
        HostSecurityFinding finding = finding(100L, 4L, HostSecurityDisposition.RESOLVED,
                HostSecuritySeverity.HIGH);
        when(findings.findById(100L)).thenReturn(Optional.of(finding));
        when(findings.saveAndFlush(any(HostSecurityFinding.class))).thenAnswer(invocation -> {
            HostSecurityFinding saved = invocation.getArgument(0);
            saved.setVersion(5L);
            return saved;
        });
        HostSecurityObservation observation = new HostSecurityObservation();
        observation.setScanId(11L);
        when(observations.findTopByFindingIdAndScanIdIsNotNullOrderByIdDesc(100L))
                .thenReturn(Optional.of(observation));

        HostSecurityFindingDispositionRequest request = new HostSecurityFindingDispositionRequest();
        request.setDisposition("REOPENED");
        request.setReason("user saw it again");
        request.setExpectedVersion(4L);

        service.dispose(100L, request, new ActiveUser(7L, "alice"), "127.0.0.1");

        assertThat(published).hasSize(1);
        assertThat(published.get(0).eventType())
                .isEqualTo(HostSecurityNotificationEvent.FINDING_REOPENED);
        assertThat(published.get(0).scanId()).isEqualTo(11L);
        assertThat(published.get(0).findingId()).isEqualTo(100L);
        assertThat(published.get(0).dedupeKey()).contains("disposition:reopened:5");
    }

    @Test
    @DisplayName("LOW + INFORMATION without task, scripts or links is a valid finding")
    void lowInformationNeedsNoEvidenceTaskOrScripts() {
        var result = service.createOrUpdate(informationalCommand());

        assertThat(result.created()).isTrue();
        assertThat(result.finding().getSeverity()).isEqualTo(HostSecuritySeverity.LOW);
        assertThat(result.finding().getType()).isEqualTo(HostSecurityFindingType.INFORMATION);
        assertThat(result.finding().getVerificationJson()).isNull();
        assertThat(result.finding().getRemediationJson()).isNull();
        assertThat(result.finding().getReferencesJson()).isNull();
        ArgumentCaptor<HostSecurityObservation> observation = ArgumentCaptor.forClass(HostSecurityObservation.class);
        verify(observations).save(observation.capture());
        assertThat(observation.getValue().getTaskId()).isNull();
        assertThat(observation.getValue().getJobId()).isNull();
        assertThat(observation.getValue().getResultCode()).isNull();
        assertThat(observation.getValue().getSource()).isEqualTo(HostSecurityObservationSource.AI);
        verifyNoInteractions(taskSnapshots, jobs);
        assertThat(target.getLastTaskId()).isNull();
        assertThat(target.getLastSeenAt()).isNotNull();
    }

    @Test
    @DisplayName("no-task informational finding can be observed again without creating a duplicate")
    void noTaskFindingCanBeObservedAgain() {
        var first = service.createOrUpdate(informationalCommand());
        when(findings.findByAgentIdAndGenerationAndFingerprint(anyString(), anyLong(), anyString()))
                .thenReturn(Optional.of(first.finding()));

        var second = service.createOrUpdate(informationalCommand());

        assertThat(second.created()).isFalse();
        assertThat(second.finding().getId()).isEqualTo(first.finding().getId());
        verify(observations, times(2)).save(any(HostSecurityObservation.class));
        verify(stateEvents, times(1)).save(any(HostSecurityStateEvent.class));
        verifyNoInteractions(taskSnapshots, jobs);
        assertThat(target.getLastTaskId()).isNull();
    }

    @Test
    @DisplayName("observation and state-event repositories expose no update/delete operation")
    void appendOnlyRepositoriesHaveNoMutationApi() {
        for (Class<?> type : List.of(HostSecurityObservationRepository.class, HostSecurityStateEventRepository.class)) {
            assertThat(Arrays.stream(type.getMethods()).map(java.lang.reflect.Method::getName))
                    .as(type.getSimpleName())
                    .noneMatch(name -> name.startsWith("delete") || name.startsWith("remove")
                            || name.equals("saveAll") || name.equals("deleteAll"));
        }
    }

    private HostSecurityFindingCommand informationalCommand() {
        return new HostSecurityFindingCommand(7L, 11L, "host-1",
                "Listening port reminder", "No script is available", HostSecuritySeverity.LOW,
                HostSecurityFindingType.INFORMATION, HostSecurityConfidence.CONFIRMED,
                "network", "port 8080", null, null, null, null,
                null, null, "ss showed the listener", null, null, HostSecurityObservationSource.AI);
    }

    private HostSecurityFindingCommand command() {
        return new HostSecurityFindingCommand(7L, 11L, "host-1", "Suspicious process",
                "A process is running", HostSecuritySeverity.HIGH,
                HostSecurityFindingType.SUSPICIOUS_BEHAVIOR, HostSecurityConfidence.LIKELY,
                "process:4242", "/usr/bin/example", "Possible persistence", null, null, null,
                "task-1", null, "ps output matched", "call-1", null, HostSecurityObservationSource.AI);
    }

    private HostSecurityFindingCommand commandWithJob() {
        return new HostSecurityFindingCommand(7L, 11L, "host-1", "Suspicious process",
                "A process is running", HostSecuritySeverity.HIGH,
                HostSecurityFindingType.SUSPICIOUS_BEHAVIOR, HostSecurityConfidence.LIKELY,
                "process:4242", "/usr/bin/example", "Possible persistence", null, null, null,
                "task-1", "job-1", "ps output matched", "call-1", null, HostSecurityObservationSource.AI);
    }

    private static HostSecurityFinding finding(Long id, Long version, HostSecurityDisposition disposition,
                                               HostSecuritySeverity severity) {
        HostSecurityFinding finding = new HostSecurityFinding();
        finding.setId(id);
        finding.setVersion(version);
        finding.setDisposition(disposition);
        finding.setSeverity(severity);
        finding.setAgentId("host-1");
        finding.setGeneration(3L);
        finding.setTitle("Suspicious process");
        finding.setFirstSeenAt(LocalDateTime.now().minusDays(1));
        finding.setLastSeenAt(LocalDateTime.now().minusDays(1));
        finding.setCreatedBy(7L);
        finding.setFingerprint("f".repeat(64));
        return finding;
    }
}
