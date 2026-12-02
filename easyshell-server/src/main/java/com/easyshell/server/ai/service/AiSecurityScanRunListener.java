package com.easyshell.server.ai.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Projects the authoritative chat turn onto the bound active scan (both SCHEDULED and MANUAL
 * investigations). The run-ended path is only a fallback for turns created before the turn
 * table existed; otherwise the turn change event drives this projection.
 *
 * <p>WAITING_APPROVAL/WAITING_QUESTION keep the scan and schedule occupied; terminal turns
 * close it. UNKNOWN is a possibly-executed failure and is never retried.</p>
 */
@Slf4j
@Component
public class AiSecurityScanRunListener {
    private final HostSecurityScanRepository scans;
    private final HostSecurityScanService scanService;
    private final AiScheduleOccurrenceService occurrences;
    private ChatTurnService chatTurns;

    public AiSecurityScanRunListener(HostSecurityScanRepository scans,
                                     HostSecurityScanService scanService,
                                     AiScheduleOccurrenceService occurrences) {
        this.scans = scans;
        this.scanService = scanService;
        this.occurrences = occurrences;
    }

    @Autowired(required = false)
    public void setChatTurns(ChatTurnService chatTurns) {
        this.chatTurns = chatTurns;
    }

    @EventListener
    public void onTurnChanged(ChatTurnChangedEvent event) {
        if (event == null || event.sessionId() == null) return;
        HostSecurityScanStatus target = map(event.status());
        if (target == null) return;
        try {
            if (target == HostSecurityScanStatus.RUNNING) {
                if (event.turnId() == null || event.turnId().isBlank()) return;
                Optional<HostSecurityScan> bound = scans.findByAiTurnId(event.turnId());
                if (bound.isPresent()) {
                    HostSecurityScan scan = bound.get();
                    scanService.markTurnRunning(scan.getId(), event.activeRunId(),
                            event.turnId(), "chat-event");
                    return;
                }
                // Continuing the conversation after a failed investigation resumes its most
                // recent failed manual scan. Pending/unstarted or scheduled scans never take
                // this path.
                scanService.resumeFromSession(event.sessionId(), event.activeRunId(),
                        event.turnId(), "chat-event");
                return;
            }
            scanFor(event.turnId(), event.sessionId(), event.activeRunId())
                    .ifPresent(scan -> project(scan, target, event.activeRunId(), event.turnId(),
                            reason(event.status(), event.lastError()), event.sessionId()));
        } catch (RuntimeException failure) {
            log.warn("Security scan turn projection failed session={} turn={} class={}",
                    event.sessionId(), event.turnId(), failure.getClass().getSimpleName());
        }
    }

    /** Fallback for runs admitted before turn persistence; a turn always wins when present. */
    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener
    public void onRunEnded(ChatRunEndedEvent event) {
        if (event == null || event.sessionId() == null || event.status() == null) return;
        ChatTurnService.Turn turn = null;
        if (chatTurns != null) {
            try {
                turn = chatTurns.findByRun(event.runId());
            } catch (RuntimeException unavailable) {
                turn = null;
            }
        }
        String status = turn == null ? event.status() : turn.status();
        HostSecurityScanStatus target = map(status);
        if (target == null) return;
        String turnId = turn == null ? null : turn.id();
        String reason = turn == null ? "chat-run:" + event.status()
                : reason(turn.status(), turn.lastError());
        try {
            Optional<HostSecurityScan> bound = turnId == null ? Optional.empty() : scans.findByAiTurnId(turnId);
            Optional<HostSecurityScan> scan = bound.isPresent() ? bound
                    : scans.findByActiveSessionId(event.sessionId()).filter(found -> projectableFallback(found, event.runId()));
            scan.ifPresent(found -> project(found, target, event.runId(), turnId, reason, event.sessionId()));
        } catch (RuntimeException failure) {
            log.warn("Security scan end projection failed session={} run={} class={}",
                    event.sessionId(), event.runId(), failure.getClass().getSimpleName());
        }
    }

    private Optional<HostSecurityScan> scanFor(String turnId, String sessionId, String runId) {
        if (turnId != null && !turnId.isBlank()) {
            Optional<HostSecurityScan> bound = scans.findByAiTurnId(turnId);
            if (bound.isPresent()) return bound;
        }
        return scans.findByActiveSessionId(sessionId).filter(scan -> projectableFallback(scan, runId));
    }

    /**
     * A manually admitted scan owns its PENDING row before a run starts. An unrelated chat in
     * the same session must not project that unused row; only an already-bound/started scan
     * or a scheduled scan (dedicated scheduler session) may use the session fallback.
     */
    private static boolean projectableFallback(HostSecurityScan scan, String runId) {
        if (scan.getAiRunId() != null && !scan.getAiRunId().isBlank()
                && runId != null && !runId.isBlank()) {
            return scan.getAiRunId().equals(runId);
        }
        if (scan.getScanType() == HostSecurityScanType.SCHEDULED) return true;
        return scan.getStatus() == HostSecurityScanStatus.RUNNING
                || scan.getStatus() == HostSecurityScanStatus.WAITING;
    }

    private static HostSecurityScanStatus map(String status) {
        if (status == null) return null;
        return switch (status) {
            case "RUNNING", "RESUMING" -> HostSecurityScanStatus.RUNNING;
            case "WAITING_APPROVAL", "WAITING_QUESTION", "WAITING_INPUT" -> HostSecurityScanStatus.WAITING;
            case "COMPLETED" -> HostSecurityScanStatus.COMPLETED;
            case "FAILED", "UNKNOWN", "INTERRUPTED" -> HostSecurityScanStatus.FAILED;
            case "CANCELLED" -> HostSecurityScanStatus.CANCELLED;
            default -> null;
        };
    }

    private void project(HostSecurityScan scan, HostSecurityScanStatus target, String runId,
                         String turnId, String reason, String sessionId) {
        if (scan.getStatus() != null && scan.getStatus().terminal()) return;
        if (target == HostSecurityScanStatus.WAITING) {
            scanService.markWaiting(scan.getId(), runId, turnId, "chat-event");
            if (scan.getOccurrenceId() != null) {
                occurrences.waitingScan(scan.getOccurrenceId(), runId);
            }
            return;
        }
        if (target == HostSecurityScanStatus.RUNNING) {
            // The scan start/reconcile paths already bind the attempt. A turn-level running
            // event must never resurrect a PENDING scan that was not explicitly started.
            return;
        }
        HostSecurityScan closed = scanService.closeScan(scan.getId(), target, runId, turnId, reason, "chat-event");
        if (scan.getOccurrenceId() != null) {
            // The scan service may downgrade COMPLETED to PARTIAL/FAILED after per-target
            // evidence validation. The scheduler must project the stored result, not the
            // chat turn's optimistic status.
            HostSecurityScanStatus actual = closed == null ? target : closed.getStatus();
            String occurrenceState = actual == HostSecurityScanStatus.COMPLETED ? "COMPLETED"
                    : actual == HostSecurityScanStatus.CANCELLED ? "CANCELLED" : "FAILED";
            String occurrenceReason = reason == null || reason.isBlank()
                    ? "chat-run:" + actual : reason;
            occurrences.finishScan(scan.getOccurrenceId(), occurrenceState, runId, occurrenceReason);
        }
    }

    private static String reason(String status, String lastError) {
        if (lastError != null && !lastError.isBlank()) return "chat-turn:" + lastError;
        return "chat-turn:" + status;
    }
}
