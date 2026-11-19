package com.easyshell.server.ai.tool;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.AgentTag;
import com.easyshell.server.model.entity.Tag;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.stream.Collectors;

@Component
public class HostTagTool {

    private final AgentRepository agentRepository;
    private final TagRepository tagRepository;
    private final AgentTagRepository agentTagRepository;

    private final HostAclService hostAclService;
    private final UserRepository users;
    private Long currentUserId;
    private org.springframework.transaction.support.TransactionTemplate transactions;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformOperationGate gate;

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactions(org.springframework.transaction.PlatformTransactionManager manager) {
        transactions=new org.springframework.transaction.support.TransactionTemplate(manager);
    }

    public HostTagTool(AgentRepository agentRepository, TagRepository tagRepository, AgentTagRepository agentTagRepository, HostAclService hostAclService, UserRepository users) {
        this.agentRepository = agentRepository;
        this.tagRepository = tagRepository;
        this.agentTagRepository = agentTagRepository;
        this.hostAclService = hostAclService;
        this.users = users;
    }

    public HostTagTool forUser(Long userId, String sourceIp) {
        HostTagTool bound = new HostTagTool(agentRepository, tagRepository, agentTagRepository, hostAclService, users);
        bound.currentUserId = userId;
        bound.transactions = transactions;
        bound.gate = gate;
        return bound;
    }

    private boolean canView(String agentId) {
        return currentUserId != null && currentUserId > 0 && hostAclService.allowed(currentUserId, agentId, HostAclService.Permission.VIEW);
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
        if (!canManage(agentId)) return "错误：无权管理该主机。";
        if (tagName == null || tagName.isBlank()) return "错误：标签名称不能为空。";
        String blocked = gate == null ? "错误：平台操作确认不可用。" : gate.blockedReason(OrchestrationRun.current());
        if (blocked != null) return blocked;
        Agent agent = agentRepository.findById(agentId).orElse(null);
        if (agent == null) return "主机不存在: " + agentId;
        var intent = new java.util.LinkedHashMap<String, Object>();
        intent.put("action", "ADD_HOST_TAG"); intent.put("agentId", agentId);
        intent.put("hostname", agent.getHostname()); intent.put("tagName", tagName.trim());
        return gate.request(OrchestrationRun.current(), currentUserId, intent,
                "添加主机标签", "将给主机添加标签；标签不存在时会自动创建。",
                agent.getHostname(), null,
                () -> addTagToHost(agentId, tagName));
    }

    @Tool(description = "请求移除主机的指定标签。先生成平台操作确认卡，确认后才会执行。")
    public String requestRemoveHostTag(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId,
            @ToolParam(description = "标签名称") String tagName) {
        if (!canManage(agentId)) return "错误：无权管理该主机。";
        if (tagName == null || tagName.isBlank()) return "错误：标签名称不能为空。";
        String blocked = gate == null ? "错误：平台操作确认不可用。" : gate.blockedReason(OrchestrationRun.current());
        if (blocked != null) return blocked;
        Agent agent = agentRepository.findById(agentId).orElse(null);
        if (agent == null) return "主机不存在: " + agentId;
        var intent = new java.util.LinkedHashMap<String, Object>();
        intent.put("action", "REMOVE_HOST_TAG"); intent.put("agentId", agentId);
        intent.put("hostname", agent.getHostname()); intent.put("tagName", tagName.trim());
        return gate.request(OrchestrationRun.current(), currentUserId, intent,
                "移除主机标签", "将从主机移除指定标签。",
                agent.getHostname(), null,
                () -> removeTagFromHost(agentId, tagName));
    }

    @Transactional
    public String addTagToHost(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId,
            @ToolParam(description = "标签名称") String tagName) {

        if (!canManage(agentId)) return "错误：无权管理该主机。";
        if (transactions==null) return "错误：标签管理事务不可用。";
        return transactions.execute(status->addTagLocked(agentId,tagName));
    }

    private String addTagLocked(String agentId,String tagName) {

        if (!canManage(agentId)) return "错误：无权管理该主机。";
        Agent agent = agentRepository.findById(agentId).orElse(null);
        if (agent == null) {
            return "主机不存在: " + agentId;
        }

        Tag tag = tagRepository.findByName(tagName).orElseGet(() -> {
            Tag newTag = new Tag();
            newTag.setName(tagName);
            newTag.setColor("#1890ff");
            return tagRepository.save(newTag);
        });
        tag=tagRepository.lockById(tag.getId()).orElseThrow(()->new IllegalStateException("Tag changed"));

        if (agentTagRepository.existsByAgentIdAndTagId(agentId, tag.getId())) {
            return agent.getHostname() + " 已有标签: " + tagName;
        }

        AgentTag agentTag = new AgentTag();
        agentTag.setAgentId(agentId);
        agentTag.setTagId(tag.getId());
        agentTagRepository.save(agentTag);

        return "已为 " + agent.getHostname() + " 添加标签: " + tagName;
    }

    @Transactional
    public String removeTagFromHost(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId,
            @ToolParam(description = "标签名称") String tagName) {

        if (!canManage(agentId)) return "错误：无权管理该主机。";
        if (transactions==null) return "错误：标签管理事务不可用。";
        return transactions.execute(status->removeTagLocked(agentId,tagName));
    }

    private String removeTagLocked(String agentId,String tagName) {

        if (!canManage(agentId)) return "错误：无权管理该主机。";
        Agent agent = agentRepository.findById(agentId).orElse(null);
        if (agent == null) {
            return "主机不存在: " + agentId;
        }

        Tag tag = tagRepository.findByName(tagName).orElse(null);
        if (tag == null) {
            return "标签不存在: " + tagName;
        }
        tag=tagRepository.lockById(tag.getId()).orElseThrow(()->new IllegalStateException("Tag changed"));

        if (!agentTagRepository.existsByAgentIdAndTagId(agentId, tag.getId())) {
            return agent.getHostname() + " 没有标签: " + tagName;
        }

        agentTagRepository.deleteByAgentIdAndTagId(agentId, tag.getId());
        return "已从 " + agent.getHostname() + " 移除标签: " + tagName;
    }
}
