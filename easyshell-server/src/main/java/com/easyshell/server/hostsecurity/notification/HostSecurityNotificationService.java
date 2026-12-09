package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.hostsecurity.entity.HostSecurityNotification;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityNotificationStatus;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.repository.HostSecurityNotificationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Routes one committed business event to policy-approved channels. It never scans, never calls
 * the model and never re-dispatches Shell. Durable rows are inserted before a push; a replay
 * hits the (dedupe_key, channel) unique key and is skipped.
 *
 * <p>Outcome mapping follows the existing transport semantics: DELIVERED is the only success,
 * PUSH_FAILED is FAILED, misconfigured/absent channels are SKIPPED, and UNKNOWN remains UNKNOWN
 * so a possibly-sent message is never automatically retried.</p>
 */
@Slf4j
@Service
public class HostSecurityNotificationService {
    static final String IN_APP_CHANNEL = "inapp";
    private static final int MAX_SUMMARY = 240;
    private static final int MAX_MESSAGE = 800;
    private static final int MAX_ERROR = 500;

    private final HostSecurityNotificationRepository notifications;
    private final HostSecurityScanRepository scans;
    private final HostSecurityNotificationPolicyResolver policies;
    private final ChannelMessageRouter channels;
    private final ChatNotificationService chatNotifications;
    private final SensitiveDataFilter sensitive;
    private final AuditLogService audit;
    private final LiteUserAccess users;
    private final JdbcTemplate jdbc;

    public HostSecurityNotificationService(HostSecurityNotificationRepository notifications,
                                           HostSecurityScanRepository scans,
                                           HostSecurityNotificationPolicyResolver policies,
                                           ChannelMessageRouter channels,
                                           ChatNotificationService chatNotifications,
                                           SensitiveDataFilter sensitive,
                                           AuditLogService audit,
                                           LiteUserAccess users,
                                           JdbcTemplate jdbc) {
        this.notifications = notifications;
        this.scans = scans;
        this.policies = policies;
        this.channels = channels;
        this.chatNotifications = chatNotifications;
        this.sensitive = sensitive;
        this.audit = audit;
        this.users = users;
        this.jdbc = jdbc;
    }

