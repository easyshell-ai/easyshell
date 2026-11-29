package com.easyshell.server.security;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Short-lived, single-use tickets for browser WebSocket handshakes.
 *
 * <p>Browsers cannot attach an Authorization header to a WebSocket, so the access token used to
 * live in the URL and leaked into proxy logs. A ticket is a random 32-byte value that is consumed
 * with Redis {@code GETDEL}, which makes replay impossible even while a proxy still records the
 * URL. The value is never logged.</p>
 */
@Component
public class WebSocketTicketStore {

    static final String KEY_PREFIX = "easyshell:ws-ticket:";
    static final Duration TICKET_TTL = Duration.ofSeconds(30);
    private static final int TICKET_BYTES = 32;
    private static final int TICKET_LENGTH = 43; // base64url without padding of 32 bytes
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern NUMERIC = Pattern.compile("-?\\d+");

    private final StringRedisTemplate redisTemplate;

    public WebSocketTicketStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public record TicketIdentity(Long userId, long sessionGeneration, Instant expiresAt) { }

    /** Issues a ticket bound to the user's current session generation and access-token expiry. */
    public String issue(Long userId, long sessionGeneration, Instant expiresAt) {
        if (userId == null || userId <= 0 || sessionGeneration < 0 || expiresAt == null) {
            throw new IllegalArgumentException("Invalid WebSocket ticket identity");
        }
        byte[] material = new byte[TICKET_BYTES];
        RANDOM.nextBytes(material);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(material);
        String value = userId + ":" + sessionGeneration + ":" + expiresAt.toEpochMilli();
        redisTemplate.opsForValue().set(KEY_PREFIX + ticket, value, TICKET_TTL);
        return ticket;
    }

    /**
     * Atomically reads and deletes the ticket. Missing, expired (Redis TTL), replayed and malformed
     * values all return empty; Redis failures propagate so the handshake can fail closed.
     */
    public Optional<TicketIdentity> consume(String ticket) {
        if (!hasTicketFormat(ticket)) {
            return Optional.empty();
        }
        String value = redisTemplate.opsForValue().getAndDelete(KEY_PREFIX + ticket);
        return parse(value);
    }

    private static boolean hasTicketFormat(String ticket) {
        if (ticket == null || ticket.length() != TICKET_LENGTH) {
            return false;
        }
        try {
            return Base64.getUrlDecoder().decode(ticket).length == TICKET_BYTES;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static Optional<TicketIdentity> parse(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String[] parts = value.split(":", -1);
        if (parts.length != 3
                || !NUMERIC.matcher(parts[0]).matches()
                || !NUMERIC.matcher(parts[1]).matches()
                || !NUMERIC.matcher(parts[2]).matches()) {
            return Optional.empty();
        }
        try {
            long userId = Long.parseLong(parts[0]);
            long generation = Long.parseLong(parts[1]);
            long expiresAtMillis = Long.parseLong(parts[2]);
            if (userId <= 0 || generation < 0 || expiresAtMillis <= 0) {
                return Optional.empty();
            }
            return Optional.of(new TicketIdentity(userId, generation, Instant.ofEpochMilli(expiresAtMillis)));
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }
}
