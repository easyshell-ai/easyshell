package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.MetricSnapshot;
import com.easyshell.server.model.vo.DashboardStatsVO;
import com.easyshell.server.model.vo.TagVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.AgentRuntimeService;
import com.easyshell.server.service.AgentService;
import com.easyshell.server.service.DashboardStatisticsService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostLifecycleService;
import com.easyshell.server.service.HostUninstallService;
import com.easyshell.server.service.HostProvisionService;
import com.easyshell.server.service.TagService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/host")
@RequiredArgsConstructor
public class HostController {

    private final AgentService agentService;
    private final AgentRuntimeService runtimeService;
    private final AgentRepository agentRepository;
    private final TagService tagService;
    private final MetricSnapshotRepository metricSnapshotRepository;

    private final HostProvisionService hostProvisionService;
    private final HostLifecycleService hostLifecycleService;
    private final HostUninstallService hostUninstallService;
    private final HostAclService hostAclService;
    private final DashboardStatisticsService dashboardStatistics;
    private final com.easyshell.server.websocket.AgentWebSocketHandler agentSockets;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.AuditLogService audit;


    @GetMapping("/list")
    public R<List<Agent>> list(@CurrentUser ActiveUser actor) {
        return R.ok(visibleAgents(actor.id()));
    }

    @GetMapping("/{agentId}")
    public R<Agent> detail(@PathVariable String agentId, @CurrentUser ActiveUser actor) {
        requireView(actor.id(), agentId);
        return agentService.findById(agentId)
                .map(agent -> {
                    runtimeService.enrich(agent);
                    agent.setConnected(agentSockets.isAgentConnected(agent.getId()));
                    return R.ok(agent);
                })
                .orElse(R.fail(404, "Agent not found"));
    }


    /**
     * Deletes the Agent record. Existing UI calls without {@code force}; when pending/running
     * jobs exist the endpoint now returns 409 ACTIVE_TASKS, and the caller may retry with
     * {@code ?force=true} after explicit confirmation.
     */
    @DeleteMapping("/{agentId}")
    @PreAuthorize("hasRole('USER')")
    public R<?> deleteHost(@PathVariable String agentId,
                           @RequestParam(required = false, defaultValue = "false") boolean force,
                           @RequestParam(required = false, defaultValue = "false") boolean uninstall,
                           @CurrentUser ActiveUser actor) {
        if (uninstall) {
            // Returns the durable task id immediately; the scheduled finalizer retires the
            // platform identity after the remote attempt proves UNINSTALLED.
            return R.ok(hostUninstallService.requestUninstall(agentId, actor.id(), actor.username(), force));
        }
        hostLifecycleService.removeHost(agentId, actor.id(), actor.username(), force);
        return R.ok();
    }

    /** Managed/unmanaged uninstall capability and the copyable manual command. */
    @GetMapping("/{agentId}/uninstall-info")
    @PreAuthorize("hasRole('USER')")
    public R<HostUninstallService.Info> uninstallInfo(@PathVariable String agentId) {
        return R.ok(hostUninstallService.info(agentId));
    }

    /**
     * Delete a pending/failed host credential (before agent deployment).
     * This is different from deleteHost which deletes an agent.
     */
    @DeleteMapping("/credential/{id}")
    @PreAuthorize("hasRole('USER')")
    public R<Void> deleteCredential(@PathVariable Long id, @CurrentUser ActiveUser actor) {
        hostProvisionService.deleteById(id);
        audit.logSync(actor.id(), actor.username(), "DELETE_HOST_CREDENTIAL", "host_credential", String.valueOf(id),
                null, null, "success");
        return R.ok();
    }
    @GetMapping("/{agentId}/tags")
    public R<List<TagVO>> agentTags(@PathVariable String agentId, @CurrentUser ActiveUser actor) {
        requireView(actor.id(), agentId);
        return R.ok(tagService.getAgentTags(agentId));
    }

    @GetMapping("/inventory-tags")
    public R<Map<String, List<TagVO>>> inventoryTags(@CurrentUser ActiveUser actor) {
        return R.ok(tagService.getInventoryTags(hostAclService.requireActiveAgentIds(actor.id())));
    }

    @GetMapping("/{agentId}/metrics")
    public R<List<MetricSnapshot>> getMetrics(
            @PathVariable String agentId,
            @RequestParam(defaultValue = "1h") String range, @CurrentUser ActiveUser actor) {
        requireView(actor.id(), agentId);
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime start = switch (range) {
            case "6h" -> now.minusHours(6);
            case "24h" -> now.minusHours(24);
            case "7d" -> now.minusDays(7);
            case "30d" -> now.minusDays(30);
            default -> now.minusHours(1);
        };
        return R.ok(metricSnapshotRepository.findByAgentIdAndRecordedAtBetweenOrderByRecordedAtAsc(agentId, start, now));
    }

    @GetMapping("/dashboard/stats")
    public R<DashboardStatsVO> dashboardStats(@CurrentUser ActiveUser actor) {
        return R.ok(dashboardStatistics.dashboard(actor.id()));
    }

    private void requireView(Long userId, String agentId) {
        if (!hostAclService.canAccess(userId, agentId)) {
            throw new BusinessException(403, "Access denied");
        }
    }

    private List<Agent> visibleAgents(Long userId) {
        var ids = hostAclService.activeAgentIds(userId);
        if (ids.isEmpty()) return List.of();
        var agents = agentRepository.findAllById(ids).stream()
                .filter(agent -> ids.contains(agent.getId()))
                .toList();
        runtimeService.enrich(agents);
        agents.forEach(agent -> agent.setConnected(agentSockets.isAgentConnected(agent.getId())));
        return agents;
    }
}
