package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityEvidence;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@DisplayName("H-3 turn lifecycle maps to scan and occurrence states")
class AiSecurityScanRunListenerTest {
    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostSecurityScanService scanService = spy(new HostSecurityScanService(scans, targets,
            mock(HostIdentityService.class), mock(HostSecurityScanAdmissionWriter.class), new ObjectMapper(),
            mock(LiteUserAccess.class), mock(AuditLogService.class), mock(AiChatSessionRepository.class)));
    private final AiScheduleOccurrenceService occurrences = mock(AiScheduleOccurrenceService.class);
    private final AiSecurityScanRunListener listener =
            new AiSecurityScanRunListener(scans, scanService);

    private HostSecurityScan scan;

    @BeforeEach
    void setup() {
        scan = new HostSecurityScan();
        scan.setId(88L);
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setAiSessionId("scan_5_7");
        scan.setActiveSessionId("scan_5_7");
        scan.setAiRunId("run-1");
        scan.setOccurrenceId("occ-1");
        scanService.setOccurrences(occurrences);
        clearInvocations(scanService);
        when(scans.lockById(88L)).thenReturn(Optional.of(scan));
        when(scans.findBindingByActiveSessionId("scan_5_7")).thenAnswer(call ->
                Optional.of(new HostSecurityScanRepository.RunBinding(scan.getId(), scan.getActorUserId(),
                        scan.getAiSessionId(), scan.getActiveSessionId(), scan.getAiTurnId(), scan.getAiRunId(),
                        scan.getStatus())));
    }

    private void coverTarget() {
        var target = new HostSecurityScanTarget(88L, "host", 1L);
        when(targets.findByScanId(88L)).thenReturn(List.of(target));
        var evidence = mock(HostSecurityEvidence.class);
        when(evidence.evidence(scan, List.of(target))).thenReturn(
                List.of(new HostSecurityEvidence.Evidence("task", "job", target.getId())));
        scanService.setScopedEvidence(evidence);
    }

