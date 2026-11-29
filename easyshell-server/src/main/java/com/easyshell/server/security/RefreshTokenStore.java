package com.easyshell.server.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Server-side registry of the refresh tokens that are still valid.
 *
 * <p>Refresh tokens are rotated on every use: the presented token id must still exist, and it is
 * consumed atomically, which makes replay impossible. Database session generations are
 * the revocation authority; deletion is cleanup only. Issuance, rotation and account
 * mutation must hold the same user row lock until their transactions finish.
 */
@Slf4j
@Component
public class RefreshTokenStore {

    private static final String KEY_PREFIX = "easyshell:refresh:";

    private final StringRedisTemplate redisTemplate;

    public RefreshTokenStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void store(Long userId, String tokenId, Duration ttl) {
        if (userId == null || tokenId == null) {
            throw new IllegalArgumentException("userId and tokenId are required");
        }
        redisTemplate.opsForValue().set(key(userId, tokenId), "1", ttl);
    }

    /**
     * @return true when the token was still valid (and is now consumed)
     */
    public boolean consume(Long userId, String tokenId) {
        if (userId == null || tokenId == null) {
            return false;
        }
        return Boolean.TRUE.equals(redisTemplate.delete(key(userId, tokenId)));
    }

    /** Cleanup only; callers must first increment the generation under the user row lock. */
    public void revokeAllForUser(Long userId) {
        if (userId == null) {
            return;
        }
        int deleted = 0;
        List<String> batch = new ArrayList<>(500);
        try (Cursor<String> cursor = scan(userId)) {
            while (cursor.hasNext()) {
                batch.add(cursor.next());
                if (batch.size() >= 500) {
                    redisTemplate.delete(batch);
                    deleted += batch.size();
                    batch.clear();
                }
            }
        }
        if (!batch.isEmpty()) {
            redisTemplate.delete(batch);
            deleted += batch.size();
        }
        if (deleted > 0) {
            log.info("Revoked {} refresh tokens for user {}", deleted, userId);
        }
    }

    private Cursor<String> scan(Long userId) {
        return redisTemplate.scan(ScanOptions.scanOptions()
                .match(KEY_PREFIX + userId + ":*")
                .count(100)
                .build());
    }

    private String key(Long userId, String tokenId) {
        return KEY_PREFIX + userId + ":" + tokenId;
    }

    /** Visible for testing. */
    Set<String> keysFor(Long userId) {
        Set<String> keys = new HashSet<>();
        try (Cursor<String> cursor = scan(userId)) {
            while (cursor.hasNext()) {
                keys.add(cursor.next());
            }
        }
        return keys;
    }
}
