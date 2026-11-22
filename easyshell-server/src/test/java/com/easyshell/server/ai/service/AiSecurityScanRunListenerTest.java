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

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@DisplayName("H-3 chat run end maps to scan and occurrence states")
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
        scan.setActiveSessionId("scan_5_7");
        scan.setOccurrenceId("occ-1");
        when(scans.findByActiveSessionId("scan_5_7")).thenReturn(Optional.of(scan));
    }

    @Test
    void waitingInputKeepsTheScheduleOccupied() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "WAITING_INPUT", false, true));

        verify(scanService).markWaiting(88L, "chat-event");
        verify(scanService, never()).closeScheduled(anyLong(), any(), anyString(), anyString());
        verify(occurrences).waitingScan("occ-1", "run-1");
    }

    @Test
    void completedClosesTheScanAndOccurrence() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "COMPLETED", false, false));

        verify(scanService).closeScheduled(88L, HostSecurityScanStatus.COMPLETED,
                "chat-run:COMPLETED", "chat-event");
        verify(occurrences).finishScan("occ-1", "COMPLETED", "run-1", "chat-run:COMPLETED");
    }

    @Test
    void failedAndUnknownNeverBecomeCompletedOrRetry() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "FAILED", false, false));
        verify(scanService).closeScheduled(88L, HostSecurityScanStatus.FAILED,
                "chat-run:FAILED", "chat-event");
        verify(occurrences).finishScan("occ-1", "FAILED", "run-1", "chat-run:FAILED");

        reset(scanService, occurrences);
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-2", "UNKNOWN", false, false));
        verify(scanService).closeScheduled(88L, HostSecurityScanStatus.FAILED,
                "chat-run:UNKNOWN", "chat-event");
        verify(occurrences).finishScan("occ-1", "FAILED", "run-2", "chat-run:UNKNOWN");
    }

    @Test
    void cancelledKeepsCancellation() {
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "CANCELLED", true, false));

        verify(scanService).closeScheduled(88L, HostSecurityScanStatus.CANCELLED,
                "chat-run:CANCELLED", "chat-event");
        verify(occurrences).finishScan("occ-1", "CANCELLED", "run-1", "chat-run:CANCELLED");
    }

    @Test
    void manualScanOrAlreadyTerminalScanIsIgnored() {
        scan.setScanType(HostSecurityScanType.MANUAL);
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "COMPLETED", false, false));
        verifyNoInteractions(scanService, occurrences);

        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        listener.onRunEnded(new ChatRunEndedEvent("scan_5_7", "run-1", "FAILED", false, false));
        verifyNoInteractions(scanService, occurrences);
    }
}
