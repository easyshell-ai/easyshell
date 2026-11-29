package com.easyshell.server.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded login throttle with two failure layers plus a global BCrypt concurrency gate.
 *
 * <p>Caffeine caps both caches at 10k entries, so an attacker cycling usernames or source
 * addresses cannot grow the map without bound. The account layer is keyed by
 * {@code username|ip}: one attacker cannot lock a shared account for everybody.
 */
@Component
public class LoginThrottle {

    private static final int MAX_CACHE_ENTRIES = 10_000;

    private final MeterRegistry metrics;
    private final Ticker ticker;

    @Value("${easyshell.auth.login.account-window-ms:300000}")
    private long accountWindowMs = 300_000L;
    @Value("${easyshell.auth.login.account-max-failures:10}")
    private int accountMaxFailures = 10;
    @Value("${easyshell.auth.login.account-lock-ms:60000}")
    private long accountLockMs = 60_000L;
    @Value("${easyshell.auth.login.source-window-ms:300000}")
    private long sourceWindowMs = 300_000L;
    @Value("${easyshell.auth.login.source-max-failures:50}")
    private int sourceMaxFailures = 50;
    @Value("${easyshell.auth.login.source-lock-ms:300000}")
    private long sourceLockMs = 300_000L;
    @Value("${easyshell.auth.login.bcrypt-concurrency:4}")
    private int bcryptConcurrency = 4;
    @Value("${easyshell.auth.login.bcrypt-wait-ms:2000}")
    private long bcryptWaitMs = 2_000L;

    private volatile Cache<String, AttemptWindow> accountCache;
    private volatile Cache<String, AttemptWindow> sourceCache;
    private volatile Semaphore bcryptPermits;

    @org.springframework.beans.factory.annotation.Autowired
    public LoginThrottle(MeterRegistry metrics) {
        this(metrics, Ticker.systemTicker());
    }

    public LoginThrottle(MeterRegistry metrics, Ticker ticker) {
        this.metrics = metrics;
        this.ticker = ticker;
    }

    /** Returns the throttled layer, or null when the attempt may proceed. */
    public String blockedLayer(String username, String sourceIp) {
        if (blocked(sourceCache(), sourceKey(sourceIp), sourceMaxFailures)) {
            recordThrottled("source");
            return "source";
        }
        if (blocked(accountCache(), accountKey(username, sourceIp), accountMaxFailures)) {
            recordThrottled("account");
            return "account";
        }
        return null;
    }

    public void recordFailure(String username, String sourceIp) {
        long now = ticker.read();
        accountCache().asMap().compute(accountKey(username, sourceIp), (key, existing) -> {
            AttemptWindow window = existing == null ? new AttemptWindow() : existing;
            window.fail(now, accountMaxFailures, millisToNanos(accountLockMs));
            return window;
        });
        sourceCache().asMap().compute(sourceKey(sourceIp), (key, existing) -> {
            AttemptWindow window = existing == null ? new AttemptWindow() : existing;
            window.fail(now, sourceMaxFailures, millisToNanos(sourceLockMs));
            return window;
        });
    }

    /** Success clears only this account+source bucket, never the source-wide counter. */
    public void recordSuccess(String username, String sourceIp) {
        accountCache().invalidate(accountKey(username, sourceIp));
    }

    public boolean tryAcquirePasswordCheck() {
        try {
            return bcryptPermits().tryAcquire(Math.max(0, bcryptWaitMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void releasePasswordCheck() {
        bcryptPermits().release();
    }

    public void recordThrottled(String layer) {
        metrics.counter("easyshell.auth.login.throttled", "layer", layer).increment();
    }

    private boolean blocked(Cache<String, AttemptWindow> cache, String key, int maxFailures) {
        AttemptWindow window = cache.getIfPresent(key);
        return window != null && window.blocked(ticker.read(), maxFailures);
    }

    private Cache<String, AttemptWindow> accountCache() {
        Cache<String, AttemptWindow> current = accountCache;
        if (current == null) {
            synchronized (this) {
                current = accountCache;
                if (current == null) {
                    current = buildCache(Math.max(1, accountWindowMs));
                    accountCache = current;
                }
            }
        }
        return current;
    }

    private Cache<String, AttemptWindow> sourceCache() {
        Cache<String, AttemptWindow> current = sourceCache;
        if (current == null) {
            synchronized (this) {
                current = sourceCache;
                if (current == null) {
                    current = buildCache(Math.max(1, sourceWindowMs));
                    sourceCache = current;
                }
            }
        }
        return current;
    }

    private Semaphore bcryptPermits() {
        Semaphore current = bcryptPermits;
        if (current == null) {
            synchronized (this) {
                current = bcryptPermits;
                if (current == null) {
                    current = new Semaphore(Math.max(1, bcryptConcurrency));
                    bcryptPermits = current;
                }
            }
        }
        return current;
    }

    private Cache<String, AttemptWindow> buildCache(long windowMs) {
        return Caffeine.newBuilder()
                .maximumSize(MAX_CACHE_ENTRIES)
                .expireAfterWrite(Duration.ofMillis(windowMs))
                .ticker(ticker)
                .build();
    }

    private static String accountKey(String username, String sourceIp) {
        return (username == null ? "" : username) + "|" + sourceKey(sourceIp);
    }

    private static String sourceKey(String sourceIp) {
        return sourceIp == null || sourceIp.isBlank() ? "unknown" : sourceIp;
    }

    private static long millisToNanos(long millis) {
        return TimeUnit.MILLISECONDS.toNanos(Math.max(0, millis));
    }

    private static final class AttemptWindow {
        private final AtomicInteger failures = new AtomicInteger();
        private volatile long blockedUntilNanos;

        synchronized void fail(long nowNanos, int maxFailures, long lockNanos) {
            int count = failures.incrementAndGet();
            if (count >= maxFailures) {
                blockedUntilNanos = nowNanos + lockNanos;
            }
        }

        synchronized boolean blocked(long nowNanos, int maxFailures) {
            if (blockedUntilNanos > nowNanos) {
                return true;
            }
            // Once the lock period has elapsed, start a fresh count instead of extending it
            // forever from the same fixed window.
            if (failures.get() >= maxFailures) {
                failures.set(0);
                blockedUntilNanos = 0;
            }
            return false;
        }
    }
}
