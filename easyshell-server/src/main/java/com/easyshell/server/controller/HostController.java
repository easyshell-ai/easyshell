package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.UserRepository;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import com.easyshell.server.service.HostProvisionService;
import com.easyshell.server.service.HostLifecycleService;
import com.easyshell.server.service.HostAclService;
import org.springframework.security.core.Authentication;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.MetricSnapshot;
import com.easyshell.server.model.vo.AgentBriefVO;
import com.easyshell.server.model.vo.DashboardStatsVO;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.AgentService;
import com.easyshell.server.service.TagService;
import com.easyshell.server.service.DashboardStatisticsService;
import com.easyshell.server.model.vo.TagVO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1/host")
@RequiredArgsConstructor
public class HostController {

    private final AgentService agentService;
    private final AgentRepository agentRepository;
    private final TagService tagService;
    private final MetricSnapshotRepository metricSnapshotRepository;

    private final HostProvisionService hostProvisionService;
    private final HostLifecycleService hostLifecycleService;
    private final HostAclService hostAclService;
    private final UserRepository users;
    private final DashboardStatisticsService dashboardStatistics;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.AuditLogService audit;


    @GetMapping("/list")
    public R<List<Agent>> list(Authentication authentication) {
        return R.ok(visibleAgents(principal(authentication)));
    }

    @GetMapping("/{agentId}")
    public R<Agent> detail(@PathVariable String agentId, Authentication authentication) {
        requireView(principal(authentication), agentId);
        return agentService.findById(agentId)
                .map(R::ok)
                .orElse(R.fail(404, "Agent not found"));
    }


    @DeleteMapping("/{agentId}")
    @PreAuthorize("hasRole('USER')")
    @Transactional
    public R<Void> deleteHost(@PathVariable String agentId, Authentication authentication) {
        Long actorId = principal(authentication);
        var user = users.findById(actorId).orElse(null);
        if (user == null || !Integer.valueOf(1).equals(user.getStatus()))
            throw new BusinessException(403, "Active user required");
        hostLifecycleService.removeHost(agentId, actorId, user.getUsername());
        // Credentials are deliberately retained: IP is not proof of host identity.
        return R.ok();
    }

    /**
     * Delete a pending/failed host credential (before agent deployment).
     * This is different from deleteHost which deletes an agent.
     */
    @DeleteMapping("/credential/{id}")
    @PreAuthorize("hasRole('USER')")
    @Transactional
    public R<Void> deleteCredential(@PathVariable Long id, Authentication authentication) {
        var user = users.findById(principal(authentication)).orElse(null);
        if (user == null || !Integer.valueOf(1).equals(user.getStatus()))
            throw new BusinessException(403, "Active user required");
        hostProvisionService.deleteById(id);
        audit.logSync(user.getId(), user.getUsername(), "DELETE_HOST_CREDENTIAL", "host_credential", String.valueOf(id),
                null, null, "success");
        return R.ok();
    }
    @GetMapping("/{agentId}/tags")
    public R<List<TagVO>> agentTags(@PathVariable String agentId, Authentication authentication) {
        requireView(principal(authentication), agentId);
        return R.ok(tagService.getAgentTags(agentId));
    }

    @GetMapping("/{agentId}/metrics")
    public R<List<MetricSnapshot>> getMetrics(
            @PathVariable String agentId,
            @RequestParam(defaultValue = "1h") String range, Authentication authentication) {
        requireView(principal(authentication), agentId);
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
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public R<DashboardStatsVO> dashboardStats(Authentication authentication) {
        Long actor = principal(authentication);
        Object[] aggregate = agentRepository.dashboardAggregate();
        long total = number(aggregate[0]);
        long online = number(aggregate[1]);
        long unstable = number(aggregate[2]);
        Double avgCpu = decimal(aggregate[3]);
        Double avgMem = decimal(aggregate[4]);
        Double avgDisk = decimal(aggregate[5]);
        long highCpu = number(aggregate[6]);
        long highMem = number(aggregate[7]);
        long highDisk = number(aggregate[8]);

        List<Agent> onlineAgents = visibleAgents(actor).stream()
                .filter(a -> Integer.valueOf(1).equals(a.getStatus()))
                .sorted(java.util.Comparator.comparing(Agent::getLastHeartbeat,
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .toList();

        List<AgentBriefVO> onlineAgentDetails = onlineAgents.stream()
                .map(a -> AgentBriefVO.builder()
                        .id(a.getId())
                        .hostname(a.getHostname())
                        .ip(a.getReportedIp() != null && !a.getReportedIp().isBlank() ? a.getReportedIp() : a.getIp())
                        .reportedIp(a.getReportedIp())
                        .connectionIp(a.getConnectionIp())
                        .ipSource(a.getIpSource())
                        .cpuUsage(a.getCpuUsage())
                        .memUsage(a.getMemUsage())
                        .diskUsage(a.getDiskUsage())
                        .lastHeartbeat(a.getLastHeartbeat())
                        .build())
                .collect(Collectors.toList());

        DashboardStatsVO stats = DashboardStatsVO.builder()
                .totalAgents(total)
                .onlineAgents(online)
                .offlineAgents(total - online - unstable)
                .unstableAgents(unstable)
                .scriptsAvailable(false)
                .totalScripts(null)
                .tasksAvailable(false)
                .totalTasks(null)
                .todayTasks(null)
                .todaySuccessTasks(null)
                .todayFailedTasks(null)
                .taskSuccessRate(null)
                .avgCpuUsage(avgCpu)
                .avgMemUsage(avgMem)
                .avgDiskUsage(avgDisk)
                .highCpuAgents(highCpu)
                .highMemAgents(highMem)
                .highDiskAgents(highDisk)
                .recentTasks(null)
                .onlineAgentDetails(onlineAgentDetails)
                .build();
        dashboardStatistics.populate(actor, stats);
        return R.ok(stats);
    }

    private Long principal(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof Long userId)) {
            throw new BusinessException(401, "Authentication required");
        }
        return userId;
    }

    private void requireView(Long userId, String agentId) {
        if (!hostAclService.allowed(userId, agentId, HostAclService.Permission.VIEW)) {
            throw new BusinessException(403, "Access denied");
        }
    }

    private List<Agent> visibleAgents(Long userId) {
        var ids = hostAclService.activeAgentIds(userId);
        if (ids.isEmpty()) return List.of();
        return agentRepository.findAllById(ids).stream()
                .filter(agent -> ids.contains(agent.getId()))
                .toList();
    }

    private static long number(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }

    private static Double decimal(Object value) {
        return value == null ? null : ((Number) value).doubleValue();
    }
}
