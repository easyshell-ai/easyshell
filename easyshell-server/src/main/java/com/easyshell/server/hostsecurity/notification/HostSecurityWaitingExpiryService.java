package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.service.AuditLogService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;

/**
 * Bounded poll for scheduled scans that ended a run with WAITING_INPUT. It never answers the
 * question, extends a confirmation or resumes the old intent. If the linked question,
 * confirmation or continuation is expired/cancelled/interrupted, the scan becomes PARTIAL and
 * the occurrence records WAITING_EXPIRED. The next cron may start a fresh scan; the old one is
 * never re-dispatched.
 *
 * <p>The poll is low frequency and only reads WAITING scans; it does not occupy a model or
 * execution thread.</p>
 */
@Slf4j
@Service
public class HostSecurityWaitingExpiryService {

    private final HostSecurityScanRepository scans;
    private final HostSecurityScanService scanService;
    private final AiScheduleOccurrenceService occurrences;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AuditLogService audit;

    public HostSecurityWaitingExpiryService(HostSecurityScanRepository scans,
                                            HostSecurityScanService scanService,
                                            AiScheduleOccurrenceService occurrences,
                                            JdbcTemplate jdbc,
                                            PlatformTransactionManager transactionManager,
                                            AuditLogService audit) {
        this.scans = scans;
        this.scanService = scanService;
        this.occurrences = occurrences;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.audit = audit;
    }

    @Scheduled(fixedDelayString = "${easyshell.host-security.waiting-expiry-poll-ms:30000}",
            initialDelayString = "${easyshell.host-security.waiting-expiry-initial-delay-ms:30000}")
    public void poll() {
        List<HostSecurityScan> waiting = scans.findTop50ByStatusOrderByUpdatedAtAsc(
                HostSecurityScanStatus.WAITING);
        for (HostSecurityScan scan : waiting) {
            try {
                expireIfOverdue(scan.getId());
            } catch (RuntimeException failure) {
                log.warn("Security waiting expiry failed scan={} class={}",
                        scan.getId(), failure.getClass().getSimpleName());
            }
        }
    }

    /** Returns true only when this call moved a WAITING scan to PARTIAL. */
    public boolean expireIfOverdue(Long scanId) {
        if (scanId == null) return false;
        Boolean expired = transactions.execute(status -> expireInTransaction(scanId));
        return Boolean.TRUE.equals(expired);
    }

    private boolean expireInTransaction(Long scanId) {
        HostSecurityScan scan = scans.findById(scanId).orElse(null);
        if (scan == null || scan.getStatus() != HostSecurityScanStatus.WAITING) return false;
        String reason = overdueReason(scan.getAiSessionId());
        if (reason == null) return false;

        scanService.closeScheduled(scanId, HostSecurityScanStatus.PARTIAL,
                "waiting-expired:" + reason, "waiting-expiry");
        if (scan.getOccurrenceId() != null) {
            occurrences.waitingExpiredScan(scan.getOccurrenceId(), reason);
        }
        try {
            audit.log(scan.getActorUserId(), null, "SECURITY_SCAN_WAITING_EXPIRED",
                    "host_security_scan", String.valueOf(scanId),
                    "occurrence=" + scan.getOccurrenceId() + ", reason=" + reason,
                    "waiting-expiry", "failure");
        } catch (RuntimeException auditFailure) {
            log.warn("Security waiting expiry audit failed scan={} class={}",
                    scanId, auditFailure.getClass().getSimpleName());
        }
        return true;
    }

    private String overdueReason(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return "NO_SESSION";
        ContinuationState continuation = jdbc.query(
                "SELECT state,wait_kind,wait_ref,expires_at FROM ai_chat_continuation "
                        + "WHERE session_id=? ORDER BY created_at DESC LIMIT 1",
                (rs, n) -> new ContinuationState(rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getTimestamp(4)),
                sessionId).stream().findFirst().orElse(null);
        if (continuation == null) {
            return activeRun(sessionId) ? null : "NO_ACTIVE_CONTINUATION";
        }
        String state = upper(continuation.state());
        if (!"WAITING".equals(state)) {
            if ("READY".equals(state) || "RESUMING".equals(state)) return null;
            return "CONTINUATION_" + state;
        }
        String waitKind = upper(continuation.waitKind());
        if ("RISK_CONFIRMATION".equals(waitKind)) {
            return confirmationExpiry(continuation.waitRef());
        }
        if (continuation.expiresAt() != null
                && !continuation.expiresAt().toLocalDateTime().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            return "QUESTION_EXPIRED";
        }
        if ("QUESTION".equals(waitKind) || "REPEATED_CALL".equals(waitKind)) {
            String questionState = jdbc.query(
                    "SELECT state FROM ai_chat_question WHERE id=?",
                    (rs, n) -> rs.getString(1), continuation.waitRef())
                    .stream().findFirst().orElse(null);
            if ("EXPIRED".equals(upper(questionState)) || "CANCELLED".equals(upper(questionState))) {
                return "QUESTION_" + upper(questionState);
            }
        }
        return null;
    }

    private String confirmationExpiry(String pendingTaskId) {
        ConfirmationState confirmation = jdbc.query(
                "SELECT status,expires_at FROM dispatch_confirmation WHERE pending_task_id=?",
                (rs, n) -> new ConfirmationState(rs.getString(1), rs.getTimestamp(2)),
                pendingTaskId).stream().findFirst().orElse(null);
        if (confirmation == null) return "CONFIRMATION_MISSING";
        String status = upper(confirmation.status());
        if ("EXPIRED".equals(status) || "REJECTED".equals(status) || "CANCELLED".equals(status)) {
            return "CONFIRMATION_" + status;
        }
        if ("PENDING".equals(status)) {
            if (confirmation.expiresAt() == null
                    || !confirmation.expiresAt().toLocalDateTime()
                    .isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
                return "CONFIRMATION_EXPIRED";
            }
            return null;
        }
        // approved means the existing dispatch/resume path owns completion; never expire it here.
        return "APPROVED".equals(status) ? null : "CONFIRMATION_" + status;
    }

    private boolean activeRun(String sessionId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_chat_run_snapshot WHERE session_id=? AND finished=FALSE",
                Integer.class, sessionId);
        return count != null && count > 0;
    }

    private static String upper(String value) {
        return value == null ? "" : value.toUpperCase(Locale.ROOT);
    }

    private record ContinuationState(String state, String waitKind, String waitRef, Timestamp expiresAt) {
    }

    private record ConfirmationState(String status, Timestamp expiresAt) {
    }
}
