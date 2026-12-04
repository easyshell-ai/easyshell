package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.service.AgentBootstrapArtifacts;
import com.easyshell.server.service.AgentBootstrapService;
import com.easyshell.server.service.AgentInstallScript;
import com.easyshell.server.service.AgentServerUrlService;
import com.easyshell.server.service.provision.HostAgentArtifacts;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

/**
 * Permit-all bootstrap endpoints. Every request must present the one-time token in
 * {@code X-EasyShell-Bootstrap}; tokens never appear in URLs and responses are no-store.
 */
@RestController
@RequestMapping("/api/v1/agent/bootstrap")
@RequiredArgsConstructor
public class AgentBootstrapController {

    private final AgentBootstrapService bootstrap;
    private final AgentBootstrapArtifacts artifacts;
    private final AgentServerUrlService serverUrls;

    @GetMapping(value = "/migration-proof", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<byte[]> migrationProof(@RequestParam String id) {
        return migrationText(bootstrap.migrationProof(id));
    }

    @GetMapping(value = "/migration-status", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<byte[]> migrationStatus(@RequestHeader(name = AgentBootstrapService.TOKEN_HEADER) String token) {
        return migrationText(bootstrap.migrationStatusForInstaller(token));
    }

    @PostMapping(value = "/migration-failed", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<byte[]> migrationFailed(@RequestHeader(name = AgentBootstrapService.TOKEN_HEADER) String token,
            @RequestParam(defaultValue = "false") boolean settled) {
        return migrationText(bootstrap.failMigrationFromInstaller(token, settled));
    }

    private static ResponseEntity<byte[]> migrationText(String value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.TEXT_PLAIN)
                .body(value.getBytes(StandardCharsets.US_ASCII));
    }

    @GetMapping(value = "/install.sh", produces = "text/x-shellscript;charset=UTF-8")
    public ResponseEntity<byte[]> installScript(
            @RequestHeader(name = AgentBootstrapService.TOKEN_HEADER, required = false) String token) {
        bootstrap.requireWaitingSession(token);
        String baseUrl = serverUrls.requireForInstall();
        byte[] body = AgentInstallScript.render(baseUrl, token).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType("text/x-shellscript;charset=UTF-8"))
                .contentLength(body.length)
                .body(body);
    }

    @GetMapping("/config")
    public R<AgentBootstrapService.BootstrapConfig> config(
            @RequestHeader(name = AgentBootstrapService.TOKEN_HEADER, required = false) String token,
            @RequestParam(name = "arch", required = false) String arch,
            jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader(HttpHeaders.PRAGMA, "no-cache");
        response.setHeader("X-Content-Type-Options", "nosniff");
        return R.ok(bootstrap.bootstrapConfig(token, arch));
    }

    @PostMapping("/complete")
    public R<Void> complete(@RequestHeader(name = AgentBootstrapService.TOKEN_HEADER, required = false) String token,
                            @RequestHeader(name = "X-EasyShell-Binary-Sha256", required = false) String binary,
                            @RequestHeader(name = "X-EasyShell-Config-Sha256", required = false) String config,
                            @RequestHeader(name = "X-EasyShell-Unit-Sha256", required = false) String unit,
                            HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        bootstrap.recordInstallerVerification(token, new AgentBootstrapService.InstallerHashes(binary, config, unit));
        return R.ok();
    }

    @GetMapping("/artifact")
    public ResponseEntity<byte[]> artifact(
            @RequestHeader(name = AgentBootstrapService.TOKEN_HEADER, required = false) String token,
            @RequestParam(name = "arch", required = false) String arch) {
        bootstrap.requireWaitingSession(token);
        String normalized = arch == null || arch.isBlank() ? "amd64" : arch.trim().toLowerCase(java.util.Locale.ROOT);
        HostAgentArtifacts.Binary binary = artifacts.load(normalized);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("X-Content-Type-Options", "nosniff")
                .header("X-Artifact-SHA256", binary.sha256())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=easyshell-agent-linux-" + normalized)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(binary.bytes().length)
                .body(binary.bytes());
    }
}
