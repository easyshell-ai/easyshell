package com.easyshell.server.service;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.AgentBriefVO;
import com.easyshell.server.model.vo.DashboardStatsVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ScriptRepository;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.easyshell.server.common.time.ViewerTime;
import java.util.List;
import java.util.stream.Collectors;

/** Uses the same current principal and visibility policy as the resource lists. */
@Service
@RequiredArgsConstructor
public class DashboardStatisticsService {
    private final TaskAccessQueryRepository tasks;
    private final ScriptRepository scripts;
    private final AgentRepository agents;
    private final HostAclService hostAclService;

    /**
     * Dashboard read model. The actor comes from {@code @CurrentUser}, so this method does not
     * repeat the account lookup; the whole aggregate is read in one snapshot.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DashboardStatsVO dashboard(Long actor) {
        Object[] aggregate = aggregateRow(agents.dashboardAggregate());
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
                .filter(agent -> Integer.valueOf(1).equals(agent.getStatus()))
                .sorted(java.util.Comparator.comparing(Agent::getLastHeartbeat,
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .toList();

        List<AgentBriefVO> onlineAgentDetails = onlineAgents.stream()
                .map(agent -> AgentBriefVO.builder()
                        .id(agent.getId())
                        .hostname(agent.getHostname())
                        .ip(agent.getReportedIp() != null && !agent.getReportedIp().isBlank()
                                ? agent.getReportedIp() : agent.getIp())
                        .reportedIp(agent.getReportedIp())
                        .connectionIp(agent.getConnectionIp())
                        .ipSource(agent.getIpSource())
                        .cpuUsage(agent.getCpuUsage())
                        .memUsage(agent.getMemUsage())
                        .diskUsage(agent.getDiskUsage())
                        .lastHeartbeat(agent.getLastHeartbeat())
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

        long scriptCount = scripts.countByIsTemplateFalse();
        var summary = tasks.dashboard(actor, ViewerTime.today());
        stats.setScriptsAvailable(true);
        stats.setTotalScripts(scriptCount);
        stats.setTasksAvailable(true);
        stats.setTotalTasks(summary.total());
        stats.setTodayTasks(summary.today());
        stats.setTodaySuccessTasks(summary.todaySucceeded());
        stats.setTodayFailedTasks(summary.todayFailed());
        stats.setTaskSuccessRate(summary.successRate());
        stats.setRecentTasks(summary.recent());
        return stats;
    }

    private List<Agent> visibleAgents(Long userId) {
        var ids = hostAclService.activeAgentIds(userId);
        if (ids.isEmpty()) return List.of();
        return agents.findAllById(ids).stream()
                .filter(agent -> ids.contains(agent.getId()))
                .toList();
    }

    /**
     * Spring Data may hand back the aggregate row either flat or wrapped in a one-element
     * row array, depending on the native-query projection. Normalize both shapes here so
     * a healthy dashboard never turns into a 500.
     */
    private static Object[] aggregateRow(Object[] raw) {
        if (raw != null && raw.length == 1 && raw[0] instanceof Object[] row) return row;
        return raw == null ? new Object[0] : raw;
    }

    private static long number(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }

    private static Double decimal(Object value) {
        return value == null ? null : ((Number) value).doubleValue();
    }
}
