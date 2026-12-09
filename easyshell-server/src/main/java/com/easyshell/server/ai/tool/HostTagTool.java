package com.easyshell.server.ai.tool;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.AgentTag;
import com.easyshell.server.model.entity.Tag;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostTagMemberships;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

@Component
public class HostTagTool {

    private final AgentRepository agentRepository;
    private final TagRepository tagRepository;
    private final AgentTagRepository agentTagRepository;

    private final HostAclService hostAclService;
    private final UserRepository users;
    private final HostTagMemberships memberships;
    private Long currentUserId;
    private org.springframework.transaction.support.TransactionTemplate transactions;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformOperationGate gate;

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactions(org.springframework.transaction.PlatformTransactionManager manager) {
        transactions=new org.springframework.transaction.support.TransactionTemplate(manager);
    }

    public HostTagTool(AgentRepository agentRepository, TagRepository tagRepository, AgentTagRepository agentTagRepository,
                       HostAclService hostAclService, UserRepository users, HostTagMemberships memberships) {
        this.agentRepository = agentRepository;
        this.tagRepository = tagRepository;
        this.agentTagRepository = agentTagRepository;
        this.hostAclService = hostAclService;
        this.users = users;
        this.memberships = memberships;
    }

    public HostTagTool forUser(Long userId, String sourceIp) {
        HostTagTool bound = new HostTagTool(agentRepository, tagRepository, agentTagRepository, hostAclService, users, memberships);
        bound.currentUserId = userId;
        bound.transactions = transactions;
        bound.gate = gate;
        return bound;
    }

    private boolean canView(String agentId) {
        return currentUserId != null && currentUserId > 0 && hostAclService.canAccess(currentUserId, agentId);
    }

    private boolean canManage(String agentId) {
        return canView(agentId) && users.findById(currentUserId)
                .filter(u -> Integer.valueOf(1).equals(u.getStatus()))
                .isPresent();
    }

    @Tool(description = "查看指定主机的标签")
    public String getHostTags(@ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId) {
        if (!canView(agentId)) return "错误：无权查看该主机。";
        Agent agent = agentRepository.findById(agentId).orElse(null);
        if (agent == null) {
            return "主机不存在: " + agentId;
        }

        List<AgentTag> agentTags = agentTagRepository.findByAgentId(agentId);
        if (agentTags.isEmpty()) {
            return agent.getHostname() + " 没有任何标签";
        }

        String tagNames = agentTags.stream()
                .map(at -> tagRepository.findById(at.getTagId()).map(Tag::getName).orElse("unknown"))
                .collect(Collectors.joining(", "));

        return agent.getHostname() + " 的标签: " + tagNames;
    }

    @Tool(description = "请求给主机添加标签，如果标签不存在会自动创建。先生成平台操作确认卡，确认后才会执行。")
    public String requestAddHostTag(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId,
            @ToolParam(description = "标签名称") String tagName) {
        return requestAddHostTag(agentId, tagName, null);
    }

    /** Scoped callers pass their frozen generation rather than adopting a newly resolved host. */
    public String requestAddHostTag(String agentId, String tagName, Long expectedGeneration) {
        if (!canManage(agentId)) return "错误：无权管理该主机。";
        if (tagName == null || tagName.isBlank()) return "错误：标签名称不能为空。";
        String blocked = gate == null ? "错误：平台操作确认不可用。" : gate.blockedReason(OrchestrationRun.current());
        if (blocked != null) return blocked;
        var generation = memberships.currentGeneration(agentId);
        if (generation.isEmpty()) return "主机不存在: " + agentId;
        if (expectedGeneration != null && expectedGeneration != generation.getAsLong()) {
            return "Host identity changed. Re-select the host before tagging it.";
        }
        Agent agent = agentRepository.findById(agentId).orElse(null);
        if (agent == null) return "主机不存在: " + agentId;
        var intent = new java.util.LinkedHashMap<String, Object>();
        intent.put("action", "ADD_HOST_TAG"); intent.put("agentId", agentId);
        intent.put("generation", generation.getAsLong());
        intent.put("hostname", agent.getHostname()); intent.put("tagName", tagName);
        return gate.request(OrchestrationRun.current(), currentUserId, intent,
                "添加主机标签", "将给主机添加标签；标签不存在时会自动创建。",
                agent.getHostname(), null,
                () -> writeTag(agentId, generation.getAsLong(), tagName, true));
    }

    @Tool(description = "请求移除主机的指定标签。先生成平台操作确认卡，确认后才会执行。")
    public String requestRemoveHostTag(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId,
            @ToolParam(description = "标签名称") String tagName) {
        if (!canManage(agentId)) return "错误：无权管理该主机。";
        if (tagName == null || tagName.isBlank()) return "错误：标签名称不能为空。";
        String blocked = gate == null ? "错误：平台操作确认不可用。" : gate.blockedReason(OrchestrationRun.current());
        if (blocked != null) return blocked;
        var generation = memberships.currentGeneration(agentId);
        if (generation.isEmpty()) return "主机不存在: " + agentId;
        Agent agent = agentRepository.findById(agentId).orElse(null);
        if (agent == null) return "主机不存在: " + agentId;
        var intent = new java.util.LinkedHashMap<String, Object>();
        intent.put("action", "REMOVE_HOST_TAG"); intent.put("agentId", agentId);
        intent.put("generation", generation.getAsLong());
        intent.put("hostname", agent.getHostname()); intent.put("tagName", tagName);
        return gate.request(OrchestrationRun.current(), currentUserId, intent,
                "移除主机标签", "将从主机移除指定标签。",
                agent.getHostname(), null,
                () -> writeTag(agentId, generation.getAsLong(), tagName, false));
    }

    public String addTagToHost(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId,
            @ToolParam(description = "标签名称") String tagName) {

        return writeCurrentTag(agentId, tagName, true);
    }

    public String removeTagFromHost(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId,
            @ToolParam(description = "标签名称") String tagName) {

        return writeCurrentTag(agentId, tagName, false);
    }

    private String writeCurrentTag(String agentId, String tagName, boolean add) {
        if (!canManage(agentId)) return "错误：无权管理该主机。";
        if (tagName == null || tagName.isBlank()) return "错误：标签名称不能为空。";
        var generation = memberships.currentGeneration(agentId);
        return generation.isEmpty() ? "主机不存在: " + agentId
                : writeTag(agentId, generation.getAsLong(), tagName, add);
    }

    private String writeTag(String agentId, long generation, String tagName, boolean add) {
        if (transactions == null) return "错误：标签管理事务不可用。";
        return transactions.execute(status -> {
            memberships.lockActiveHost(agentId, generation);
            if (!canManage(agentId)) return "错误：无权管理该主机。";
            Agent agent = agentRepository.findById(agentId).orElse(null);
            if (agent == null) return "主机不存在: " + agentId;
            String hostname = agent.getHostname();
            if (add) {
                return memberships.addByName(agentId, generation, tagName, "#1890ff")
                        ? "已为 " + hostname + " 添加标签: " + tagName
                        : hostname + " 已有标签: " + tagName;
            }
            return switch (memberships.removeByName(agentId, generation, tagName)) {
                case TAG_MISSING -> "标签不存在: " + tagName;
                case NOT_ATTACHED -> hostname + " 没有标签: " + tagName;
                case REMOVED -> "已从 " + hostname + " 移除标签: " + tagName;
            };
        });
    }
}
