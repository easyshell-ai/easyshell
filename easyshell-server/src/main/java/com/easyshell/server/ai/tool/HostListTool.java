package com.easyshell.server.ai.tool;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.AgentTag;
import com.easyshell.server.model.entity.Tag;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.ClusterCustomFieldService;
import org.springframework.beans.factory.annotation.Autowired;
import com.easyshell.server.repository.UserRepository;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

@Component
public class HostListTool {

    private final AgentRepository agentRepository;
    private final AgentTagRepository agentTagRepository;
    private final TagRepository tagRepository;

    private final HostAclService hostAclService;
    private final UserRepository users;
    private Long currentUserId;
    @Autowired(required = false) private ClusterCustomFieldService customFields;

    public HostListTool(AgentRepository agentRepository, AgentTagRepository agentTagRepository, TagRepository tagRepository, HostAclService hostAclService, UserRepository users) {
        this.agentRepository = agentRepository;
        this.agentTagRepository = agentTagRepository;
        this.tagRepository = tagRepository;
        this.hostAclService = hostAclService;
        this.users = users;
    }

    public HostListTool forUser(Long userId, String sourceIp) {
        HostListTool bound = new HostListTool(agentRepository, agentTagRepository, tagRepository, hostAclService, users);
        bound.currentUserId = userId;
        bound.customFields = customFields;
        return bound;
    }

    private boolean canView(String agentId) {
        return currentUserId != null && currentUserId > 0 && hostAclService.canAccess(currentUserId, agentId);
    }

    @Tool(description = "获取所有主机列表，包含主机名、IP、操作系统、状态、CPU/内存/磁盘使用率、标签，以及主机所属集群的自定义字段和值")
    public String listHosts() {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝查询。";
        var visibleIds = hostAclService.activeAgentIds(currentUserId);
        List<Agent> agents = agentRepository.findAllById(visibleIds);
        if (agents.isEmpty()) {
            return "当前没有已注册的主机";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(agents.size()).append(" 台主机:\n\n");

        for (Agent agent : agents) {
            sb.append("- **").append(agent.getHostname()).append("** (").append(agent.getIp()).append(")\n");
            sb.append("  ID: ").append(agent.getId()).append("\n");
            sb.append("  系统: ").append(agent.getOs()).append(" ").append(agent.getArch()).append("\n");
            sb.append("  状态: ").append(statusText(agent.getStatus())).append("\n");
            if (agent.getCpuUsage() != null) {
                sb.append("  CPU: ").append(String.format("%.1f%%", agent.getCpuUsage())).append("\n");
            }
            if (agent.getMemUsage() != null) {
                sb.append("  内存: ").append(String.format("%.1f%%", agent.getMemUsage())).append("\n");
            }
            if (agent.getDiskUsage() != null) {
                sb.append("  磁盘: ").append(String.format("%.1f%%", agent.getDiskUsage())).append("\n");
            }

            List<AgentTag> agentTags = agentTagRepository.findByAgentId(agent.getId());
            if (!agentTags.isEmpty()) {
                String tagNames = agentTags.stream()
                        .map(at -> tagRepository.findById(at.getTagId()).map(Tag::getName).orElse("unknown"))
                        .collect(Collectors.joining(", "));
                sb.append("  标签: ").append(tagNames).append("\n");
            }
            appendClusterFields(sb, agent.getId());
            sb.append("\n");
        }
        return sb.toString();
    }

    private void appendClusterFields(StringBuilder sb, String agentId) {
        if (customFields == null) return;
        var values = customFields.forAgent(agentId);
        if (values.isEmpty()) return;
        sb.append("  集群自定义字段:\n");
        String cluster = null;
        for (var value : values) {
            if (!value.clusterName().equals(cluster)) {
                cluster = value.clusterName();
                sb.append("    [").append(cluster).append("]\n");
            }
            sb.append("      ").append(value.label()).append(": ")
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
        List<Agent> agents = agentRepository.findByStatus(status).stream().filter(a -> canView(a.getId())).toList();
        if (agents.isEmpty()) {
            return "没有找到状态为 " + statusText(status) + " 的主机";
        }

        StringBuilder sb = new StringBuilder();
        sb.append(statusText(status)).append(" 主机共 ").append(agents.size()).append(" 台:\n\n");
        for (Agent agent : agents) {
            sb.append("- ").append(agent.getHostname()).append(" (").append(agent.getIp()).append(") ID: ").append(agent.getId()).append("\n");
        }
        return sb.toString();
    }

    private String statusText(int status) {
        return switch (status) {
            case 0 -> "离线";
            case 1 -> "在线";
            case 2 -> "不稳定";
            default -> "未知";
        };
    }
}
