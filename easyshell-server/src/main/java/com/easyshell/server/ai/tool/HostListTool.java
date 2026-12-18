package com.easyshell.server.ai.tool;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.CurrentHostMetrics;
import com.easyshell.server.service.HostAclService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

@Component
public class HostListTool {

    private final AgentRepository agentRepository;
    private final AgentTagRepository agentTagRepository;
    private final HostAclService hostAclService;
    private final ClusterCustomFieldService customFields;
    private Long currentUserId;

    public HostListTool(AgentRepository agentRepository, AgentTagRepository agentTagRepository,
                        HostAclService hostAclService, ClusterCustomFieldService customFields) {
        this.agentRepository = agentRepository;
        this.agentTagRepository = agentTagRepository;
        this.hostAclService = hostAclService;
        this.customFields = customFields;
    }

    public HostListTool forUser(Long userId, String sourceIp) {
        HostListTool bound = new HostListTool(agentRepository, agentTagRepository, hostAclService, customFields);
        bound.currentUserId = userId;
        return bound;
    }

    private List<Agent> load(List<String> ids, Integer status) {
        var agents = new ArrayList<Agent>(ids.size());
        for (int start = 0; start < ids.size(); start += HostInventory.BATCH_SIZE) {
            var batch = ids.subList(start, Math.min(start + HostInventory.BATCH_SIZE, ids.size()));
            var byId = HostInventory.exactBatch(agentRepository, batch);
            for (String id : batch) {
                var host = byId.get(id);
                if (status != null && !status.equals(host.getStatus())) throw HostInventory.unavailable();
                agents.add(host);
            }
        }
        return agents;
    }

    private String checked(StringBuilder result, Map<String, Long> inventory) {
        if (!hostAclService.matchesGenerations(currentUserId, inventory)) throw HostInventory.unavailable();
        return result.toString();
    }

    @Tool(description = "获取所有主机列表，包含主机名、IP、操作系统、状态、CPU/内存/磁盘使用率、标签，以及主机所属集群的自定义字段和值")
    public String listHosts() {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝查询。";
        var inventory = hostAclService.inventory(currentUserId, null);
        var ids = List.copyOf(inventory.keySet());
        var agents = load(ids, null);
        if (agents.isEmpty()) {
            return "当前没有已注册的主机";
        }

        var labels = HostInventory.labels(agentTagRepository, ids, false);
        var fields = customFields.forAgents(ids);
        var now = StorageTime.now();
        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(agents.size()).append(" 台主机:\n\n");

        for (Agent agent : agents) {
            sb.append("- **").append(agent.getHostname()).append("** (").append(agent.getIp()).append(")\n");
            sb.append("  ID: ").append(agent.getId()).append("\n");
            sb.append("  系统: ").append(agent.getOs()).append(" ").append(agent.getArch()).append("\n");
            sb.append("  状态: ").append(statusText(agent.getStatus())).append("\n");
            var usage = CurrentHostMetrics.current(agent, inventory.get(agent.getId()), now);
            sb.append("  CPU: ").append(formatPercent(usage.cpu())).append("\n");
            sb.append("  内存: ").append(formatPercent(usage.memory())).append("\n");
            sb.append("  磁盘: ").append(formatPercent(usage.disk())).append("\n");

            var agentTags = labels.getOrDefault(agent.getId(), List.of());
            if (!agentTags.isEmpty()) {
                sb.append("  标签: ").append(String.join(", ", agentTags)).append("\n");
            }
            appendClusterFields(sb, fields.getOrDefault(agent.getId(), List.of()));
            sb.append("\n");
        }
        return checked(sb, inventory);
    }

    static String formatPercent(Double value) {
        return value == null ? "N/A" : String.format(Locale.ROOT, "%.1f%%", value);
    }

    private void appendClusterFields(StringBuilder sb, List<ClusterCustomFieldService.HostCustomFieldValue> values) {
        if (values.isEmpty()) return;
        sb.append("  集群自定义字段:\n");
        Long clusterId = null;
        for (var value : values) {
            if (clusterId == null || clusterId != value.clusterId()) {
                clusterId = value.clusterId();
                sb.append("    [").append(value.clusterName()).append("] clusterId: ").append(clusterId).append("\n");
            }
            sb.append("      fieldId: ").append(value.fieldId()).append(" ").append(value.label()).append(": ")
                    .append(fieldValue(value.value())).append("\n");
        }
    }

    private String fieldValue(Object value) {
        if (value == null) return "未填写";
        if (value instanceof java.util.Collection<?> collection) {
            return collection.stream().map(String::valueOf).collect(Collectors.joining(", "));
        }
        return String.valueOf(value);
    }

    @Tool(description = "根据状态筛选主机。status: 0=离线, 1=在线, 2=不稳定")
    public String listHostsByStatus(@ToolParam(description = "主机状态: 0=离线, 1=在线, 2=不稳定") int status) {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝查询。";
        var inventory = hostAclService.inventory(currentUserId, status);
        var agents = load(List.copyOf(inventory.keySet()), status);
        if (agents.isEmpty()) {
            return "没有找到状态为 " + statusText(status) + " 的主机";
        }

        StringBuilder sb = new StringBuilder();
        sb.append(statusText(status)).append(" 主机共 ").append(agents.size()).append(" 台:\n\n");
        for (Agent agent : agents) {
            sb.append("- ").append(agent.getHostname()).append(" (").append(agent.getIp()).append(") ID: ").append(agent.getId()).append("\n");
        }
        return checked(sb, inventory);
    }

    static String statusText(int status) {
        return switch (status) {
            case 0 -> "离线";
            case 1 -> "在线";
            case 2 -> "不稳定";
            default -> "未知";
        };
    }
}
