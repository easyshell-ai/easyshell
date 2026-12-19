package com.easyshell.server.ai.tool;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostTagMemberships;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class HostTagTool {

    private final AgentRepository agentRepository;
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

    public HostTagTool(AgentRepository agentRepository, AgentTagRepository agentTagRepository,
                       HostAclService hostAclService, UserRepository users, HostTagMemberships memberships) {
        this.agentRepository = agentRepository;
        this.agentTagRepository = agentTagRepository;
        this.hostAclService = hostAclService;
        this.users = users;
        this.memberships = memberships;
    }

    public HostTagTool forUser(Long userId, String sourceIp) {
        HostTagTool bound = new HostTagTool(agentRepository, agentTagRepository, hostAclService, users, memberships);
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
        var generation = hostAclService.activeGeneration(currentUserId, agentId);
        if (generation.isEmpty()) return "错误：无权查看该主机。";
        Agent agent = agentRepository.findById(agentId).orElse(null);
        if (agent == null) {
            return "主机不存在: " + agentId;
        }

        if (!agentId.equals(agent.getId())) throw HostInventory.unavailable();
        var agentTags = HostInventory.labels(agentTagRepository, List.of(agentId), false).getOrDefault(agentId, List.of());
        if (!hostAclService.isActiveGeneration(currentUserId, agentId, generation.getAsLong())) throw HostInventory.unavailable();
        if (agentTags.isEmpty()) {
            return agent.getHostname() + " 没有任何标签";
        }

        return agent.getHostname() + " 的标签: " + String.join(", ", agentTags);
    }

    @Tool(description = "请求给主机添加标签，如果标签不存在会自动创建。先生成平台操作确认卡，确认后才会执行。")
    public String requestAddHostTag(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId,
            @ToolParam(description = "标签名称") String tagName) {
        return requestAddHostTag(agentId, tagName, null);
    }

    /** Scoped callers pass their frozen generation rather than adopting a newly resolved host. */
    public String requestAddHostTag(String agentId, String tagName, Long expectedGeneration) {
        return requestTag(agentId, tagName, expectedGeneration, true);
    }

    @Tool(description = "请求移除主机的指定标签。先生成平台操作确认卡，确认后才会执行。")
    public String requestRemoveHostTag(
            @ToolParam(description = "目标主机的 Agent ID。如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID") String agentId,
            @ToolParam(description = "标签名称") String tagName) {
        return requestTag(agentId, tagName, null, false);
    }

    private String requestTag(String agentId, String tagName, Long expectedGeneration, boolean add) {
        long generation;
        String hostname;
        try {
            var invocation = ServerToolInvocation.current();
            String tool = expectedGeneration != null ? "requestAddSelectedHostTag" : add ? "requestAddHostTag" : "requestRemoveHostTag";
            if (invocation != null && !tool.equals(invocation.toolName())) return reject("HOST_TAG_DENIED");
            if (!canManage(agentId)) return reject("HOST_TAG_DENIED");
            if (tagName == null || tagName.isBlank()) return reject("HOST_TAG_INVALID");
            if (gate == null || transactions == null) return reject("HOST_TAG_UNAVAILABLE");
            String blocked = gate.blockedReason(OrchestrationRun.current());
            if (blocked != null) return blocked;
            generation = memberships.currentGeneration(agentId).orElseThrow();
            if (expectedGeneration != null && expectedGeneration != generation) return reject("HOST_TAG_TARGET_CHANGED");
            Agent agent = agentRepository.findById(agentId).orElseThrow();
            if (!agentId.equals(agent.getId()) || agent.getHostname() == null) return reject("HOST_TAG_TARGET_CHANGED");
            hostname = agent.getHostname();
        } catch (RuntimeException unavailable) {
            return reject("HOST_TAG_UNAVAILABLE");
        }
        var intent = java.util.Map.<String, Object>of("action", add ? "ADD_HOST_TAG" : "REMOVE_HOST_TAG",
                "agentId", agentId, "generation", generation, "hostname", hostname, "tagName", tagName);
        return gate.request(OrchestrationRun.current(), currentUserId, intent, hostname, null,
                () -> writeTag(agentId, generation, tagName, add));
    }

    private static String reject(String code) {
        ServerToolInvocation.report(Status.REJECTED, code);
        return code;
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
        if (ServerToolInvocation.current() != null) return reject("HOST_TAG_DENIED");
        if (!canManage(agentId)) return "错误：无权管理该主机。";
        if (tagName == null || tagName.isBlank()) return "错误：标签名称不能为空。";
        var generation = memberships.currentGeneration(agentId);
        return generation.isEmpty() ? "主机不存在: " + agentId
                : writeTag(agentId, generation.getAsLong(), tagName, add);
    }

    private record TagChange(boolean changed, String response) {}

    private String writeTag(String agentId, long generation, String tagName, boolean add) {
        if (transactions == null) return "错误：标签管理事务不可用。";
        try {
            TagChange result = transactions.execute(status -> {
                memberships.lockActiveHost(agentId, generation);
                if (!canManage(agentId)) return new TagChange(false, reject("HOST_TAG_DENIED"));
                Agent agent = agentRepository.findById(agentId).orElse(null);
                if (agent == null || (ServerToolInvocation.current() != null && !agentId.equals(agent.getId())))
                    return new TagChange(false, reject("HOST_TAG_TARGET_CHANGED"));
                String hostname = agent.getHostname();
                TagChange change;
                if (add) {
                    change = memberships.addByName(agentId, generation, tagName, "#1890ff")
                            ? new TagChange(true, "已为 " + hostname + " 添加标签: " + tagName)
                            : new TagChange(false, hostname + " 已有标签: " + tagName);
                } else {
                    change = switch (memberships.removeByName(agentId, generation, tagName)) {
                        case TAG_MISSING -> new TagChange(false, "标签不存在: " + tagName);
                        case NOT_ATTACHED -> new TagChange(false, hostname + " 没有标签: " + tagName);
                        case REMOVED -> new TagChange(true, "已从 " + hostname + " 移除标签: " + tagName);
                    };
                }
                if (status.isRollbackOnly() || !status.isNewTransaction()) return new TagChange(false, "HOST_TAG_UNCERTAIN");
                return change;
            });
            if (result.changed()) {
                ServerToolInvocation.report(Status.SUCCEEDED, add ? "HOST_TAG_ADDED" : "HOST_TAG_REMOVED");
            }
            return result.response();
        } catch (RuntimeException failure) {
            return "HOST_TAG_UNCERTAIN";
        }
    }
}
