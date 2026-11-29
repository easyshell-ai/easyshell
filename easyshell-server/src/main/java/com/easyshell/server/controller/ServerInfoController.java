package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.vo.ServerInfoVO;
import com.easyshell.server.repository.SystemConfigRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.Locale;

/**
 * Reports the advertised server address used by install commands and agents.
 * This is not the listener or bind address; changing it does not move the server.
 */
@RestController
@RequestMapping("/api/v1/system")
@RequiredArgsConstructor
public class ServerInfoController {

    private final SystemConfigRepository configs;

    @Value("${easyshell.provision.server-url:}")
    private String environmentUrl;

    @GetMapping("/server-info")
    @PreAuthorize("hasRole('USER')")
    public R<ServerInfoVO> serverInfo() {
        String configured = configs.findByConfigKey("server.external-url")
                .map(config -> config.getConfigValue())
                .map(ServerInfoController::trimUrl)
                .filter(value -> !value.isBlank())
                .orElse(null);
        String environment = trimUrl(environmentUrl);
        String effective = configured != null ? configured : (environment.isBlank() ? null : environment);
        String source = configured != null ? "CONFIG" : (effective != null ? "ENV" : "NONE");
        return R.ok(new ServerInfoVO(configured, effective, source, secure(effective), localOnly(effective)));
    }

    private static String trimUrl(String value) {
        return value == null ? "" : value.trim().replaceAll("/+$", "");
    }

    private static boolean localOnly(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            String host = URI.create(value).getHost();
            return "127.0.0.1".equals(host) || "::1".equals(host) || "localhost".equalsIgnoreCase(host);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean secure(String value) {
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
}
