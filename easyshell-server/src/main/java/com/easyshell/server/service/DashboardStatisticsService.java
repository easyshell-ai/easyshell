package com.easyshell.server.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.common.time.ViewerTime;
import com.easyshell.server.model.vo.AgentBriefVO;
import com.easyshell.server.model.vo.DashboardStatsVO;
import com.easyshell.server.repository.ScriptRepository;
import com.easyshell.server.repository.TaskAccessQueryRepository;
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
                .totalTasks(summary.total())
                .todayTasks(summary.today())
                .todaySuccessTasks(summary.todaySucceeded())
                .todayFailedTasks(summary.todayFailed())
                .taskSuccessRate(summary.successRate())
                .recentTasks(summary.recent())
                .build();
    }

    private static final class Fleet {
        final List<AgentBriefVO> online = new ArrayList<>();
        final Metric cpu = new Metric(80);
        final Metric mem = new Metric(80);
        final Metric disk = new Metric(90);
        long total;
        long unstable;

        void accept(ResultSet row, LocalDateTime now) throws SQLException {
            total++;
            int status = row.getInt("status");
            if (status == 2) unstable++;
            if (status != 1) return;

            String reported = row.getString("reported_ip");
            var detail = AgentBriefVO.builder()
                    .id(row.getString("id"))
                    .hostname(row.getString("hostname"))
                    .ip(reported == null || reported.isBlank() ? row.getString("ip") : reported)
                    .reportedIp(reported)
                    .connectionIp(row.getString("connection_ip"))
                    .ipSource(row.getString("ip_source"))
                    .lastHeartbeat(row.getObject("last_heartbeat", LocalDateTime.class));
            if (freshSample(row, now)) {
                detail.cpuUsage(cpu.add(row.getObject("cpu_usage", Double.class)))
                        .memUsage(mem.add(row.getObject("mem_usage", Double.class)))
                        .diskUsage(disk.add(row.getObject("disk_usage", Double.class)));
            }
            online.add(detail.build());
        }
    }

    // Like HostRecords, a longer heartbeat interval never extends the measurement window.
    private static boolean freshSample(ResultSet row, LocalDateTime now) throws SQLException {
        String id = row.getString("metric_sample_id");
        if (id == null || id.isBlank() || row.getLong("metric_generation") != row.getLong("generation")) return false;
        var sampled = row.getObject("metric_sampled_at", LocalDateTime.class);
        var received = row.getObject("metric_received_at", LocalDateTime.class);
        var cutoff = now.minusSeconds(90);
        return sampled != null && received != null && sampled.isAfter(cutoff) && received.isAfter(cutoff)
                && !received.isAfter(now) && !sampled.isAfter(received.plusSeconds(5));
    }

    @RequiredArgsConstructor
    private static final class Metric {
        private final int threshold;
        private double sum;
        private long count;
        private long high;

        Double add(Double value) {
            if (value == null || !Double.isFinite(value) || value < 0 || value > 100) return null;
            sum += value;
            count++;
            if (value > threshold) high++;
            return value;
        }

        Double average() { return count == 0 ? null : sum / count; }
    }
}
