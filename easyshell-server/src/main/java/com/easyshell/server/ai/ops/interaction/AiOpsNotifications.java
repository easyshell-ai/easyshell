package com.easyshell.server.ai.ops.interaction;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.NoticeEvent;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/** Delivery is separate from event processing. A channel with an uncertain receipt is not replayed. */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiOpsNotifications {
    private static final String IN_APP = "inapp";

    private final JdbcTemplate jdbc;
    private final ChatNotificationService chat;
    private final ChannelMessageRouter router;
    private final SystemConfigRepository config;
    private final SensitiveDataFilter secrets;

    public enum Kind {
        APPROVAL, QUESTION, FAILED, UNKNOWN, COMPLETED;

        public boolean actionRequired() {
            return this == APPROVAL || this == QUESTION;
        }

        static Kind of(NoticeEvent event) {
            return switch (event.eventCode()) {
                case OPS_APPROVAL_PENDING -> APPROVAL;
                case OPS_QUESTION_PENDING -> QUESTION;
                case OPS_START_FAILED, OPS_INVESTIGATION_INTERRUPTED, OPS_REPAIR_FAILED, OPS_REPAIR_NOT_VERIFIED -> FAILED;
                case OPS_REPAIR_UNKNOWN -> UNKNOWN;
                case OPS_REPAIR_VERIFIED -> COMPLETED;
                case MONITOR_FIRING, MONITOR_RECOVERED -> throw new IllegalArgumentException("Operations event required");
            };
        }
    }

    public record Notice(long incidentId, long actorId, String sessionId, NoticeEvent event,
                         String eventKey, String title, String body, List<String> channels) {
        public Notice {
            if (incidentId <= 0 || actorId <= 0 || eventKey == null || eventKey.isBlank() || eventKey.length() > 128) {
                throw new IllegalArgumentException("Stable operations event identity required");
            }
            Objects.requireNonNull(event, "Notification event required");
            channels = channels == null ? List.of() : List.copyOf(channels);
        }
    }

    /** Called while the originating incident transition is being persisted. */
    @Transactional
    public void queue(Notice notice) {
        Kind kind = Kind.of(notice.event());
        // A projection may predate deletion. Serialize actionable outbox writes with the transcript writer.
        if (kind.actionRequired() && jdbc.queryForList("""
                SELECT id FROM ai_chat_session WHERE id=? AND user_id=? FOR UPDATE
                """, String.class, notice.sessionId(), notice.actorId()).isEmpty()) return;
        var destinations = new LinkedHashSet<String>();
        destinations.add(IN_APP);
        notice.channels().stream().map(ChannelMessageRouter::normalizeChannelKey)
                .filter(channel -> !channel.isBlank() && channel.length() <= 32).limit(6)
                .forEach(destinations::add);
        String title = bound(secrets.filter(Objects.toString(notice.title(), "")), 200);
        String body = bound(secrets.filter(Objects.toString(notice.body(), "")), 500);
        String metadata = notice.event().encode("AI_OPS", secrets);
        for (String channel : destinations) {
            try {
                jdbc.update("""
                        INSERT INTO ai_ops_notice (incident_id,user_id,session_id,notice_type,event_key,
                            channel,title,body,event_json,state,created_at)
                        VALUES (?,?,?,?,?,?,?,?,?,'PENDING',?)
                        """, notice.incidentId(), notice.actorId(), notice.sessionId(), kind.name(),
                        notice.eventKey(), channel, title, body, metadata, utcNow());
            } catch (DuplicateKeyException existing) {
                // This event already has a durable delivery decision for this channel.
            }
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void deliverPending() {
        LocalDateTime stale = utcNow().minusMinutes(10);
        jdbc.update("UPDATE ai_ops_notice SET state='UNKNOWN' WHERE state='SENDING' AND channel<>'inapp' AND claimed_at<?", stale);
        jdbc.update("UPDATE ai_ops_notice SET state='PENDING' WHERE state='SENDING' AND channel='inapp' AND claimed_at<?", stale);
        List<Delivery> batch = jdbc.query("""
                SELECT id,incident_id,user_id,session_id,notice_type,channel,title,body,event_json
                FROM ai_ops_notice WHERE state='PENDING' ORDER BY id LIMIT 20
                """, (rs, row) -> new Delivery(rs.getLong("id"), rs.getLong("incident_id"), rs.getLong("user_id"),
                rs.getString("session_id"), Kind.valueOf(rs.getString("notice_type")), rs.getString("channel"),
                rs.getString("title"), rs.getString("body"), rs.getString("event_json")));
        batch.forEach(this::deliver);
    }

    private void deliver(Delivery delivery) {
        int claimed = jdbc.update("UPDATE ai_ops_notice SET state='SENDING',claimed_at=? WHERE id=? AND state='PENDING'",
                utcNow(), delivery.id());
        if (claimed != 1) return;
        String state;
        try {
            if (IN_APP.equals(delivery.channel())) {
                var event = NoticeEvent.decode(delivery.metadata(), "AI_OPS", secrets);
                if (event != null && Kind.of(event) != delivery.kind()) event = null;
                boolean written = chat.operationsNotice(delivery.userId(), delivery.sessionId(), delivery.incidentId(),
                        delivery.kind().actionRequired(), delivery.title(), delivery.body(), "ai-ops:" + delivery.id(), event);
                state = written ? "DELIVERED" : "FAILED";
            } else {
                var receipt = router.pushMessageDetailed(delivery.channel(), delivery.title() + "\n"
                        + delivery.body() + "\n" + destination(delivery));
                PushOutcome outcome = receipt == null || receipt.outcome() == null ? PushOutcome.UNKNOWN : receipt.outcome();
                state = switch (outcome) {
                    case DELIVERED -> "DELIVERED";
                    case PUSH_FAILED -> "FAILED";
                    case UNKNOWN -> "UNKNOWN";
                    default -> "SKIPPED";
                };
            }
        } catch (RuntimeException failure) {
            log.warn("AI_OPS_NOTIFICATION_FAILED delivery={} exceptionClass={}",
                    delivery.id(), failure.getClass().getSimpleName());
            state = IN_APP.equals(delivery.channel()) ? "FAILED" : "UNKNOWN";
        }
        jdbc.update("UPDATE ai_ops_notice SET state=? WHERE id=? AND state='SENDING'", state, delivery.id());
    }

    private String destination(Delivery delivery) {
        String path = delivery.kind().actionRequired() && delivery.sessionId() != null
                ? "/ai/chat?session=" + UriUtils.encodeQueryParam(delivery.sessionId(), StandardCharsets.UTF_8)
                : "/ai/inspection?tab=operations&incident=" + delivery.incidentId();
        return config.findByConfigKey("server.external-url").map(SystemConfig::getConfigValue)
                .filter(value -> !value.isBlank()).map(value -> value.replaceFirst("/+$", ""))
                .orElse("") + path;
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private static String bound(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private record Delivery(long id, long incidentId, long userId, String sessionId, Kind kind,
                            String channel, String title, String body, String metadata) {}
}
