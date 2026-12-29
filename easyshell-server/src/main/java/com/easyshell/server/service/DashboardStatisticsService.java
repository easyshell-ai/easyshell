package com.easyshell.server.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.common.time.ViewerTime;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.AgentBriefVO;
import com.easyshell.server.model.vo.DashboardStatsVO;
import com.easyshell.server.repository.ScriptRepository;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class DashboardStatisticsService {
    // Lite HostAclService visibility, including exact identity under case-insensitive collations.
    private static final String VISIBLE_HOSTS = """
            SELECT a.id, a.hostname, a.ip, a.reported_ip, a.connection_ip, a.ip_source,
                   a.status, a.last_heartbeat, i.generation, a.metric_generation, a.metric_sample_id,
                   a.metric_sampled_at, a.metric_received_at, a.cpu_usage, a.mem_usage, a.disk_usage
              FROM agent a JOIN host_identity i ON i.agent_id=a.id AND i.active=1 AND i.generation>0
               AND OCTET_LENGTH(i.agent_id)=OCTET_LENGTH(a.id)
               AND CAST(i.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
              JOIN sys_user u ON u.id=? AND u.status=1
             ORDER BY a.last_heartbeat DESC, a.id
            """;

    private final TaskAccessQueryRepository tasks;
    private final ScriptRepository scripts;
    private final JdbcTemplate jdbc;
    private final AgentWebSocketHandler sockets;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DashboardStatsVO dashboard(Long actor) {
        return dashboardAt(actor, StorageTime.now());
    }

    DashboardStatsVO dashboardAt(Long actor, LocalDateTime now) {
        if (actor == null || actor <= 0) return DashboardStatsVO.builder().onlineAgentDetails(List.of()).build();
        var fleet = new Fleet();
        jdbc.query(VISIBLE_HOSTS, row -> { fleet.accept(row, now); }, actor);
        var summary = tasks.dashboard(actor, ViewerTime.today());
        return DashboardStatsVO.builder()
                .totalAgents(fleet.total)
                .onlineAgents(fleet.online.size())
                .offlineAgents(fleet.total - fleet.online.size() - fleet.unstable)
                .unstableAgents(fleet.unstable)
                .onlineAgentDetails(fleet.online)
                .avgCpuUsage(fleet.cpu.average())
                .avgMemUsage(fleet.mem.average())
                .avgDiskUsage(fleet.disk.average())
                .highCpuAgents(fleet.cpu.high)
                .highMemAgents(fleet.mem.high)
                .highDiskAgents(fleet.disk.high)
                .scriptsAvailable(true)
                .totalScripts(scripts.countByIsTemplateFalse())
                .tasksAvailable(true)
                .totalTasks(summary.stats().total())
                .todayTasks(summary.stats().today())
                .todaySuccessTasks(summary.today().success())
                .todayFailedTasks(summary.today().failed())
                .todayTaskSuccessRate(summary.today().terminal() == 0 ? null : summary.today().successRate())
                .taskSuccessRate(summary.stats().successRate())
                .successfulTasks(summary.stats().success())
                .terminalTasks(summary.stats().terminal())
                .recentTasks(summary.recent())
                .build();
    }

    private final class Fleet {
        final List<AgentBriefVO> online = new ArrayList<>();
        final Metric cpu = new Metric(80);
        final Metric mem = new Metric(80);
        final Metric disk = new Metric(90);
        long total;
        long unstable;

        void accept(ResultSet row, LocalDateTime now) throws SQLException {
            total++;
            String id = row.getString("id");
            long generation = row.getLong("generation");
            int status = Agent.observedStatus(row.getInt("status"), sockets.isAgentConnected(id, generation));
            if (status == 2) unstable++;
            if (status != 1) return;

            String reported = row.getString("reported_ip");
            var detail = AgentBriefVO.builder()
                    .id(id)
                    .generation(generation)
                    .hostname(row.getString("hostname"))
                    .ip(reported == null || reported.isBlank() ? row.getString("ip") : reported)
                    .reportedIp(reported)
                    .connectionIp(row.getString("connection_ip"))
                    .ipSource(row.getString("ip_source"))
                    .lastHeartbeat(row.getObject("last_heartbeat", LocalDateTime.class));
            if (CurrentHostMetrics.fresh(row, now)) {
                detail.cpuUsage(cpu.add(CurrentHostMetrics.percent(row, "cpu_usage")))
                        .memUsage(mem.add(CurrentHostMetrics.percent(row, "mem_usage")))
                        .diskUsage(disk.add(CurrentHostMetrics.percent(row, "disk_usage")));
            }
            online.add(detail.build());
        }
    }

    @RequiredArgsConstructor
    private static final class Metric {
        private final int threshold;
        private double sum;
        private long count;
        private long high;

        Double add(Double value) {
            if (value == null) return null;
            sum += value;
            count++;
            if (value > threshold) high++;
            return value;
        }

        Double average() { return count == 0 ? null : sum / count; }
    }
}