    @Test
    void waitingInputKeepsTheScheduleOccupied() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "WAITING_INPUT", false, true));

        verify(scanService).markWaiting(88L, "run-1", null, "chat-event");
        verify(scanService, never()).closeScan(anyLong(), any(), any(), any(), anyString(), anyString());
        verify(occurrences).waitingScan(scan);
        org.assertj.core.api.Assertions.assertThat(scan.getAiRunId()).isEqualTo("run-1");
    }

    @Test
    void completedClosesTheScanAndOccurrence() {
        coverTarget();
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "COMPLETED", false, false));

        verify(scanService).closeScan(88L, HostSecurityScanStatus.COMPLETED, "run-1", null,
                "chat-run:COMPLETED", "chat-event");
        verify(occurrences).finishScan(scan, HostSecurityScanStatus.COMPLETED, "run-1", null);
    }

    @Test
    void occurrenceUsesTheScanServiceDowngradedTerminalStatus() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "COMPLETED", false, false));

        verify(occurrences).finishScan(scan, HostSecurityScanStatus.FAILED, "run-1", "completion-without-target-evidence");
    }

    @Test
    void partialInvestigationRemainsPartialInScheduleHistory() {
        coverTarget();
        scan.setDefinitionSnapshotJson("{\"requiresAiSummary\":true}");

        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "COMPLETED", false, false));

        verify(occurrences).finishScan(scan, HostSecurityScanStatus.PARTIAL, "run-1", "completion-without-ai-summary");
    }

    @Test
    void failedAndUnknownNeverBecomeCompletedOrRetry() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "FAILED", false, false));
        verify(scanService).closeScan(88L, HostSecurityScanStatus.FAILED, "run-1", null,
                "chat-run:FAILED", "chat-event");
        verify(occurrences).finishScan(scan, HostSecurityScanStatus.FAILED, "run-1", "chat-run:FAILED");

        verify(scans).findBindingByActiveSessionId("scan_5_7");
        verify(scans, never()).findByActiveSessionId(anyString());
    }

    @Test
    void unknownClosesOnlyTheStillBoundAttempt() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-2", "UNKNOWN", false, false));
        verifyNoInteractions(scanService, occurrences);
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "UNKNOWN", false, false));
        verify(scanService).closeScan(88L, HostSecurityScanStatus.FAILED, "run-1", null,
                "chat-run:UNKNOWN", "chat-event");
        verify(occurrences).finishScan(scan, HostSecurityScanStatus.FAILED, "run-1", "chat-run:UNKNOWN");
    }

    @Test
    void cancelledKeepsCancellation() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "CANCELLED", true, false));

        verify(scanService).closeScan(88L, HostSecurityScanStatus.CANCELLED, "run-1", null,
                "chat-run:CANCELLED", "chat-event");
        verify(occurrences).finishScan(scan, HostSecurityScanStatus.CANCELLED, "run-1", "chat-run:CANCELLED");
    }

    @Test
    void manualScanProjectsTurnLifecycleWithoutTouchingScheduleOccurrences() {
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setOccurrenceId(null);
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setAiRunId("run-m1");

        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "scan_5_7",
                "WAITING_APPROVAL", "run-m1", "task-1", null, null));
        verify(scanService).markWaiting(88L, "run-m1", "turn-1", "chat-event");
        verifyNoInteractions(occurrences);

        reset(scanService);
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "scan_5_7",
                "COMPLETED", null, null, null, null));
        verify(scanService).closeScan(88L, HostSecurityScanStatus.COMPLETED, "run-m1", "turn-1",
                "chat-turn:COMPLETED", "chat-event");
        verifyNoInteractions(occurrences);
    }

    @Test
    void diagnosticTextCannotMakeAnOrdinaryPartialResultExpireAWait() {
        scanService.closeScan(88L, HostSecurityScanStatus.PARTIAL, "run-1", "waiting-expired:QUESTION_EXPIRED", "fixture");
        verify(occurrences).finishScan(scan, HostSecurityScanStatus.PARTIAL, "run-1", "waiting-expired:QUESTION_EXPIRED");
        verifyNoMoreInteractions(occurrences);
    }

    @Test
    void cancellationPreservesTheActualWaitExpiryCode() {
        scan.setAiTurnId("turn-1");
        scan.setStatus(HostSecurityScanStatus.WAITING);
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "scan_5_7",
                "CANCELLED", null, null, null, "WAIT_EXPIRED"));
        verify(occurrences).waitingExpiredScan(scan, "WAIT_EXPIRED");
        verifyNoMoreInteractions(occurrences);
    }

    @Test
    void turnStatusOverridesTheRawWaitingRunFlag() {
        ChatTurnService turns = mock(ChatTurnService.class);
        when(turns.findByRun("run-1")).thenReturn(new ChatTurnService.Turn("turn-1", "scan_5_7", 9L,
                "FAILED", null, null, null, "STALE",
                java.time.LocalDateTime.parse("2026-11-25T10:00:00"),
                java.time.LocalDateTime.parse("2026-11-25T10:00:00"),
                java.time.LocalDateTime.parse("2026-11-25T10:00:01")));
        listener.setChatTurns(turns);

        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "WAITING_INPUT", false, true));

        verify(scanService).closeScan(88L, HostSecurityScanStatus.FAILED, "run-1", "turn-1",
                "chat-turn:STALE", "chat-event");
        verify(scanService, never()).markWaiting(anyLong(), any(), any(), anyString());
    }

    @Test
    void anUnstartedManualScanIsNotClosedByAnUnrelatedSessionTurn() {
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setOccurrenceId(null);
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setAiRunId(null);

        listener.onTurnChanged(new ChatTurnChangedEvent("turn-other", "scan_5_7",
                "COMPLETED", null, null, null, null));

        verifyNoInteractions(scanService, occurrences);
    }

    @Test
    void scheduledScanWithoutAnExactRunBindingIgnoresUnrelatedRun() {
        scan.setAiRunId(null);
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-other", "COMPLETED", false, false));
        verifyNoInteractions(scanService, occurrences);
    }


    @Test
    void unrelatedRunningTurnCannotReviveAFailedManualScan() {
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setStatus(HostSecurityScanStatus.FAILED);
        scan.setActiveSessionId(null);
        scan.setAiTurnId("turn-1");

        listener.onTurnChanged(new ChatTurnChangedEvent("turn-new", "scan_5_7",
                "RUNNING", "run-new", null, null, null));
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "scan_5_7",
                "RESUMING", "run-1", null, null, null));

        verifyNoInteractions(scanService, occurrences, targets);
    }

    @Test
    void aRunOrTurnCannotBorrowAnotherSessionsBinding() {
        scan.setAiTurnId("turn-1");
        scan.setActorUserId(7L);
        var turns = mock(ChatTurnService.class);
        listener.setChatTurns(turns);
        when(turns.findByRun("run-1")).thenReturn(new ChatTurnService.Turn("turn-1", "other", 7L,
                "FAILED", null, null, null, null, null, null, null));
        listener.onRunEnded(new ChatRunEndedEvent("other", "run-1", "FAILED", false, false));
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "FAILED", false, false));
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "other",
                "COMPLETED", null, null, null, null));
        when(turns.findByRun("run-new")).thenReturn(new ChatTurnService.Turn("turn-1", "scan_5_7", 8L,
                "RUNNING", "run-new", null, null, null, null, null, null));
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "scan_5_7",
                "RUNNING", "run-new", null, null, null));
        verifyNoInteractions(scanService, occurrences, targets);
    }

    @Test
    void runningTurnBoundToATurnOnlyMarksItRunning() {
        scan.setAiTurnId("turn-1");
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "scan_5_7",
                "RUNNING", "run-1", null, null, null));

        verify(scanService).markTurnRunning(88L, "run-1", "turn-1", "chat-event");
    }

    @Test
    void initialTurnUsesExactRunBindingBeforeSubscription() {
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-initial", "scan_5_7",
                "RUNNING", "run-1", null, null, null));
        verify(scanService).markTurnRunning(88L, "run-1", "turn-initial", "chat-event");
    }

    @Test
    void alreadyTerminalScanIsIgnored() {
        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "FAILED", false, false));
        verifyNoInteractions(scanService, occurrences);
    }
}
