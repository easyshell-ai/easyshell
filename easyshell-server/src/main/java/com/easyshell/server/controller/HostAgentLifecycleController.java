package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.AgentBootstrapService;
import com.easyshell.server.service.AgentConfigService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.ManagedHostLifecycleService;
import com.easyshell.server.service.ReviewedHost;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import com.easyshell.server.model.dto.GenerationDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Agent lifecycle operations: manual install commands, reinstall, mode switch, connection
 * migration and per-host Agent configuration. Host power actions are deliberately not here.
 */
@RestController
@RequestMapping("/api/v1/host")
@RequiredArgsConstructor
public class HostAgentLifecycleController {

    private final AgentBootstrapService bootstrap;
    private final AgentConfigService agentConfig;
    private final HostAclService hostAcl;
    private final ManagedHostLifecycleService managedLifecycle;
    private final HostProvisionAttempts attempts;

    @PostMapping("/{agentId}/recovery-command")
    @PreAuthorize("hasRole('USER')")
    public R<AgentBootstrapService.Created> recoveryCommand(@PathVariable String agentId,
            @RequestBody(required = false) ReinstallRequest request, @CurrentUser ActiveUser actor,
            HttpServletResponse response) {
        noStore(response);
        requireHost(actor.id(), agentId);
        if (request == null || !Boolean.TRUE.equals(request.confirm())) {
            throw new BusinessException(400, "EXPLICIT_CONFIRMATION_REQUIRED");
        }
        return R.ok(bootstrap.createRecovery(agentId, actor.id(), actor.username()));
    }

    @PostMapping("/{agentId}/reinstall-attempt")
    @PreAuthorize("hasRole('USER')")
    public R<ReinstallResult> queueReinstall(@PathVariable String agentId,
            @RequestBody(required = false) ReinstallRequest request, @CurrentUser ActiveUser actor,
            HttpServletResponse response) {
        requireReinstallConfirmation(agentId, request, actor, response);
        Long credentialId = attempts.reinstallCredentialForAgent(agentId);
        if (credentialId == null) {
            return R.ok(new ReinstallResult(null, bootstrap.createReinstall(agentId, actor.id(), actor.username())));
        }
        var confirmation = attempts.prepareConfirmation(credentialId, "REINSTALL");
        var ticket = new ReinstallTicket(attempts.consumeConfirmation(credentialId, confirmation.id()), credentialId);
        return R.ok(new ReinstallResult(ticket, null));
    }

    /** Older clients can display a command, but cannot follow a managed attempt ticket. */
    @PostMapping("/{agentId}/reinstall")
    @PreAuthorize("hasRole('USER')")
    public R<AgentBootstrapService.Created> reinstall(@PathVariable String agentId,
            @RequestBody(required = false) ReinstallRequest request, @CurrentUser ActiveUser actor,
            HttpServletResponse response) {
        requireReinstallConfirmation(agentId, request, actor, response);
        // The bootstrap service checks for a managed installation under the identity lock.
        return R.ok(bootstrap.createReinstall(agentId, actor.id(), actor.username()));
    }

    private void requireReinstallConfirmation(String agentId, ReinstallRequest request, ActiveUser actor,
            HttpServletResponse response) {
        noStore(response);
        requireHost(actor.id(), agentId);
        if (request == null || !Boolean.TRUE.equals(request.confirm())) {
            throw new BusinessException(400, "EXPLICIT_CONFIRMATION_REQUIRED");
        }
    }

    @PostMapping("/install-sessions")
    @PreAuthorize("hasRole('USER')")
    public R<AgentBootstrapService.Created> createInstallSession(@RequestBody(required = false) InstallSessionRequest request,
            @CurrentUser ActiveUser actor, HttpServletResponse response) {
        noStore(response);
        if (request == null || request.mode() == null) throw new BusinessException(400, "AGENT_MODE_REQUIRED");
        return R.ok(bootstrap.createInstallSession(request.mode(), request.hostname(), request.operation(),
                actor.id(), actor.username()));
    }

    @GetMapping("/install-sessions")
    @PreAuthorize("hasRole('USER')")
    public R<List<AgentBootstrapService.SessionView>> listInstallSessions(@CurrentUser ActiveUser actor) {
        return R.ok(bootstrap.listSessions());
    }

    @DeleteMapping("/install-sessions/{id}")
    @PreAuthorize("hasRole('USER')")
    public R<Void> cancelInstallSession(@PathVariable String id, @CurrentUser ActiveUser actor) {
        bootstrap.cancel(id, actor.id(), actor.username());
        return R.ok();
    }

    @GetMapping("/{agentId}/pending-commands")
    @PreAuthorize("hasRole('USER')")
    public R<List<AgentBootstrapService.SessionView>> pendingHostCommands(@PathVariable String agentId,
            @CurrentUser ActiveUser actor) {
        requireHost(actor.id(), agentId);
        return R.ok(bootstrap.pendingManualCommands(agentId));
    }

