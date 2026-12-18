package com.easyshell.server.ai.tool;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.MetricSnapshot;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.service.CurrentHostMetrics;
import com.easyshell.server.service.HostAclService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

import static com.easyshell.server.ai.tool.HostListTool.formatPercent;

@Component
public class MonitoringTool {

    private final AgentRepository agentRepository;
    private final MetricSnapshotRepository metricSnapshotRepository;
    private final HostAclService hostAclService;
    private Long currentUserId;

    public MonitoringTool(AgentRepository agentRepository, MetricSnapshotRepository metricSnapshotRepository,
                          HostAclService hostAclService) {
        this.agentRepository = agentRepository;
        this.metricSnapshotRepository = metricSnapshotRepository;
        this.hostAclService = hostAclService;
    }

    public MonitoringTool forUser(Long userId, String sourceIp) {
        MonitoringTool bound = new MonitoringTool(agentRepository, metricSnapshotRepository, hostAclService);
        bound.currentUserId = userId;
        return bound;
    }

    @Tool(description = "获取平台总览统计数据，包括主机总数、在线/离线数量、平均 CPU 和内存使用率等")
    public String getDashboardStats() {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝查询。";
        var inventory = hostAclService.inventory(currentUserId, null);
        if (inventory.isEmpty()) return "当前没有注册任何主机";
        var ids = List.copyOf(inventory.keySet());
        var now = StorageTime.now();
        var cpu = new Metric("CPU");
        var memory = new Metric("内存");
        var disk = new Metric("磁盘");
        int online = 0, offline = 0, unstable = 0;
        for (int start = 0; start < ids.size(); start += HostInventory.BATCH_SIZE) {
            var batch = ids.subList(start, Math.min(start + HostInventory.BATCH_SIZE, ids.size()));
            var hosts = HostInventory.exactBatch(agentRepository, batch);
            for (String id : batch) {
                Agent host = hosts.get(id);
                switch (host.getStatus()) {
                    case 0 -> offline++;
                    case 1 -> online++;
                    case 2 -> unstable++;
                }
                var usage = CurrentHostMetrics.current(host, inventory.get(id), now);
                cpu.add(host, usage.cpu());
                memory.add(host, usage.memory());
                disk.add(host, usage.disk());
            }
        }
        String result = String.format("平台总览:\n主机总数: %d\n在线: %d | 离线: %d | 不稳定: %d\n"
                        + "平均 CPU: %s | 平均内存: %s | 平均磁盘: %s\n\n%s%s%s",
                ids.size(), online, offline, unstable, cpu.average(), memory.average(), disk.average(),
                cpu.high, memory.high, disk.high);
        if (!hostAclService.matchesGenerations(currentUserId, inventory)) throw HostInventory.unavailable();
        return result;
    }

    private static final class Metric {
        private final String label;
        private final StringBuilder high = new StringBuilder();
        private double sum;
        private int count;

        Metric(String label) { this.label = label; }

        void add(Agent host, Double value) {
            if (value == null) return;
            sum += value;
            count++;
            if (value <= 80) return;
            if (high.isEmpty()) high.append("⚠ ").append(label).append(" 使用率超过 80% 的主机:\n");
            high.append("  - ").append(host.getHostname()).append(" (").append(host.getIp())
                    .append(") ID: ").append(host.getId()).append(": ").append(label).append(" ")
                    .append(formatPercent(value)).append('\n');
        }

        String average() { return formatPercent(count == 0 ? null : sum / count); }
    }

    @Tool(description = "获取指定主机的历史监控指标，包括 CPU、内存、磁盘使用率的时间序列数据")
    public String getHostMetrics(
            @ToolParam(description = "目标主机的 Agent ID。必须是真实存在的主机 ID，如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取") String agentId,
            @ToolParam(description = "查询最近多少小时的数据，默认 1 小时") int hours) {
        if (currentUserId == null || currentUserId <= 0) return "错误：无权查看该主机。";
        var generation = hostAclService.activeGeneration(currentUserId, agentId);
        if (generation.isEmpty()) return "错误：无权查看该主机。";
        final int h = (hours <= 0) ? 1 : Math.min(hours, 168);

        LocalDateTime end = StorageTime.now();
        LocalDateTime start = end.minusHours(h);

        List<MetricSnapshot> metrics = metricSnapshotRepository
                .findByAgentIdAndRecordedAtBetweenOrderByRecordedAtAsc(agentId, start, end);

        for (var metric : metrics) {
            if (!agentId.equals(metric.getAgentId()) || metric.getRecordedAt() == null
                    || metric.getRecordedAt().isBefore(start) || metric.getRecordedAt().isAfter(end)) {
                throw HostInventory.unavailable();
            }
        }
        String result = metrics.isEmpty() ? currentMetrics(agentId, generation.getAsLong(), h)
                : history(agentId, h, metrics);
        if (!hostAclService.isActiveGeneration(currentUserId, agentId, generation.getAsLong())) {
            throw HostInventory.unavailable();
        }
        return result;
    }

    private String currentMetrics(String agentId, long generation, int hours) {
        var host = agentRepository.findById(agentId).orElseThrow(HostInventory::unavailable);
        if (!agentId.equals(host.getId())) throw HostInventory.unavailable();
        var usage = CurrentHostMetrics.current(host, generation, StorageTime.now());
        return String.format("主机 %s (%s) ID: %s 在最近 %d 小时内无监控数据。\n当前状态: %s, CPU: %s, 内存: %s, 磁盘: %s",
                host.getHostname(), host.getIp(), agentId, hours, HostListTool.statusText(host.getStatus()),
                formatPercent(usage.cpu()), formatPercent(usage.memory()), formatPercent(usage.disk()));
    }

    private String history(String agentId, int h, List<MetricSnapshot> metrics) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("主机 %s 最近 %d 小时监控数据 (%d 条记录):\n\n",
                agentId, h, metrics.size()));

        sb.append("时间 | CPU | 内存 | 磁盘\n");
        sb.append("--- | --- | --- | ---\n");

        // Preserve both endpoints when reducing the history to at most 30 points.
        int points = Math.min(30, metrics.size());
        for (int i = 0; i < points; i++) {
            int index = points == 1 ? 0 : (int) ((long) i * (metrics.size() - 1) / (points - 1));
            MetricSnapshot m = metrics.get(index);
            sb.append(String.format("%s | %s | %s | %s\n",
                    StorageTime.iso(m.getRecordedAt()),
                    formatPercent(CurrentHostMetrics.percent(m.getCpuUsage())),
                    formatPercent(CurrentHostMetrics.percent(m.getMemUsage())),
                    formatPercent(CurrentHostMetrics.percent(m.getDiskUsage()))));
        }

        return sb.toString();
    }
}
