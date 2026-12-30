package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.service.OfficialReleaseService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/system/version")
public class VersionController {

    private final OfficialReleaseService officialRelease;

    @Value("${easyshell.version:2.0.11}")
    private String version;

    public VersionController(OfficialReleaseService officialRelease) {
        this.officialRelease = officialRelease;
    }

    @GetMapping
    public R<Map<String, String>> getVersion() {
        String normalized = version.startsWith("v") || version.startsWith("V")
                ? version.substring(1) : version;
        return R.ok(Map.of(
                "version", version,
                "agentVersion", normalized
        ));
    }

    @GetMapping("/latest")
    @PreAuthorize("hasRole('USER')")
    public R<Map<String, String>> getLatestVersion() {
        return officialRelease.latestVersion()
                .map(latest -> R.ok(Map.of("version", latest)))
                .orElseGet(() -> R.fail(503, "Stable release information is unavailable"));
    }
}
