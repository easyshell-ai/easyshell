package com.easyshell.server.ai.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Projects existing chat run terminal facts onto the scheduled scan. This is the only status
 * transition path after a run starts; UNKNOWN is a possibly-executed failure and is never retried.
 */
@Slf4j
@Component
public class AiSecurityScanRunListener {
    private final HostSecurityScanRepository scans;
    private final HostSecurityScanService scanService;
    private final AiScheduleOccurrenceService occurrences;

    public AiSecurityScanRunListener(HostSecurityScanRepository scans,
                                     HostSecurityScanService scanService,
                                     AiScheduleOccurrenceService occurrences) {
        this.scans = scans;
        this.scanService = scanService;
        this.occurrences = occurrences;
    }

    @EventListener
    public void onRunEnded(ChatRunEndedEvent event) {
        if (event == null || event.sessionId() == null || event.status() == null) return;
        HostSecurityScanStatus target = switch (event.status()) {
            case "COMPLETED" -> HostSecurityScanStatus.COMPLETED;
            case "FAILED", "UNKNOWN" -> HostSecurityScanStatus.FAILED;
            case "CANCELLED" -> HostSecurityScanStatus.CANCELLED;
            case "WAITING_INPUT" -> HostSecurityScanStatus.WAITING;
            default -> null;
        };
        if (target == null) return;

        try {
            scans.findByActiveSessionId(event.sessionId()).ifPresent(scan -> project(scan, target, event));
        } catch (RuntimeException failure) {
            log.warn("Security scan end projection failed session={} run={} class={}",
                    event.sessionId(), event.runId(), failure.getClass().getSimpleName());
        }
    }

    private void project(HostSecurityScan scan, HostSecurityScanStatus target, ChatRunEndedEvent event) {
        if (scan.getScanType() != HostSecurityScanType.SCHEDULED) return;
        if (scan.getStatus() != null && scan.getStatus().terminal()) return;
        if (target == HostSecurityScanStatus.WAITING) {
            scanService.markWaiting(scan.getId(), "chat-event");
            if (scan.getOccurrenceId() != null) {
                occurrences.waitingScan(scan.getOccurrenceId(), event.runId());
            }
            return;
        }
        scanService.closeScheduled(scan.getId(), target, "chat-run:" + event.status(), "chat-event");
        if (scan.getOccurrenceId() != null) {
            String occurrenceState = target == HostSecurityScanStatus.COMPLETED ? "COMPLETED"
                    : target == HostSecurityScanStatus.CANCELLED ? "CANCELLED" : "FAILED";
            occurrences.finishScan(scan.getOccurrenceId(), occurrenceState, event.runId(),
                    "chat-run:" + event.status());
        }
    }
}
