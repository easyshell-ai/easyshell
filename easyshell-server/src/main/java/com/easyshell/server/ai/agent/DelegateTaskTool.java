package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.service.ChatModelFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class DelegateTaskTool {

    private final AgentDefinitionRepository agentDefinitionRepository;
    private final BackgroundTaskManager backgroundTaskManager;
    private final OrchestratorEngine orchestratorEngine;
    private final ChatModelFactory chatModelFactory;
    private final Long userId;
    private final String sourceIp;
    private AgentExecutionResolver agentExecutionResolver;
    private com.easyshell.server.ai.service.AiDelegatedSessionService delegatedSessions;
    private com.easyshell.server.ai.tool.scope.AiToolContext context;
    private boolean finalWorkspace;

    @org.springframework.beans.factory.annotation.Autowired
    public void setEnvironment(org.springframework.core.env.Environment environment) {
        finalWorkspace = environment.acceptsProfiles(org.springframework.core.env.Profiles.of("workspace-final"));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setDelegatedSessions(com.easyshell.server.ai.service.AiDelegatedSessionService service) {
        this.delegatedSessions = service;
    }

    public DelegateTaskTool forContext(com.easyshell.server.ai.tool.scope.AiToolContext context) {
        DelegateTaskTool scoped = forUser(context.userId(), context.sourceIp());
        scoped.context = context;
        return scoped;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setAgentExecutionResolver(AgentExecutionResolver resolver) {
        this.agentExecutionResolver = resolver;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DelegateTaskTool(
            AgentDefinitionRepository agentDefinitionRepository,
            BackgroundTaskManager backgroundTaskManager,
            @Lazy OrchestratorEngine orchestratorEngine,
            ChatModelFactory chatModelFactory) {
        this(agentDefinitionRepository, backgroundTaskManager, orchestratorEngine, chatModelFactory, null, null);
    }

    private DelegateTaskTool(AgentDefinitionRepository agentDefinitionRepository, BackgroundTaskManager backgroundTaskManager,
                             OrchestratorEngine orchestratorEngine, ChatModelFactory chatModelFactory, Long userId, String sourceIp) {
        this.agentDefinitionRepository = agentDefinitionRepository;
        this.backgroundTaskManager = backgroundTaskManager;
        this.orchestratorEngine = orchestratorEngine;
        this.chatModelFactory = chatModelFactory;
        this.userId = userId;
        this.sourceIp = sourceIp;
    }

    public DelegateTaskTool forUser(Long userId, String sourceIp) {
        DelegateTaskTool scoped = new DelegateTaskTool(agentDefinitionRepository, backgroundTaskManager, orchestratorEngine, chatModelFactory, userId, sourceIp);
        scoped.agentExecutionResolver = agentExecutionResolver;
        scoped.delegatedSessions = delegatedSessions;
        scoped.finalWorkspace = finalWorkspace;
        return scoped;
    }

    @Tool(description = "按需委派任务给 expert（分析协调）、operations（资源运维）或 security（安全审查）。三个槽位能力相同，均可主可子，子任务可继续委派。继承当前资源范围与风险门禁；简单查询直接处理。委派总是异步立即返回 childSessionId/runId，不要等待；可以连续委派多个子任务，需要结果时再用 getTaskResult(runId) 读取。返回 JSON 的 status/content 是最终权威结果；只有 FAILED/CANCELLED 才表示失败，不要把中间进度或部分文本描述为失败或中断。")
    public String delegateTask(
            @ToolParam(description = "正式Agent槽位：expert / operations / security") String agentType,
            @ToolParam(description = "任务描述（简要说明）") String description,
            @ToolParam(description = "详细任务提示词，提供足够的上下文和具体要求") String prompt,
            @ToolParam(description = "兼容参数；当前始终异步执行并立即返回 childSessionId 与 runId，无需等待") boolean async) {

        if (userId == null || userId <= 0) return "错误：无法确定当前用户身份，已拒绝委派。";
        if (agentType == null || agentType.isBlank()) return "错误: 请选择Agent类型: " + String.join(", ", AgentDefinitionCatalog.KEYS);
        if (!AgentDefinitionCatalog.KEYS.contains(agentType)) {
            return "错误: 不支持的Agent类型。当前可用类型: " + String.join(", ", AgentDefinitionCatalog.KEYS);
        }
        String stableType = agentType;
        log.info("DelegateTask invoked: sessionId={}, type={}, async={}",
                context == null ? null : context.sessionId(), stableType == null ? "custom" : stableType, async);

        var availableAgents = AgentDefinitionCatalog.KEYS;
        AgentDefinition agentDef = agentExecutionResolver == null ? null
                : agentExecutionResolver.delegation(agentType, null);
        if (agentDef == null) {
            return "错误: 未找到可用的Agent类型 '" + agentType + "'。当前可用类型: " + String.join(", ", availableAgents);
        }

        if (stableType == null && "primary".equals(agentDef.getMode())) {
            return "错误: 不能委派给主Agent";
        }

        try {
            if (delegatedSessions != null) {
                if (context == null) return "错误：缺少父会话上下文，已拒绝委派。";
                var delegated = delegatedSessions.delegate(context, agentDef, description, prompt, true);
                return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(delegated);
            }
            return "错误：持久委派服务不可用，已拒绝委派。";
        } catch (Exception e) {
            log.error("DelegateTask failed: sessionId={}, type={}, failureType={}",
                    context == null ? null : context.sessionId(), stableType == null ? "custom" : stableType, e.getClass().getSimpleName());
            return "委派任务失败，请查看子会话状态。";
        }
    }
}