    /**
     * Always runs in its own transaction. The AFTER_COMMIT listener has no usable business
     * transaction (the original is already committed), so joining it would fail with
     * InvalidDataAccessApiUsageException. REQUIRES_NEW also guarantees a notification failure
     * can never roll back the committed finding/scan.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void deliver(HostSecurityNotificationEvent event) {
        if (event == null || event.severity() == null) return;
        String eventType = event.eventType() == null ? ""
                : event.eventType().trim().toUpperCase(Locale.ROOT);
        if (!HostSecurityNotificationEvent.POLICY_EVENTS.contains(eventType)) return;
        if (event.eventId() == null || event.eventId().isBlank()
                || event.dedupeKey() == null || event.dedupeKey().isBlank()) return;

        HostSecurityScan scan = event.scanId() == null ? null
                : scans.findById(event.scanId()).orElse(null);
        HostSecurityNotificationPolicy policy = policies.resolve(event);
        Set<String> targetChannels = policy.channelsFor(event.severity(), eventType);
        if (targetChannels.isEmpty()) return;

        Long actorId = scan != null && scan.getActorUserId() != null
                ? scan.getActorUserId() : event.actorUserId();
        for (String channel : targetChannels.stream().map(ChannelMessageRouter::normalizeChannelKey).distinct().toList()) {
            try {
                deliverChannel(event, eventType, scan, actorId, channel);
            } catch (RuntimeException failure) {
                // A channel must never make the event listener fail the committed business work.
                log.warn("Security notification channel failed event={} channel={} class={}",
                        event.eventId(), channel, failure.getClass().getSimpleName());
            }
        }
        refreshScanState(event.scanId());
    }

    private void deliverChannel(HostSecurityNotificationEvent event, String eventType,
                                HostSecurityScan scan, Long actorId, String channel) {
        HostSecurityNotification row = insert(event, eventType, channel);
        if (row == null) return;

        audit(actorId, "SECURITY_NOTIFICATION_SUBMIT", row,
                "event=" + event.eventId() + ";type=" + eventType
                        + ";severity=" + event.severity() + ";channel=" + channel, "success");

        if (IN_APP_CHANNEL.equals(channel)) {
            deliverInApp(event, scan, actorId, row);
            return;
        }
        deliverExternal(event, row, channel, actorId);
    }

    private HostSecurityNotification insert(HostSecurityNotificationEvent event, String eventType,
                                            String channel) {
        String normalizedChannel = bound(channel.toLowerCase(Locale.ROOT), 32);
        String dedupeKey = bound(event.dedupeKey(), 191);
        if (notifications.findByDedupeKeyAndChannel(dedupeKey, normalizedChannel).isPresent()) {
            // Replay before the unique-key race: leave the existing fact untouched.
            return null;
        }
        HostSecurityNotification row = new HostSecurityNotification();
        row.setEventId(bound(event.eventId(), 128));
        row.setScanId(event.scanId());
        row.setFindingId(event.findingId());
        row.setSeverity(event.severity());
        row.setEventType(bound(eventType, 32));
        row.setChannel(normalizedChannel);
        row.setDedupeKey(dedupeKey);
        row.setStatus(HostSecurityNotificationStatus.PENDING);
        row.setAttempt(0);
        try {
            return notifications.saveAndFlush(row);
        } catch (DataIntegrityViolationException duplicate) {
            // Concurrent replay: the existing fact is authoritative.
            return null;
        }
    }

    private void deliverInApp(HostSecurityNotificationEvent event, HostSecurityScan scan,
                              Long actorId, HostSecurityNotification row) {
        if (actorId == null || actorId <= 0) {
            finish(row, HostSecurityNotificationStatus.SKIPPED, null, "actor_unavailable", false);
            audit(actorId, "SECURITY_NOTIFICATION_RESULT", row, "channel=inapp;status=SKIPPED", "skipped");
            return;
        }
        String title = "主机安全提醒";
        String body = externalMessage(event);
        String dedupe = "security:" + bound(event.eventId(), 180);
        boolean written;
        try {
            written = chatNotifications.securityEvent(actorId,
                    scan == null ? null : scan.getAiSessionId(), title, body, dedupe);
        } catch (RuntimeException failure) {
            written = false;
        }
        HostSecurityNotificationStatus status = written
                ? HostSecurityNotificationStatus.DELIVERED : HostSecurityNotificationStatus.FAILED;
        finish(row, status, LocalDateTime.now(), written ? null : "inapp_write_failed", true);
        audit(actorId, "SECURITY_NOTIFICATION_RESULT", row,
                "channel=inapp;status=" + status, written ? "delivered" : "failed");
    }

    private void deliverExternal(HostSecurityNotificationEvent event, HostSecurityNotification row,
                                 String channel, Long actorId) {
        String message = externalMessage(event);
        ChannelMessageRouter.PushReceipt receipt;
        try {
            receipt = channels.pushMessageDetailed(channel, message);
        } catch (RuntimeException transport) {
            // The transport may already have sent before the exception surfaced.
            finish(row, HostSecurityNotificationStatus.UNKNOWN, LocalDateTime.now(),
                    "transport_exception", true);
            audit(actorId, "SECURITY_NOTIFICATION_RESULT", row,
                    "channel=" + channel + ";status=UNKNOWN;outcome=exception", "unknown");
            return;
        }
        PushOutcome outcome = receipt == null || receipt.outcome() == null
                ? PushOutcome.UNKNOWN : receipt.outcome();
        HostSecurityNotificationStatus status = switch (outcome) {
            case DELIVERED -> HostSecurityNotificationStatus.DELIVERED;
            case PUSH_FAILED -> HostSecurityNotificationStatus.FAILED;
            case CHANNEL_UNKNOWN, CHANNEL_NOT_RUNNING, NO_TARGETS, INVALID_TARGET, NOT_CONFIGURED,
                    INVALID_MESSAGE, AUTH_UNAVAILABLE ->
                    HostSecurityNotificationStatus.SKIPPED;
            case UNKNOWN -> HostSecurityNotificationStatus.UNKNOWN;
        };
        boolean attempted = outcome.attempted();
        String targets = targetSummary(receipt);
        boolean partial = receipt != null && receipt.partial();
        String error = switch (status) {
            case DELIVERED -> partial ? "partial;" + targets : null;
            case FAILED, UNKNOWN -> "outcome=" + outcome.code() + ";" + targets;
            default -> "outcome=" + outcome.code();
        };
        finish(row, status, attempted ? LocalDateTime.now() : null, error, attempted);
        String result = switch (status) {
            case DELIVERED -> "delivered";
            case FAILED -> "failed";
            case UNKNOWN -> "unknown";
            case SKIPPED -> "skipped";
            case PENDING -> "pending";
        };
        audit(actorId, "SECURITY_NOTIFICATION_RESULT", row,
                "channel=" + channel + ";status=" + status + ";outcome=" + outcome + ";" + targets, result);
    }

    private void finish(HostSecurityNotification row, HostSecurityNotificationStatus status,
                        LocalDateTime sentAt, String error, boolean attempted) {
        row.setStatus(status);
        row.setAttempt(attempted ? 1 : 0);
        row.setSentAt(sentAt);
        row.setLastError(error == null ? null : bound(sensitive.filter(error), MAX_ERROR));
        try {
            notifications.save(row);
        } catch (RuntimeException failure) {
            log.warn("Security notification result write failed id={} class={}",
                    row.getId(), failure.getClass().getSimpleName());
        }
    }

    private void audit(Long actorId, String action, HostSecurityNotification row,
                       String detail, String result) {
        try {
            String username = "system";
            if (actorId != null && actorId > 0) {
                try { username = users.requireActive(actorId).getUsername(); }
                catch (RuntimeException unavailable) { username = "account:" + actorId; }
            }
            audit.log(actorId, username, action, "host_security_notification",
                    row.getId() == null ? row.getEventId() : String.valueOf(row.getId()),
                    bound(detail, 1000), null, result);
        } catch (RuntimeException auditFailure) {
            log.warn("Security notification audit failed event={} class={}",
                    row.getEventId(), auditFailure.getClass().getSimpleName());
        }
    }

    String externalMessage(HostSecurityNotificationEvent event) {
        StringBuilder text = new StringBuilder("【EasyShell 主机安全】");
        text.append('\n').append(label(event.eventType())).append('\n');
        text.append("级别: ").append(event.severity()).append('\n');
        String summary = sensitive.filter(event.summary() == null ? "" : event.summary())
                .replaceAll("\\s+", " ").trim();
        if (!summary.isEmpty()) text.append("摘要: ").append(bound(summary, MAX_SUMMARY)).append('\n');
        if (event.scanId() != null) text.append("扫描: #").append(event.scanId()).append('\n');
        text.append("请登录 EasyShell 查看详情。");
        return bound(sensitive.filter(text.toString()), MAX_MESSAGE);
    }

    private static String label(String eventType) {
        if (eventType == null) return "安全事件";
        return switch (eventType) {
            case HostSecurityNotificationEvent.FINDING_NEW -> "新增风险";
            case HostSecurityNotificationEvent.FINDING_REOPENED -> "风险复发";
            case HostSecurityNotificationEvent.NEEDS_REVIEW -> "风险需复核";
            case HostSecurityNotificationEvent.SCAN_FAILED -> "扫描失败";
            case HostSecurityNotificationEvent.SCAN_PARTIAL -> "扫描部分完成";
            default -> "安全事件";
        };
    }

    private static String targetSummary(ChannelMessageRouter.PushReceipt receipt) {
        if (receipt == null || receipt.targets() == null || receipt.targets().isEmpty()) {
            return "targets=0";
        }
        int delivered = 0;
        int unknown = 0;
        int rejected = 0;
        for (PushOutcome outcome : receipt.targets().values()) {
            if (outcome == PushOutcome.DELIVERED) delivered++;
            else if (outcome == PushOutcome.UNKNOWN) unknown++;
            else if (outcome == PushOutcome.PUSH_FAILED) rejected++;
        }
        // Only counts and stable outcome names, never webhook URLs or destination credentials.
        return "targets=" + receipt.targets().size() + ";delivered=" + delivered
                + ";failed=" + rejected + ";unknown=" + unknown;
    }

    /**
     * Best-effort read model for the scan detail. It aggregates durable facts only; it never
     * converts UNKNOWN into FAILED and never triggers a retry. A missing scan row is ignored.
     */
    private void refreshScanState(Long scanId) {
        if (scanId == null) return;
        try {
            // The JDBC read needs the per-channel outcomes just written through JPA.
            notifications.flush();
            List<String> statuses = jdbc.queryForList(
                    """
                    SELECT CASE WHEN status='DELIVERED' AND last_error LIKE 'partial;%'
                           THEN 'PARTIAL' ELSE status END
                    FROM host_security_notification WHERE scan_id=?
                    """, String.class, scanId);
            if (statuses.isEmpty()) return;
            String state;
            if (statuses.contains("PENDING")) state = "PENDING";
            else if (statuses.contains("PARTIAL")
                    || statuses.contains("DELIVERED") && (statuses.contains("FAILED") || statuses.contains("UNKNOWN")))
                state = "PARTIAL";
            else if (statuses.contains("DELIVERED")) state = "DELIVERED";
            else if (statuses.contains("UNKNOWN")) state = "UNKNOWN";
            else if (statuses.contains("FAILED")) state = "FAILED";
            else state = "SKIPPED";
            jdbc.update("UPDATE host_security_scan SET notification_state=? WHERE id=?", state, scanId);
        } catch (RuntimeException failure) {
            log.warn("Security scan notification state refresh failed scan={} class={}",
                    scanId, failure.getClass().getSimpleName());
        }
    }

    private static String bound(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
