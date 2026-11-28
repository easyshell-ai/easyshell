package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.AgentBootstrapService;
import com.easyshell.server.service.AgentConfigService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.ManagedHostLifecycleService;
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

    @PostMapping("/{agentId}/reinstall")
    @PreAuthorize("hasRole('USER')")
    public R<AgentBootstrapService.Created> reinstall(@PathVariable String agentId, @CurrentUser ActiveUser actor,
            HttpServletResponse response) {
        noStore(response);
        requireHost(actor.id(), agentId);
        AgentBootstrapService.Created automatic = managedLifecycle.reinstall(agentId, actor.id(), actor.username());
        return R.ok(automatic != null ? automatic : bootstrap.createReinstall(agentId, actor.id(), actor.username()));
    }

    @PostMapping("/{agentId}/mode-switch")
    @PreAuthorize("hasRole('USER')")
    public R<AgentBootstrapService.Created> modeSwitch(@PathVariable String agentId,
            @RequestBody(required = false) ModeSwitchRequest request, @CurrentUser ActiveUser actor,
            HttpServletResponse response) {
        noStore(response);
        if (request == null) throw new BusinessException(400, "TARGET_MODE_REQUIRED");
        requireHost(actor.id(), agentId);
        AgentBootstrapService.Created automatic = managedLifecycle.switchMode(agentId, request.targetMode(),
                Boolean.TRUE.equals(request.confirm()), actor.id(), actor.username());
        return R.ok(automatic != null ? automatic : bootstrap.createModeSwitch(agentId, request.targetMode(),
                Boolean.TRUE.equals(request.confirm()), actor.id(), actor.username()));
    }

    @GetMapping("/{agentId}/mode-switch/{id}")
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
        if (request == null) throw new BusinessException(400, "TARGET_URL_REQUIRED");
        requireHost(actor.id(), agentId);
        AgentBootstrapService.Created automatic = managedLifecycle.migrate(agentId, request.targetUrl(),
                Boolean.TRUE.equals(request.confirm()), actor.id(), actor.username());
        return R.ok(automatic != null ? automatic : bootstrap.createConnectionMigration(agentId, request.targetUrl(),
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
            @RequestBody(required = false) Map<String, Object> body, @CurrentUser ActiveUser actor) {
        requireHost(actor.id(), agentId);
        return R.ok(agentConfig.updateHostConfig(agentId, body, actor.id(), actor.username()));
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

    public record ModeSwitchRequest(String targetMode, Boolean confirm) { }

    public record ConnectionMigrationRequest(String targetUrl, Boolean confirm) { }
}
