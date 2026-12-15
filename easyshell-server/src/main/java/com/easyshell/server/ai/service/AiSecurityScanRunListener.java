package com.easyshell.server.ai.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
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
    private ChatTurnService chatTurns;

    public AiSecurityScanRunListener(HostSecurityScanRepository scans,
                                     HostSecurityScanService scanService) {
        this.scans = scans;
        this.scanService = scanService;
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
                Optional<HostSecurityScan> bound = scanFor(event.turnId(), event.sessionId(), event.activeRunId());
                if (bound.isPresent()) {
                    HostSecurityScan scan = bound.get();
                    if (chatTurns != null && event.activeRunId() != null
                            && !event.activeRunId().equals(scan.getAiRunId())) {
                        // A replayed RUNNING event must not rewind a later attempt of this turn.
                        var active = chatTurns.findByRun(event.activeRunId());
                        if (active == null || !event.turnId().equals(active.id()) || active.waiting()) return;
                    }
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
                            reason(event.status(), event.lastError())));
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
            scan.ifPresent(found -> project(found, target, event.runId(), turnId, reason));
        } catch (RuntimeException failure) {
            log.warn("Security scan end projection failed session={} run={} class={}",
                    event.sessionId(), event.runId(), failure.getClass().getSimpleName());
        }
    }

    private Optional<HostSecurityScan> scanFor(String turnId, String sessionId, String runId) {
        if (turnId != null && !turnId.isBlank()) {
            Optional<HostSecurityScan> bound = scans.findByAiTurnId(turnId);
            if (bound.isPresent()) return bound.filter(scan -> sessionId.equals(scan.getAiSessionId()));
        }
        return scans.findByActiveSessionId(sessionId).filter(scan -> projectableFallback(scan, runId));
    }

    /** Initial admission binds the exact run before chat registers its turn. */
    private static boolean projectableFallback(HostSecurityScan scan, String runId) {
        return runId != null && runId.equals(scan.getAiRunId());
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
                         String turnId, String reason) {
        if (scan.getStatus() != null && scan.getStatus().terminal()) return;
        if (target == HostSecurityScanStatus.WAITING) {
            scanService.markWaiting(scan.getId(), runId, turnId, "chat-event");
            return;
        }
        if (target == HostSecurityScanStatus.RUNNING) {
            // The scan start/reconcile paths already bind the attempt. A turn-level running
            // event must never resurrect a PENDING scan that was not explicitly started.
            return;
        }
        // The question sweeper and turn reconciler close expired waits as chat cancellations.
        if (target == HostSecurityScanStatus.CANCELLED
                && ("chat-turn:QUESTION_EXPIRED".equals(reason) || "chat-turn:WAIT_EXPIRED".equals(reason))) {
            target = HostSecurityScanStatus.PARTIAL;
            reason = "waiting-expired:QUESTION_EXPIRED";
        }
        // Terminal turns clear active_run_id. Use the bound attempt for evidence and history.
        scanService.closeScan(scan.getId(), target, runId == null ? scan.getAiRunId() : runId,
                turnId, reason, "chat-event");
    }

    private static String reason(String status, String lastError) {
        if (lastError != null && !lastError.isBlank()) return "chat-turn:" + lastError;
        return "chat-turn:" + status;
    }
}
