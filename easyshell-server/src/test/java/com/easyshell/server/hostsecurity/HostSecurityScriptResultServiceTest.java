package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptAttempt;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptVersion;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptApplyState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptExecutionState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationEvent;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptAttemptRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptVersionRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScriptResultService;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-2 script result application — 0/1/2, coverage, invalidity, late/conflict and no redispatch")
class HostSecurityScriptResultServiceTest {

    private final HostSecurityFindingRepository findings = mock(HostSecurityFindingRepository.class);
    private final HostSecurityScriptVersionRepository versions = mock(HostSecurityScriptVersionRepository.class);
    private final HostSecurityScriptAttemptRepository attempts = mock(HostSecurityScriptAttemptRepository.class);
    private final HostSecurityObservationRepository observations = mock(HostSecurityObservationRepository.class);
    private final HostSecurityStateEventRepository stateEvents = mock(HostSecurityStateEventRepository.class);
    private final JdbcTemplate jdbc = spy(new JdbcTemplate(new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "")));
    private int sequence;
    private final DispatchConfirmationRepository confirmations = mock(DispatchConfirmationRepository.class);
    private final SensitiveDataFilter sensitive = mock(SensitiveDataFilter.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final HostSecurityScriptResultService service = new HostSecurityScriptResultService(findings, versions,
            attempts, observations, stateEvents, jdbc, confirmations, sensitive, audit,
            mock(org.springframework.transaction.PlatformTransactionManager.class));

    private final AtomicLong observationIds = new AtomicLong(1000);
    private final List<HostSecurityNotificationEvent> published = new ArrayList<>();
    private HostSecurityFinding finding;
    private HostSecurityScriptVersion version;
    private HostSecurityScriptAttempt attempt;

    @BeforeEach
    void setup() {
        service.setEvents(event -> published.add((HostSecurityNotificationEvent) event));
        finding = finding(HostSecurityDisposition.OPEN, 5L);
        version = version(HostSecurityScriptCoverage.FINDING, HostSecurityScriptKind.VERIFY, "id -u");
        attempt = attempt(5L, HostSecurityScriptExecutionState.DISPATCHED);
        when(findings.lockById(100L)).thenReturn(Optional.of(finding));
        when(findings.saveAndFlush(any(HostSecurityFinding.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(versions.findById(31L)).thenReturn(Optional.of(version));
        when(attempts.findById(44L)).thenReturn(Optional.of(attempt));
        when(attempts.lockById(44L)).thenReturn(Optional.of(attempt));
        when(attempts.save(any(HostSecurityScriptAttempt.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(observations.save(any(HostSecurityObservation.class))).thenAnswer(invocation -> {
            HostSecurityObservation observation = invocation.getArgument(0);
            observation.setId(observationIds.getAndIncrement());
            return observation;
        });
        when(stateEvents.save(any(HostSecurityStateEvent.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(sensitive.filter(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    @DisplayName("code 0 appends a VERIFY observation and keeps an OPEN finding")
    void codeZeroOpenStaysOpen() {
        job(2, 0, "ok", payload(0));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.COMPLETED);
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        assertThat(attempt.getResultCode()).isZero();
        ArgumentCaptor<HostSecurityObservation> captor = ArgumentCaptor.forClass(HostSecurityObservation.class);
        verify(observations).save(captor.capture());
        assertThat(captor.getValue().getSource()).isEqualTo(HostSecurityObservationSource.VERIFY);
        assertThat(captor.getValue().getResultCode()).isZero();
        assertThat(captor.getValue().getFindingRevision()).isEqualTo(5L);
        assertThat(captor.getValue().isLate()).isFalse();
        verify(findings, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("code 0 reopens RESOLVED and transfers ACCEPTED to NEEDS_REVIEW")
    void codeZeroReopensOrReviews() {
        finding.setDisposition(HostSecurityDisposition.RESOLVED);
        finding.setResolvedAt(LocalDateTime.now().minusDays(1));
        job(2, 0, "still there", payload(0));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.REOPENED);
        assertThat(finding.getResolvedAt()).isNull();
        ArgumentCaptor<HostSecurityStateEvent> event = ArgumentCaptor.forClass(HostSecurityStateEvent.class);
        verify(stateEvents).save(event.capture());
        assertThat(event.getValue().getFromDisposition()).isEqualTo(HostSecurityDisposition.RESOLVED);
        assertThat(event.getValue().getToDisposition()).isEqualTo(HostSecurityDisposition.REOPENED);
        assertThat(event.getValue().getSource()).isEqualTo(HostSecurityObservationSource.VERIFY);

        resetProcessForAccepted();
        job(2, 0, "still there", payload(0));
        service.process(44L);
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.NEEDS_REVIEW);
        assertThat(finding.getAcceptedUntil()).isNull();
        verify(stateEvents).save(any(HostSecurityStateEvent.class));
    }

    @Test
    @DisplayName("code 1 with claimed FINDING coverage records evidence for human review")
    void codeOneFindingRequiresManualReview() {
        job(2, 0, "not found", payload(1));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(finding.getResolvedAt()).isNull();
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        assertThat(attempt.getResultCode()).isEqualTo(1);
        ArgumentCaptor<HostSecurityObservation> observation = ArgumentCaptor.forClass(HostSecurityObservation.class);
        verify(observations).save(observation.capture());
        assertThat(observation.getValue().getResultCode()).isEqualTo(1);
        assertThat(attempt.getResultSummary()).contains("manually");
        verifyNoInteractions(stateEvents);
        assertThat(published).isEmpty();
    }

    @Test
    @DisplayName("code 1 with SYMPTOM coverage preserves disposition and requests manual review")
    void codeOneSymptomRequestsReview() {
        version.setCoverage(HostSecurityScriptCoverage.SYMPTOM);
        job(2, 0, "symptom gone", payload(1));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        assertThat(attempt.getResultSummary()).contains("manually");
        verifyNoInteractions(stateEvents);
    }

    @Test
    @DisplayName("code 1 with a non-zero exit is INCONCLUSIVE and never resolves")
    void codeOneNonZeroDoesNotResolve() {
        job(2, 2, "script failed after output", payload(1));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(finding.getResolvedAt()).isNull();
        assertThat(attempt.getResultCode()).isEqualTo(1);
        assertThat(attempt.getResultSummary()).contains("INCONCLUSIVE");
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        verify(stateEvents, never()).save(any());
    }

    @Test
    @DisplayName("a confirmed execution that exits 2 keeps its payload but reports the non-zero exit")
    void nonZeroConfirmationReportsPayloadWithoutResolving() {
        approvedConfirmation();
        job(3, 2, "exit code: 2", payload(1));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(finding.getResolvedAt()).isNull();
        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.FAILED);
        assertThat(attempt.getResultCode()).isEqualTo(1);
        assertThat(attempt.getResultSummary()).contains("INCONCLUSIVE")
                .contains("script exited non-zero");
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        ArgumentCaptor<HostSecurityObservation> observation = ArgumentCaptor.forClass(HostSecurityObservation.class);
        verify(observations).save(observation.capture());
        assertThat(observation.getValue().getResultCode()).isEqualTo(1);
        verify(stateEvents, never()).save(any());
    }

    @Test
    @DisplayName("a confirmed timeout is INCONCLUSIVE even when a payload exists")
    void timeoutConfirmationDoesNotResolve() {
        approvedConfirmation();
        job(4, null, "", payload(1));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.FAILED);
        assertThat(attempt.getResultSummary()).contains("INCONCLUSIVE")
                .contains("execution timed out");
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        verify(observations).save(any(HostSecurityObservation.class));
        verify(stateEvents, never()).save(any());
    }

    @Test
    @DisplayName("terminal job status without a payload reports the exact failure, never resolved")
    void terminalFailureWithoutPayloadIsAccurate() {
        job(3, 2, "", "");
        service.process(44L);
        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.FAILED);
        assertThat(attempt.getResultSummary()).isEqualTo("INCONCLUSIVE: script exited non-zero");
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.REJECTED);
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);

        resetProcessForOpen();
        job(4, null, "", null);
        service.process(44L);
        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.FAILED);
        assertThat(attempt.getResultSummary()).isEqualTo("INCONCLUSIVE: execution timed out");
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);

        resetProcessForOpen();
        job(5, null, null, null);
        service.process(44L);
        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.FAILED);
        assertThat(attempt.getResultSummary()).isEqualTo("INCONCLUSIVE: execution cancelled");
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.REJECTED);
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        verify(stateEvents, never()).save(any());
    }

    @Test
    @DisplayName("code 1 with timeout or truncated output is INCONCLUSIVE")
    void timeoutAndTruncationDoNotResolve() {
        job(4, null, "", payload(1));
        service.process(44L);
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.FAILED);
        assertThat(attempt.getResultSummary()).contains("INCONCLUSIVE");

        resetProcessForOpen();
        job(2, 0, "ordinary", payload(1), "TRUNCATED");
        service.process(44L);
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getResultSummary()).contains("INCONCLUSIVE");
        verify(stateEvents, never()).save(any());

        resetProcessForOpen();
        job(2, 0, "***\n***", payload(1), "MISSING");
        service.process(44L);
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getResultSummary()).contains("INCONCLUSIVE");
        verify(stateEvents, never()).save(any());
    }

    @Test
    void onlyCompleteCoverageCanReopenButIndependentPayloadIsAlwaysRecorded() {
        for (String output : List.of("ordinary", "***", "value *** [AGENT] Output exceeded limit",
                "[AGENT] Line truncated", "[SYSTEM] Output exceeded limit")) {
            for (String coverage : new String[]{"COMPLETE", "TRUNCATED", "MISSING", null}) {
                resetProcessForOpen();
                finding.setDisposition(HostSecurityDisposition.RESOLVED);
                job(2, 0, output, payload(0), coverage);
                service.process(44L);

                assertThat(attempt.getResultCode()).isZero();
                assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
                verify(observations).save(argThat(o -> o.getResultCode() == 0 && o.getEvidenceSummary().contains("verified")));
                if ("COMPLETE".equals(coverage)) {
                    assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.REOPENED);
                    verify(stateEvents).save(any());
                } else {
                    assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.RESOLVED);
                    assertThat(attempt.getResultSummary()).startsWith("INCONCLUSIVE");
                    verifyNoInteractions(stateEvents);
                }
            }
        }
    }

    @Test
    void onlyPayloadRetainedDoesNotEstablishCompleteOutput() {
        job(2, 0, null, payload(1), "MISSING");
        service.process(44L);
        assertThat(attempt.getResultCode()).isEqualTo(1);
        assertThat(attempt.getResultSummary()).startsWith("INCONCLUSIVE").contains("verified");
        verify(observations).save(argThat(o -> o.getResultCode() == 1));
        verifyNoInteractions(stateEvents);
    }

    @Test
    void successfulJobCannotBorrowAnUnfinishedOrDifferentReceipt() {
        record Receipt(int status, int exit, String payload) {}
        for (var receipt : new Receipt[]{null, new Receipt(3, 0, payload(0)),
                new Receipt(2, 1, payload(0)), new Receipt(2, 0, payload(1))}) {
            resetProcessForOpen();
            finding.setDisposition(HostSecurityDisposition.RESOLVED);
            String id = claimedJob();
            if (receipt != null) {
                result(id, receipt.status(), receipt.exit(), "ordinary", receipt.payload(), "COMPLETE");
            }
            finishJob(id, 2, 0, "ordinary", payload(0));
            service.process(44L);
            assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.RESOLVED);
            assertThat(attempt.getResultSummary()).startsWith("INCONCLUSIVE");
            verifyNoInteractions(stateEvents);
        }
    }

    @Test
    @DisplayName("invalid or null payload is INCONCLUSIVE with no disposition change")
    void invalidPayloadIsInconclusive() {
        job(2, 0, "ok", "{not json");
        service.process(44L);
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getResultCode()).isNull();
        assertThat(attempt.getResultSummary()).contains("INCONCLUSIVE");
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        verify(observations).save(any(HostSecurityObservation.class));
        verify(stateEvents, never()).save(any());

        resetProcessForOpen();
        job(2, 0, "ok", null);
        service.process(44L);
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getResultCode()).isNull();
        assertThat(attempt.getResultSummary()).contains("INCONCLUSIVE");
        verify(stateEvents, never()).save(any());
    }

    @Test
    @DisplayName("code 2 keeps the current disposition and records the observation")
    void codeTwoKeepsDisposition() {
        job(2, 0, "cannot decide", payload(2));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getResultCode()).isEqualTo(2);
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        verify(observations).save(argThat(observation -> observation.getResultCode() == 2));
        verify(stateEvents, never()).save(any());
    }

    @Test
    @DisplayName("a result from an older finding revision is LATE and never overwrites the user's decision")
    void lateResultPreservesUserDecision() {
        finding.setDisposition(HostSecurityDisposition.ACCEPTED);
        finding.setVersion(6L);
        finding.setAcceptedUntil(LocalDateTime.now().plusDays(30));
        job(2, 0, "not found", payload(1));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.ACCEPTED);
        assertThat(finding.getAcceptedUntil()).isNotNull();
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.LATE);
        ArgumentCaptor<HostSecurityObservation> observation = ArgumentCaptor.forClass(HostSecurityObservation.class);
        verify(observations).save(observation.capture());
        assertThat(observation.getValue().isLate()).isTrue();
        assertThat(observation.getValue().getFindingRevision()).isEqualTo(5L);
        verify(stateEvents, never()).save(any());
        verify(findings, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("a script hash or generation mismatch is CONFLICT and applies nothing")
    void conflictAppliesNothing() {
        job(2, 0, "not found", payload(1));
        finding.setGeneration(4L);
        attempt.setGeneration(4L);

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.CONFLICT);
        verifyNoInteractions(observations);
        verify(stateEvents, never()).save(any());
    }

    @Test
    void jobWithSameGenerationButDifferentTaskIsNotRecorded() {
        job(2, 0, "not found", payload(1));
        attempt.setTaskId("unrelated-task");

        service.process(44L);

        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.CONFLICT);
        assertThat(attempt.getResultCode()).isNull();
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        verifyNoInteractions(observations, stateEvents);
    }

    @Test
    @DisplayName("code 1 never silently changes a user's ACCEPTED decision")
    void acceptedDecisionIsPreserved() {
        finding.setDisposition(HostSecurityDisposition.ACCEPTED);
        finding.setAcceptedUntil(LocalDateTime.now().plusDays(10));
        job(2, 0, "not found", payload(1));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.ACCEPTED);
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        verify(stateEvents, never()).save(any());
    }

    @Test
    @DisplayName("an UNKNOWN job is never retried; only an H-2A late-reconciled result may apply")
    void unknownJobIsNotRetriedButLateResultCanApply() {
        String id = claimedJob();
        jdbc.update("UPDATE job_send_attempt SET state='UNKNOWN' WHERE job_id=?", id);
        jdbc.update("UPDATE job SET status=6 WHERE id=?", id);

        service.process(44L);

        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.UNKNOWN);
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.PENDING);
        assertThat(attempt.getResultCode()).isNull();
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        verifyNoInteractions(observations);
        verify(stateEvents, never()).save(any());

        // H-2A has already authenticated and reconciled the late terminal result; H-2B may
        // consume that payload, but never dispatch or retry the script.
        result(id, 2, 0, "not found", payload(1), "COMPLETE");
        finishJob(id, 2, 0, "not found", payload(1));
        service.process(44L);

        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.COMPLETED);
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        assertThat(attempt.getResultSummary()).contains("manually");
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
    }

    @Test
    @DisplayName("a rejected confirmation is terminal and applies no result")
    void rejectedConfirmationIsTerminal() {
        attempt.setExecutionState(HostSecurityScriptExecutionState.PREPARED);
        attempt.setTaskId("task-pending");
        attempt.setConfirmationId("confirmation-1");
        DispatchConfirmation confirmation = new DispatchConfirmation();
        confirmation.setId("confirmation-1");
        confirmation.setPendingTaskId("task-pending");
        confirmation.setStatus("rejected");
        when(confirmations.findById("confirmation-1")).thenReturn(Optional.of(confirmation));

        service.process(44L);

        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.FAILED);
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.REJECTED);
        verifyNoInteractions(observations);
        verifyNoInteractions(jdbc);
        verify(stateEvents, never()).save(any());
    }

    @Test
    @DisplayName("a pending confirmation is never bypassed; approval follows the existing task/job")
    void pendingConfirmationWaitsThenFollowsDispatchedTask() {
        attempt.setExecutionState(HostSecurityScriptExecutionState.PREPARED);
        attempt.setTaskId("task-pending");
        attempt.setJobId(null);
        attempt.setConfirmationId("confirmation-1");
        DispatchConfirmation pending = new DispatchConfirmation();
        pending.setId("confirmation-1");
        pending.setPendingTaskId("task-pending");
        pending.setStatus("pending");
        pending.setExpiresAt(LocalDateTime.now().plusMinutes(5));
        when(confirmations.findById("confirmation-1")).thenReturn(Optional.of(pending));

        service.process(44L);

        assertThat(attempt.getExecutionState()).isEqualTo(HostSecurityScriptExecutionState.PREPARED);
        verifyNoInteractions(observations);
        verifyNoInteractions(jdbc);

        pending.setStatus("approved");
        pending.setDispatchedTaskId("task-1");
        pending.setConsumedAt(LocalDateTime.now());
        job(2, 0, "not found", payload(1));
        service.process(44L);

        assertThat(attempt.getTaskId()).isEqualTo("task-1");
        assertThat(attempt.getApplyState()).isEqualTo(HostSecurityScriptApplyState.APPLIED);
        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
    }

    @Test
    @DisplayName("REMEDIATE code 1 records completion but does not auto-resolve")
    void remediationDoesNotResolve() {
        version.setKind(HostSecurityScriptKind.REMEDIATE);
        job(2, 0, "removed", payload(1));

        service.process(44L);

        assertThat(finding.getDisposition()).isEqualTo(HostSecurityDisposition.OPEN);
        assertThat(attempt.getResultSummary()).contains("verification required");
        verify(observations).save(any(HostSecurityObservation.class));
        verify(stateEvents, never()).save(any());
    }

    private void approvedConfirmation() {
        attempt.setExecutionState(HostSecurityScriptExecutionState.PREPARED);
        attempt.setTaskId("task-pending");
        attempt.setConfirmationId("confirmation-1");
        DispatchConfirmation confirmation = new DispatchConfirmation();
        confirmation.setId("confirmation-1");
        confirmation.setPendingTaskId("task-pending");
        confirmation.setStatus("approved");
        confirmation.setDispatchedTaskId("task-1");
        confirmation.setConsumedAt(LocalDateTime.now());
        when(confirmations.findById("confirmation-1")).thenReturn(Optional.of(confirmation));
    }

    private void resetProcessForOpen() {
        finding = finding(HostSecurityDisposition.OPEN, 5L);
        attempt = attempt(5L, HostSecurityScriptExecutionState.DISPATCHED);
        when(findings.lockById(100L)).thenReturn(Optional.of(finding));
        when(attempts.findById(44L)).thenReturn(Optional.of(attempt));
        when(attempts.lockById(44L)).thenReturn(Optional.of(attempt));
        clearInvocations(observations, stateEvents, findings);
    }

    private void resetProcessForAccepted() {
        finding = finding(HostSecurityDisposition.ACCEPTED, 5L);
        finding.setAcceptedUntil(LocalDateTime.now().plusDays(10));
        attempt = attempt(5L, HostSecurityScriptExecutionState.DISPATCHED);
        when(findings.lockById(100L)).thenReturn(Optional.of(finding));
        when(attempts.findById(44L)).thenReturn(Optional.of(attempt));
        when(attempts.lockById(44L)).thenReturn(Optional.of(attempt));
        clearInvocations(observations, stateEvents, findings);
    }

    private void job(int status, Integer exitCode, String output, String payload) {
        job(status, exitCode, output, payload, "COMPLETE");
    }

    private void job(int status, Integer exitCode, String output, String payload, String coverage) {
        String id = claimedJob();
        if (status != 5) result(id, status, exitCode, output, payload, coverage);
        finishJob(id, status, exitCode, output, payload);
    }

    private String claimedJob() {
        String task = "task-" + ++sequence;
        String id = "job-" + sequence;
        if (attempt.getExecutionState() == HostSecurityScriptExecutionState.DISPATCHED) {
            attempt.setTaskId(task);
            attempt.setJobId(id);
        }
        jdbc.update("INSERT INTO task(id,name,status,timeout_seconds) VALUES(?,'fixture',0,30)", task);
        new TaskTargetSnapshotRepository(jdbc).create(new TaskTargetSnapshot(task,
                List.of(new TaskTargetSnapshot.Target("host-1", 3))));
        jdbc.update("INSERT INTO job(id,task_id,agent_id,target_generation,status) VALUES(?,?,'host-1',3,0)", id, task);
        jdbc.update("""
                INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                    state,started_at,lease_until)
                VALUES(?,?,?,'host-1',3,'connection','BOUND','SEND_STARTED','2026-01-01 00:00:00','2026-01-01 00:00:30')
                """, id, "attempt-" + sequence, task);
        return id;
    }

    private void result(String id, int status, Integer exitCode, String output, String payload, String coverage) {
        jdbc.update("""
                UPDATE job_send_attempt SET state='RESULT',finished_at='2026-01-01 00:00:10',result_status=?,
                    result_exit_code=?,result_output=?,result_payload=?,result_coverage=? WHERE job_id=?
                """, status, exitCode, output, payload, coverage, id);
    }

    private void finishJob(String id, int status, Integer exitCode, String output, String payload) {
        jdbc.update("""
                UPDATE job SET status=?,exit_code=?,output=?,result_payload=?,finished_at='2026-01-01 00:00:10'
                WHERE id=?
                """, status, exitCode, output, payload, id);
    }

    private HostSecurityFinding finding(HostSecurityDisposition disposition, long revision) {
        HostSecurityFinding finding = new HostSecurityFinding();
        finding.setId(100L);
        finding.setAgentId("host-1");
        finding.setGeneration(3L);
        finding.setDisposition(disposition);
        finding.setVersion(revision);
        finding.setLastSeenAt(LocalDateTime.now());
        finding.setResolvedAt(disposition == HostSecurityDisposition.RESOLVED ? LocalDateTime.now() : null);
        return finding;
    }

    private HostSecurityScriptVersion version(HostSecurityScriptCoverage coverage,
                                              HostSecurityScriptKind kind, String content) {
        HostSecurityScriptVersion version = new HostSecurityScriptVersion();
        version.setId(31L);
        version.setFindingId(100L);
        version.setKind(kind);
        version.setCoverage(coverage);
        version.setVersion(1);
        version.setContent(content);
        version.setSha256(sha256(content));
        version.setActive(true);
        return version;
    }

    private HostSecurityScriptAttempt attempt(long revision, HostSecurityScriptExecutionState state) {
        HostSecurityScriptAttempt attempt = new HostSecurityScriptAttempt();
        attempt.setId(44L);
        attempt.setFindingId(100L);
        attempt.setFindingRevision(revision);
        attempt.setScriptVersionId(31L);
        attempt.setScriptSha256(sha256("id -u"));
        attempt.setAgentId("host-1");
        attempt.setGeneration(3L);
        attempt.setTaskId("task-1");
        attempt.setJobId("job-1");
        attempt.setExecutionState(state);
        attempt.setApplyState(HostSecurityScriptApplyState.PENDING);
        return attempt;
    }

    private static String payload(int code) {
        String result = switch (code) {
            case 0 -> "ISSUE_PRESENT";
            case 1 -> "ISSUE_NOT_FOUND";
            default -> "INCONCLUSIVE";
        };
        return "{\"schemaVersion\":1,\"resultCode\":" + code + ",\"result\":\"" + result
                + "\",\"summary\":\"verified\",\"evidence\":{}}";
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
