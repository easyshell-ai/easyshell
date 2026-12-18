package com.easyshell.server.ai.channel;

import com.easyshell.server.ai.channel.ChannelMessageRouter.PushReceipt;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static cn.hutool.crypto.digest.DigestUtil.sha256Hex;

/** Only the original claimant may send. Neither retries nor reads can continue a partially delivered batch. */
@Service
public class NotificationDeliveries {
    public static final List<String> CHANNELS = List.of("telegram", "discord", "dingtalk", "slack", "feishu", "wechat-work");
    public record Request(String message, List<String> channels) {}
    public record Channel(String channel, PushOutcome outcome, boolean partial, Map<String, PushOutcome> targets) {}
    public record Receipt(List<Channel> channels) {}

    private final JdbcTemplate jdbc;
    private final ChannelMessageRouter router;
    private final SensitiveDataFilter filter;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    public NotificationDeliveries(JdbcTemplate jdbc, ChannelMessageRouter router, SensitiveDataFilter filter,
                                  LiteUserAccess users, ObjectMapper json, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.router = router;
        this.filter = filter;
        this.users = users;
        this.json = json;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(propagation = Propagation.NEVER)
    public Receipt submit(long actor, String key, Request request) {
        return deliver(actor, keyDigest(key), request, null);
    }

    /** A chat invocation cannot collide with an API-supplied idempotency key. */
    @Transactional(propagation = Propagation.NEVER)
    public Receipt submitReviewed(long actor, String invocation, String message, String channel, String revision) {
        if (revision == null || revision.isBlank() || !revision.equals(router.destinationRevision(channel))) {
            throw BusinessException.coded(409, "NOTIFICATION_DESTINATION_CHANGED");
        }
        return deliver(actor, sha256Hex("chat\0" + keyDigest(invocation)), new Request(message, List.of(channel)), revision);
    }

    private Receipt deliver(long actor, String id, Request request, String revision) {
        users.requireActive(actor);
        if (request == null || request.message() == null || request.message().isBlank() || request.message().length() > 4096
                || request.channels() == null || request.channels().isEmpty() || request.channels().size() > CHANNELS.size()) {
            throw BusinessException.coded(400, "NOTIFICATION_INVALID_REQUEST");
        }
        var channels = request.channels().stream().map(ChannelMessageRouter::normalizeChannelKey).distinct().sorted().toList();
        if (!CHANNELS.containsAll(channels)) throw BusinessException.coded(400, "NOTIFICATION_INVALID_CHANNEL");
        String scope = String.join(",", channels);
        String digest = sha256Hex(scope + '\0' + request.message());
        String body = filter.filter(request.message());
        if (revision != null && !body.equals(request.message())) throw BusinessException.coded(409, "NOTIFICATION_MESSAGE_CHANGED");
        try {
            transaction.executeWithoutResult(tx -> {
                jdbc.update("""
                        INSERT INTO ai_notification_delivery(actor_id,key_digest,request_digest,channels) VALUES(?,?,?,?)
                        """, actor, id, digest, scope);
                jdbc.batchUpdate("INSERT INTO ai_notification_channel(actor_id,key_digest,channel_key) VALUES(?,?,?)",
                        channels.stream().map(channel -> new Object[]{actor, id, channel}).toList());
            });
        } catch (DuplicateKeyException replay) {
            return read(actor, id, digest);
        }
        try {
            for (var channel : channels) send(actor, id, channel, body, revision);
        } catch (RuntimeException interrupted) {
            // The claim is durable. A later interruption cannot reject an earlier platform acknowledgement.
            throw BusinessException.coded(503, "NOTIFICATION_DELIVERY_UNCERTAIN");
        }
        return read(actor, id, digest);
    }

    private void send(long actor, String id, String channel, String body, String revision) {
        // Commit uncertainty before crossing the platform boundary. Never hold a transaction across network I/O.
        if (jdbc.update("""
                UPDATE ai_notification_channel SET state='UNKNOWN'
                WHERE actor_id=? AND key_digest=? AND channel_key=? AND state='PENDING'
                """, actor, id, channel) != 1) throw BusinessException.coded(409, "NOTIFICATION_STATE_CHANGED");
        users.requireActive(actor);
        PushReceipt result;
        try {
            result = revision == null ? router.pushMessageDetailed(channel, body)
                    : router.pushMessageDetailed(channel, body, revision);
        } catch (RuntimeException uncertain) {
            return;
        }
        if (result == null || !result.consistent()) return;
        try {
            String payload = json.writeValueAsString(result);
            if (jdbc.update("""
                    UPDATE ai_notification_channel SET state='RECORDED',receipt_json=?
                    WHERE actor_id=? AND key_digest=? AND channel_key=? AND state='UNKNOWN' AND receipt_json IS NULL
                    """, payload, actor, id, channel) != 1) throw BusinessException.coded(409, "NOTIFICATION_STATE_CHANGED");
        } catch (JsonProcessingException invalid) {
            throw BusinessException.coded(500, "NOTIFICATION_RECEIPT_UNAVAILABLE");
        }
    }

    public Receipt lookup(long actor, String key) {
        users.requireActive(actor);
        return read(actor, keyDigest(key), null);
    }

    private Receipt read(long actor, String id, String expected) {
        return jdbc.query("""
                SELECT d.request_digest,d.channels,c.channel_key,c.state,c.receipt_json
                FROM ai_notification_delivery d LEFT JOIN ai_notification_channel c
                  ON c.actor_id=d.actor_id AND c.key_digest=d.key_digest
                WHERE d.actor_id=? AND d.key_digest=? ORDER BY c.channel_key
                """, rs -> {
            if (!rs.next()) throw BusinessException.coded(404, "NOTIFICATION_NOT_FOUND");
            if (expected != null && !expected.equals(rs.getString(1))) throw BusinessException.coded(409, "NOTIFICATION_KEY_CONFLICT");
            String scope = rs.getString(2);
            var results = new ArrayList<Channel>();
            do {
                String key = rs.getString(3);
                if (key == null || !CHANNELS.contains(key)) throw BusinessException.coded(500, "NOTIFICATION_RECEIPT_UNAVAILABLE");
                var receipt = recorded(rs.getString(4), rs.getString(5));
                results.add(new Channel(key, receipt.outcome(), receipt.partial(), receipt.targets()));
            } while (rs.next());
            if (!String.join(",", results.stream().map(Channel::channel).toList()).equals(scope)) {
                throw BusinessException.coded(500, "NOTIFICATION_RECEIPT_UNAVAILABLE");
            }
            return new Receipt(List.copyOf(results));
        }, actor, id);
    }

    private PushReceipt recorded(String state, String payload) {
        if ("RECORDED".equals(state) && payload != null) {
            try {
                var receipt = json.readValue(payload, PushReceipt.class);
                if (receipt != null && receipt.consistent()) return receipt;
            } catch (JsonProcessingException invalid) {
                // A damaged receipt does not make a previously attempted notification safe to resend.
            }
        }
        return new PushReceipt(PushOutcome.UNKNOWN, Map.of());
    }

    private static String keyDigest(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{16,128}")) throw BusinessException.coded(400, "NOTIFICATION_KEY_INVALID");
        return sha256Hex(key);
    }
}
