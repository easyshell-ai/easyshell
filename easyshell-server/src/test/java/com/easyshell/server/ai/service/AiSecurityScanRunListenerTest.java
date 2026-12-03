package com.easyshell.server.ai.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

@DisplayName("H-3 turn lifecycle maps to scan and occurrence states")
class AiSecurityScanRunListenerTest {
    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanService scanService = mock(HostSecurityScanService.class);
    private final AiScheduleOccurrenceService occurrences = mock(AiScheduleOccurrenceService.class);
    private final AiSecurityScanRunListener listener =
            new AiSecurityScanRunListener(scans, scanService, occurrences);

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
        when(scans.findByActiveSessionId("scan_5_7")).thenReturn(Optional.of(scan));
        when(scans.findByAiTurnId("turn-1")).thenReturn(Optional.of(scan));
    }

    @Test
    void waitingInputKeepsTheScheduleOccupied() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "WAITING_INPUT", false, true));

        verify(scanService).markWaiting(88L, "run-1", null, "chat-event");
        verify(scanService, never()).closeScan(anyLong(), any(), any(), any(), anyString(), anyString());
        verify(occurrences).waitingScan("occ-1", "run-1");
    }

    @Test
    void completedClosesTheScanAndOccurrence() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "COMPLETED", false, false));

        verify(scanService).closeScan(88L, HostSecurityScanStatus.COMPLETED, "run-1", null,
                "chat-run:COMPLETED", "chat-event");
        verify(occurrences).finishScan("occ-1", "COMPLETED", "run-1", "chat-run:COMPLETED");
    }

    @Test
    void occurrenceUsesTheScanServiceDowngradedTerminalStatus() {
        when(scanService.closeScan(88L, HostSecurityScanStatus.COMPLETED, "run-1", null,
                "chat-run:COMPLETED", "chat-event")).thenAnswer(invocation -> {
            scan.setStatus(HostSecurityScanStatus.FAILED);
            return scan;
        });

        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "COMPLETED", false, false));

        verify(occurrences).finishScan("occ-1", "FAILED", "run-1", "scan:FAILED");
    }

    @Test
    void partialInvestigationRemainsPartialInScheduleHistory() {
        when(scanService.closeScan(88L, HostSecurityScanStatus.COMPLETED, "run-1", null,
                "chat-run:COMPLETED", "chat-event")).thenAnswer(invocation -> {
            scan.setStatus(HostSecurityScanStatus.PARTIAL);
            return scan;
        });

        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "COMPLETED", false, false));

        verify(occurrences).finishScan("occ-1", "PARTIAL", "run-1", "scan:PARTIAL");
    }

    @Test
    void failedAndUnknownNeverBecomeCompletedOrRetry() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "FAILED", false, false));
        verify(scanService).closeScan(88L, HostSecurityScanStatus.FAILED, "run-1", null,
                "chat-run:FAILED", "chat-event");
        verify(occurrences).finishScan("occ-1", "FAILED", "run-1", "chat-run:FAILED");

        reset(scanService, occurrences);
        scan.setAiRunId("run-2");
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-2", "UNKNOWN", false, false));
        verify(scanService).closeScan(88L, HostSecurityScanStatus.FAILED, "run-2", null,
                "chat-run:UNKNOWN", "chat-event");
        verify(occurrences).finishScan("occ-1", "FAILED", "run-2", "chat-run:UNKNOWN");
    }

    @Test
    void cancelledKeepsCancellation() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "CANCELLED", true, false));

        verify(scanService).closeScan(88L, HostSecurityScanStatus.CANCELLED, "run-1", null,
                "chat-run:CANCELLED", "chat-event");
        verify(occurrences).finishScan("occ-1", "CANCELLED", "run-1", "chat-run:CANCELLED");
    }

    @Test
    void manualScanProjectsTurnLifecycleWithoutTouchingScheduleOccurrences() {
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setOccurrenceId(null);
        scan.setStatus(HostSecurityScanStatus.PENDING);

        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "scan_5_7",
                "WAITING_APPROVAL", "run-m1", "task-1", null, null));
        verify(scanService).markWaiting(88L, "run-m1", "turn-1", "chat-event");
        verifyNoInteractions(occurrences);

        reset(scanService);
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "scan_5_7",
                "COMPLETED", null, null, null, null));
        verify(scanService).closeScan(88L, HostSecurityScanStatus.COMPLETED, null, "turn-1",
                "chat-turn:COMPLETED", "chat-event");
        verifyNoInteractions(occurrences);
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
        when(scans.findByAiTurnId("turn-other")).thenReturn(Optional.empty());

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
    void runningTurnResumesTheMostRecentFailedManualScan() {
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setStatus(HostSecurityScanStatus.FAILED);
        when(scans.findByAiTurnId("turn-new")).thenReturn(Optional.empty());
        when(scanService.resumeFromSession("scan_5_7", "run-new", "turn-new", "chat-event"))
                .thenReturn(Optional.of(scan));

        listener.onTurnChanged(new ChatTurnChangedEvent("turn-new", "scan_5_7",
                "RUNNING", "run-new", null, null, null));

        verify(scanService).resumeFromSession("scan_5_7", "run-new", "turn-new", "chat-event");
        verify(scanService, never()).markTurnRunning(anyLong(), any(), any(), anyString());
    }

    @Test
    void runningTurnBoundToATurnOnlyMarksItRunning() {
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-1", "scan_5_7",
                "RUNNING", "run-1", null, null, null));

        verify(scanService).markTurnRunning(88L, "run-1", "turn-1", "chat-event");
        verify(scanService, never()).resumeFromSession(any(), any(), any(), any());
    }

    @Test
    void initialTurnUsesExactRunBindingBeforeSubscription() {
        when(scans.findByAiTurnId("turn-initial")).thenReturn(Optional.empty());
        listener.onTurnChanged(new ChatTurnChangedEvent("turn-initial", "scan_5_7",
                "RUNNING", "run-1", null, null, null));
        verify(scanService).markTurnRunning(88L, "run-1", "turn-initial", "chat-event");
        verify(scanService, never()).resumeFromSession(any(), any(), any(), any());
    }

    @Test
    void alreadyTerminalScanIsIgnored() {
        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "FAILED", false, false));
        verifyNoInteractions(scanService, occurrences);
    }
}
