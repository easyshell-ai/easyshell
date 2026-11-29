package com.easyshell.server.security;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.AuditLogService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Installation-level gate for account administration.
 *
 * <p>Lite accounts are equal for business capabilities, but account creation, mutation and
 * password reset are installation operations. They require the deployment's private setup
 * token in {@value #HEADER}; the token is only ever read from the request header. Missing
 * deployment configuration is a 503, an invalid token is a 403, and too many failures from
 * one IP + account pair are a 429. The token value never enters audit details, exceptions,
 * URLs, or logs.</p>
 */
@Component
public class AccountAdminGuard {

    public static final String HEADER = "X-EasyShell-Setup-Token";

    private static final int MAX_CACHE_ENTRIES = 10_000;

    private final SetupTokenVerifier setupTokens;
    private final AuditLogService audit;
    private final Ticker ticker;

    @Value("${easyshell.account-admin.max-failures:10}")
    private int maxFailures = 10;
    @Value("${easyshell.account-admin.window-ms:60000}")
    private long windowMs = 60_000L;

    private volatile Cache<String, AttemptWindow> failureCache;

    @Autowired
    public AccountAdminGuard(SetupTokenVerifier setupTokens, AuditLogService audit) {
        this(setupTokens, audit, Ticker.systemTicker());
    }

    public AccountAdminGuard(SetupTokenVerifier setupTokens, AuditLogService audit, Ticker ticker) {
        this.setupTokens = setupTokens;
        this.audit = audit;
        this.ticker = ticker;
    }

    /**
     * Verifies the current account and the installation token. Must run before any account
     * administration read or mutation; a valid login alone is not sufficient.
     */
    public void require(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Long actorId = AuditUsers.id(auth);
        if (actorId == null) {
            throw new BusinessException(401, "请使用有效账号登录");
        }
        String ip = sourceIp(request);
        if (!setupTokens.isConfigured()) {
            throw new BusinessException(503, "部署者未配置账号管理凭据，请联系部署者设置 EASYSHELL_SETUP_TOKEN");
        }
        String key = key(ip, actorId);
        if (blocked(key)) {
            auditDenied(actorId, auth, ip, "throttled");
            throw new BusinessException(429, "账号管理凭据尝试过于频繁，请稍后再试");
        }
        String suppliedToken = request == null ? null : request.getHeader(HEADER);
        if (!setupTokens.matches(suppliedToken)) {
            recordFailure(key);
            auditDenied(actorId, auth, ip, "denied");
            throw new BusinessException(403, "安装凭据无效");
        }
        failureCache().invalidate(key);
    }

    private boolean blocked(String key) {
        AttemptWindow window = failureCache().getIfPresent(key);
        return window != null && window.blocked(ticker.read(), maxFailures);
    }

    private void recordFailure(String key) {
        long now = ticker.read();
        failureCache().asMap().compute(key, (ignored, existing) -> {
            AttemptWindow window = existing == null ? new AttemptWindow() : existing;
            window.fail(now, maxFailures, TimeUnit.MILLISECONDS.toNanos(Math.max(1, windowMs)));
            return window;
        });
    }

    private void auditDenied(Long actorId, Authentication auth, String ip, String result) {
        String safeIp = ip == null || ip.isBlank() ? "unknown" : ip;
        String detail = "actor=" + actorId + ", target=account-admin, ip=" + safeIp + ", result=" + result;
        audit.logSync(actorId, AuditUsers.name(auth), "ACCOUNT_ADMIN_DENIED", "user",
                null, detail, ip, "denied");
    }

    private Cache<String, AttemptWindow> failureCache() {
        Cache<String, AttemptWindow> current = failureCache;
        if (current == null) {
            synchronized (this) {
                current = failureCache;
                if (current == null) {
                    current = Caffeine.newBuilder()
                            .maximumSize(MAX_CACHE_ENTRIES)
                            .expireAfterWrite(Duration.ofMillis(Math.max(1, windowMs)))
                            .ticker(ticker)
                            .build();
                    failureCache = current;
                }
            }
        }
        return current;
    }

    private static String key(String ip, Long actorId) {
        return (ip == null || ip.isBlank() ? "unknown" : ip) + "|" + actorId;
    }

    private static String sourceIp(HttpServletRequest request) {
        return request == null ? null : request.getRemoteAddr();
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
            // After the lock elapses, start a fresh window instead of extending the block
            // forever with the same accumulated count.
            if (failures.get() >= maxFailures) {
                failures.set(0);
                blockedUntilNanos = 0;
            }
            return false;
        }
    }
}
