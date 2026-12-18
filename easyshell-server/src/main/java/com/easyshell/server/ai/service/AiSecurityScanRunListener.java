package com.easyshell.server.ai.service;

import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository.RunBinding;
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
                // A new conversation turn is never authority to reopen a terminal investigation.
                var scan = scanFor(event.turnId(), event.sessionId(), event.activeRunId()).orElse(null);
                if (scan == null || event.activeRunId() == null) return;
                if (!event.activeRunId().equals(scan.aiRunId())) {
                    // Only the current successor of this very same actor's turn may advance a wait.
                    var active = chatTurns == null ? null : chatTurns.findByRun(event.activeRunId());
                    if (active == null || !event.turnId().equals(active.id()) || active.waiting() || active.terminal()
                            || !event.activeRunId().equals(active.activeRunId())
                            || !event.sessionId().equals(active.sessionId())
                            || !scan.actorUserId().equals(active.userId())) return;
                }
                scanService.markTurnRunning(scan.id(), event.activeRunId(), event.turnId(), "chat-event");
                return;
            }
            scanFor(event.turnId(), event.sessionId(), event.activeRunId())
                    .ifPresent(scan -> project(scan, target, event.activeRunId(), event.turnId(),
                            event.status(), event.lastError()));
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
        if (turn != null && !event.sessionId().equals(turn.sessionId())) return;
        String status = turn == null ? event.status() : turn.status();
        HostSecurityScanStatus target = map(status);
        if (target == null) return;
        String turnId = turn == null ? null : turn.id();
        String errorCode = turn == null ? null : turn.lastError();
        try {
            scanFor(turnId, event.sessionId(), event.runId())
                    .ifPresent(found -> project(found, target, event.runId(), turnId, status, errorCode));
        } catch (RuntimeException failure) {
            log.warn("Security scan end projection failed session={} run={} class={}",
                    event.sessionId(), event.runId(), failure.getClass().getSimpleName());
        }
    }

    private Optional<RunBinding> scanFor(String turnId, String sessionId, String runId) {
        return scans.findBindingByActiveSessionId(sessionId)
                .filter(scan -> sessionId.equals(scan.aiSessionId()) && sessionId.equals(scan.activeSessionId())
                        && !scan.status().terminal())
                .filter(scan -> {
                    if (turnId != null && scan.aiTurnId() != null) {
                        return !turnId.isBlank() && turnId.equals(scan.aiTurnId());
                    }
                    // Older admissions may have only a run binding.
                    return runId != null && !runId.isBlank() && runId.equals(scan.aiRunId());
                });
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

    private void project(RunBinding scan, HostSecurityScanStatus target, String runId,
                         String turnId, String status, String errorCode) {
        if (target == HostSecurityScanStatus.WAITING) {
            scanService.markWaiting(scan.id(), runId, turnId, "chat-event");
            return;
        }
        if (target == HostSecurityScanStatus.RUNNING) {
            // The scan start/reconcile paths already bind the attempt. A turn-level running
            // event must never resurrect a PENDING scan that was not explicitly started.
            return;
        }
        // Terminal turns clear active_run_id. Use the bound attempt for evidence and history.
        String attempt = runId == null ? scan.aiRunId() : runId;
        if (target == HostSecurityScanStatus.CANCELLED
                && ("QUESTION_EXPIRED".equals(errorCode) || "WAIT_EXPIRED".equals(errorCode))) {
            scanService.expireWait(scan.id(), attempt, turnId, errorCode, "chat-event");
            return;
        }
        String reason = turnId == null ? "chat-run:" + status
                : "chat-turn:" + (errorCode == null || errorCode.isBlank() ? status : errorCode);
        scanService.closeScan(scan.id(), target, attempt, turnId, reason, "chat-event");
    }
}
