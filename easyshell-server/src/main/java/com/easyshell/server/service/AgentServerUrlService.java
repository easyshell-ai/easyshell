package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.SystemConfigRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;

/**
 * The single advertised address used by install commands and Agents. This is never the
 * listener address. An empty value means "not configured"; callers must fail with an
 * actionable error instead of silently substituting a loopback URL.
 */
@Service
public class AgentServerUrlService {

    private final SystemConfigRepository configs;
    private final String environmentUrl;

    public AgentServerUrlService(SystemConfigRepository configs,
            @Value("${easyshell.provision.server-url:}") String environmentUrl) {
        this.configs = configs;
        this.environmentUrl = environmentUrl;
    }

    public Optional<String> resolve() {
        String configured = configs.findByConfigKey("server.external-url")
                .map(config -> config.getConfigValue())
                .map(AgentServerUrlService::trimUrl)
                .filter(value -> !value.isBlank())
                .orElse(null);
        String environment = trimUrl(environmentUrl);
        String effective = configured != null ? configured : (environment.isBlank() ? null : environment);
        if (effective == null) return Optional.empty();
        validateOrigin(effective);
        return Optional.of(effective);
    }

    public String requireForInstall() {
        return resolve().orElseThrow(() -> new BusinessException(503,
                "SERVER_URL_NOT_CONFIGURED: set server.external-url or PROVISION_SERVER_URL before generating install commands"));
    }

    public static String trimUrl(String value) {
        return value == null ? "" : value.trim().replaceAll("/+$", "");
    }

    public static boolean isSecureOrigin(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ("https".equals(scheme)) return true;
            if (!"http".equals(scheme)) return false;
            String host = uri.getHost();
            return "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public static boolean isPlainHttp(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            URI uri = URI.create(value);
            return "http".equalsIgnoreCase(uri.getScheme());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /** Validates an absolute HTTP(S) origin: no userinfo, query, fragment or non-empty path. */
    public static void validateOrigin(String value) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(503, "SERVER_URL_NOT_CONFIGURED");
        }
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!("http".equals(scheme) || "https".equals(scheme))
                    || uri.getHost() == null || uri.getHost().isBlank()
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) {
                throw new BusinessException(400, "INVALID_SERVER_URL");
            }
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "INVALID_SERVER_URL");
        }
    }
}