    @DeleteMapping("/{agentId}/pending-commands/{id}")
    @PreAuthorize("hasRole('USER')")
    public R<Void> cancelPendingHostCommand(@PathVariable String agentId, @PathVariable String id,
            @CurrentUser ActiveUser actor) {
        requireHost(actor.id(), agentId);
        bootstrap.cancelPendingManualCommand(agentId, id, actor.id(), actor.username());
        return R.ok();
    }

    @GetMapping("/{agentId}/mode-switch")
    @PreAuthorize("hasRole('USER')")
    public R<ModeSwitchOptions> modeSwitchOptions(@PathVariable String agentId, @CurrentUser ActiveUser actor,
            HttpServletResponse response) {
        noStore(response);
        requireHost(actor.id(), agentId);
        return R.ok(new ModeSwitchOptions(managedLifecycle.canSwitchModeAutomatically(agentId)));
    }

    @PostMapping("/{agentId}/mode-switch")
    @PreAuthorize("hasRole('USER')")
    public R<AgentBootstrapService.Created> modeSwitch(@PathVariable String agentId,
            @RequestBody(required = false) ModeSwitchRequest request, @CurrentUser ActiveUser actor,
            HttpServletResponse response) {
        noStore(response);
        if (request == null) throw BusinessException.coded(400, "TARGET_MODE_REQUIRED");
        requireHost(actor.id(), agentId);
        var host = new ReviewedHost(agentId, request.expectedGeneration());
        if (request.expectedAutomatic() == null) throw BusinessException.coded(400, "MODE_SWITCH_METHOD_REQUIRED");
        return R.ok(managedLifecycle.switchMode(host, request.targetMode(), Boolean.TRUE.equals(request.confirm()),
                actor.id(), actor.username(), request.expectedAutomatic()));
    }

    @GetMapping({"/{agentId}/mode-switch/{id}", "/{agentId}/connection-migration/{id}", "/{agentId}/reinstall-attempt/{id}"})
    @PreAuthorize("hasRole('USER')")
    public R<AgentBootstrapService.SessionView> modeSwitchStatus(@PathVariable String agentId,
            @PathVariable String id, @CurrentUser ActiveUser actor) {
        requireHost(actor.id(), agentId);
        return R.ok(bootstrap.status(agentId, id));
    }

    @PostMapping("/{agentId}/connection-migration")
    @PreAuthorize("hasRole('USER')")
    public R<AgentBootstrapService.Created> migrateConnection(@PathVariable String agentId,
            @RequestBody(required = false) ConnectionMigrationRequest request, @CurrentUser ActiveUser actor,
            HttpServletResponse response) {
        noStore(response);
        if (request == null) throw BusinessException.coded(400, "TARGET_URL_REQUIRED");
        requireHost(actor.id(), agentId);
        var host = new ReviewedHost(agentId, request.expectedGeneration());
        AgentBootstrapService.Created automatic = managedLifecycle.migrate(host, request.targetUrl(),
                Boolean.TRUE.equals(request.confirm()), actor.id(), actor.username());
        return R.ok(automatic != null ? automatic : bootstrap.createConnectionMigration(host, request.targetUrl(),
                Boolean.TRUE.equals(request.confirm()), actor.id(), actor.username()));
    }

    @GetMapping("/{agentId}/agent-config")
    @PreAuthorize("hasRole('USER')")
    public R<AgentConfigService.HostConfig> agentConfig(@PathVariable String agentId, @CurrentUser ActiveUser actor) {
        requireHost(actor.id(), agentId);
        return R.ok(agentConfig.hostConfig(agentId));
    }

    @PutMapping("/{agentId}/agent-config")
    @PreAuthorize("hasRole('USER')")
    public R<AgentConfigService.HostConfig> updateAgentConfig(@PathVariable String agentId,
            @RequestHeader(value = "X-Host-Generation", required = false) Long expectedGeneration,
            @RequestBody(required = false) Map<String, Object> body, @CurrentUser ActiveUser actor) {
        requireHost(actor.id(), agentId);
        return R.ok(agentConfig.updateHostConfig(new ReviewedHost(agentId, expectedGeneration), body,
                actor.id(), actor.username()));
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private void requireHost(Long userId, String agentId) {
        if (!hostAcl.canAccess(userId, agentId)) {
            throw new BusinessException(404, "Agent not found");
        }
    }

    public record InstallSessionRequest(String mode, String hostname, String operation) { }

    public record ReinstallRequest(Boolean confirm) { }

    public record ReinstallTicket(String attemptId, Long credentialId) { }

    public record ReinstallResult(ReinstallTicket ticket, AgentBootstrapService.Created session) { }

    public record ModeSwitchOptions(boolean automatic) { }

    public record ModeSwitchRequest(String targetMode, Boolean confirm, Boolean expectedAutomatic,
            @JsonDeserialize(using = GenerationDeserializer.class) Long expectedGeneration) { }

    public record ConnectionMigrationRequest(String targetUrl, Boolean confirm,
            @JsonDeserialize(using = GenerationDeserializer.class) Long expectedGeneration) { }

}
