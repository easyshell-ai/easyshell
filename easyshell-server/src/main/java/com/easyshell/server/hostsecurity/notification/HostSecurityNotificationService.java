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
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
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
    private static final ObjectMapper RECEIPTS = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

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
            finish(row, actorId, new DeliveryReceipt(IN_APP_CHANNEL, PushOutcome.INVALID_TARGET, 0, Map.of()),
                    "actor_unavailable");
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
        PushOutcome outcome = written ? PushOutcome.DELIVERED : PushOutcome.PUSH_FAILED;
        finish(row, actorId, new DeliveryReceipt(IN_APP_CHANNEL, outcome, 1, Map.of(outcome, 1)),
                written ? null : "inapp_write_failed");
    }

    private void deliverExternal(HostSecurityNotificationEvent event, HostSecurityNotification row,
                                 String channel, Long actorId) {
        String message = externalMessage(event);
        ChannelMessageRouter.PushReceipt receipt;
        try {
            receipt = channels.pushMessageDetailed(channel, message);
        } catch (RuntimeException transport) {
            // The transport may already have sent before the exception surfaced.
            finish(row, actorId, DeliveryReceipt.unknown(channel), "transport_exception");
            return;
        }
        DeliveryReceipt result = DeliveryReceipt.external(channel, receipt);
        finish(row, actorId, result,
                result.outcome() == PushOutcome.DELIVERED ? null : "outcome=" + result.outcome().code());
    }

    private void finish(HostSecurityNotification row, Long actorId, DeliveryReceipt receipt, String error) {
        boolean attempted = receipt.outcome().attempted();
        row.setDeliveryReceiptJson(receipt.encode());
        row.setStatus(receipt.status());
        row.setAttempt(attempted ? 1 : 0);
        row.setSentAt(attempted ? LocalDateTime.now() : null);
        row.setLastError(error == null ? null : bound(sensitive.filter(error), MAX_ERROR));
        try {
            notifications.save(row);
        } catch (RuntimeException failure) {
            log.warn("Security notification result write failed id={} class={}",
                    row.getId(), failure.getClass().getSimpleName());
            return;
        }
        audit(actorId, "SECURITY_NOTIFICATION_RESULT", row,
                "channel=" + receipt.channel() + ";status=" + receipt.status() + ";outcome=" + receipt.outcome()
                        + ";targets=" + receipt.targets() + ";counts=" + receipt.counts(),
                receipt.state().toLowerCase(Locale.ROOT));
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

    /** Only the outcome histogram crosses the persistence boundary, never the router's target keys. */
    private record DeliveryReceipt(String channel, PushOutcome outcome, int targets, Map<PushOutcome, Integer> counts) {
        static DeliveryReceipt unknown(String channel) {
            return new DeliveryReceipt(channel, PushOutcome.UNKNOWN, 0, Map.of());
        }

        static DeliveryReceipt external(String channel, ChannelMessageRouter.PushReceipt receipt) {
            if (receipt == null || !receipt.consistent()) return unknown(channel);
            var counts = new EnumMap<PushOutcome, Integer>(PushOutcome.class);
            receipt.targets().values().forEach(value -> counts.merge(value, 1, Integer::sum));
            return new DeliveryReceipt(channel, receipt.outcome(), receipt.targets().size(), counts);
        }

        HostSecurityNotificationStatus status() {
            return switch (outcome) {
                case DELIVERED -> HostSecurityNotificationStatus.DELIVERED;
                case PUSH_FAILED -> HostSecurityNotificationStatus.FAILED;
                case CHANNEL_UNKNOWN, CHANNEL_NOT_RUNNING, NO_TARGETS, INVALID_TARGET, NOT_CONFIGURED,
                        INVALID_MESSAGE, AUTH_UNAVAILABLE -> HostSecurityNotificationStatus.SKIPPED;
                case UNKNOWN -> HostSecurityNotificationStatus.UNKNOWN;
            };
        }

        String state() {
            return outcome == PushOutcome.DELIVERED && counts.getOrDefault(PushOutcome.DELIVERED, 0) < targets
                    ? "PARTIAL" : status().name();
        }

        String encode() {
            try {
                return RECEIPTS.writeValueAsString(this);
            } catch (JsonProcessingException invalid) {
                throw new IllegalStateException("Invalid notification receipt", invalid);
            }
        }

        boolean matches(String storedChannel, String storedStatus, int attempt) {
            if (channel == null || !channel.equals(storedChannel) || outcome == null || counts == null
                    || !status().name().equals(storedStatus) || attempt != (outcome.attempted() ? 1 : 0)) return false;
            if (IN_APP_CHANNEL.equals(channel)) {
                return switch (outcome) {
                    case INVALID_TARGET -> targets == 0 && counts.isEmpty();
                    case DELIVERED, PUSH_FAILED -> targets == 1 && counts.equals(Map.of(outcome, 1));
                    default -> false;
                };
            }
            // Router precedence depends only on the distinct outcomes. Never expand untrusted totals.
            var distinct = new HashMap<String, PushOutcome>();
            long total = 0;
            for (var entry : counts.entrySet()) {
                if (entry.getValue() == null || entry.getValue() <= 0) return false;
                total += entry.getValue();
                distinct.put(entry.getKey().name(), entry.getKey());
            }
            return total == targets && new ChannelMessageRouter.PushReceipt(outcome, distinct).consistent();
        }
    }

    private static String recordedState(String channel, String status, int attempt, String payload) {
        if ("PENDING".equals(status)) return status;
        if (payload == null) {
            // Legacy in-app writes have one definitive result. An external acknowledgment only proves some delivery.
            if ("DELIVERED".equals(status) && (!IN_APP_CHANNEL.equals(channel) || attempt != 1)) return "UNKNOWN";
            return status;
        }
        if (payload.length() > 1024) return "UNKNOWN";
        try {
            var tree = RECEIPTS.readTree(payload);
            var receipt = RECEIPTS.treeToValue(tree, DeliveryReceipt.class);
            // Require the exact persisted types; Jackson also accepts coerced numbers and enum ordinals by default.
            if (receipt != null && receipt.matches(channel, status, attempt) && tree.equals(RECEIPTS.valueToTree(receipt))) {
                return receipt.state();
            }
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            // Invalid evidence affects this channel only; it is never a reason to send again.
        }
        return "UNKNOWN";
    }

    /** Read all channel facts for one scan in one query. Null means no notification rows exist. */
    public static String verifiedScanState(JdbcTemplate jdbc, Long scanId) {
        if (jdbc == null || scanId == null) return "UNKNOWN";
        Set<String> states = new HashSet<>();
        jdbc.query("""
                SELECT channel,status,attempt,delivery_receipt_json
                FROM host_security_notification WHERE scan_id=?
                """, rs -> {
            states.add(recordedState(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4)));
        }, scanId);
        if (states.isEmpty()) return null;
        if (states.contains("PENDING")) return "PENDING";
        if (states.contains("PARTIAL") || states.contains("DELIVERED") && states.size() > 1) return "PARTIAL";
        if (states.contains("DELIVERED")) return "DELIVERED";
        if (states.contains("UNKNOWN")) return "UNKNOWN";
        if (states.contains("FAILED")) return "FAILED";
        return "SKIPPED";
    }

    private void refreshScanState(Long scanId) {
        if (scanId == null) return;
        try {
            // The JDBC read needs the per-channel outcomes just written through JPA.
            notifications.flush();
            String state = verifiedScanState(jdbc, scanId);
            if (state == null) return;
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
