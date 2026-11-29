package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.model.dto.AiExecutionRequest;
import com.easyshell.server.ai.model.vo.AiExecutionResult;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class ScriptExecuteTool {

    static final int DEFAULT_TIMEOUT_SECONDS = 600;
    private static final int MIN_TIMEOUT_SECONDS = 60;
    private static final int MAX_TIMEOUT_SECONDS = 3600;

    private final AiExecutionService aiExecutionService;
    private final AgentRepository agentRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SystemConfigRepository systemConfigRepository;

    private final Long currentUserId;
    private final String currentSourceIp;
    private final String currentSessionId;

    @org.springframework.beans.factory.annotation.Autowired
    public ScriptExecuteTool(AiExecutionService aiExecutionService, AgentRepository agentRepository) {
        this(aiExecutionService, agentRepository, null, null, null, null);
    }

    private ScriptExecuteTool(AiExecutionService aiExecutionService, AgentRepository agentRepository,
                              SystemConfigRepository systemConfigRepository, Long userId, String sourceIp, String sessionId) {
        this.aiExecutionService = aiExecutionService;
        this.agentRepository = agentRepository;
        this.systemConfigRepository = systemConfigRepository;
        this.currentUserId = userId;
        this.currentSourceIp = sourceIp;
        this.currentSessionId = sessionId;
    }

    void setSystemConfigRepositoryForTest(SystemConfigRepository systemConfigRepository) {
        this.systemConfigRepository = systemConfigRepository;
    }

    public ScriptExecuteTool forUser(Long userId, String sourceIp) {
        return new ScriptExecuteTool(aiExecutionService, agentRepository, systemConfigRepository, userId, sourceIp, null);
    }

    public ScriptExecuteTool forContext(AiToolContext context) {
        return context == null ? this : new ScriptExecuteTool(aiExecutionService, agentRepository, systemConfigRepository,
                context.userId(), context.sourceIp(), context.sessionId());
    }

    @Tool(description = "在指定主机上执行 Shell 脚本。脚本会经过风险评估：低风险自动执行；中/高风险生成待确认记录，需提交该意图的用户本人在聊天确认卡或任务中心确认；封禁命令直接拒绝，不能通过审批解除。不要声称自己能批准命令，也不要调用任何审批接口。注意：脚本中可能包含 {{variable_name}} 格式的参数占位符，执行前必须检查并通过 parameters 传入对应的值。")
    public String executeScript(
            @ToolParam(description = "要执行的 Shell 脚本内容") String scriptContent,
            @ToolParam(description = "目标主机 ID 列表。必须是真实存在的主机 Agent ID，如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID，不要猜测或编造 ID") List<String> agentIds,
            @ToolParam(description = "脚本用途简述") String description,
            @ToolParam(description = "脚本参数键值对。如果脚本内容中包含 {{variable_name}} 格式的占位符，必须提供对应的参数值。例如：{\"server_ip\": \"192.168.1.1\", \"port\": \"8080\"}。如果脚本不含参数占位符，传 null 即可", required = false) Map<String, String> parameters) {

        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝执行。";
        // Validate all agentIds exist before executing
        if (agentIds == null || agentIds.isEmpty()) {
            return "错误：未指定目标主机。请先调用 listHosts 工具获取可用主机列表。";
        }
        List<String> invalidIds = agentIds.stream()
                .filter(id -> !agentRepository.existsById(id.trim()))
                .toList();
        if (!invalidIds.isEmpty()) {
            return "错误：以下主机 ID 不存在: " + String.join(", ", invalidIds) + "。请调用 listHosts 工具获取正确的主机 ID。";
        }

        AiExecutionRequest request = new AiExecutionRequest();
        request.setScriptContent(scriptContent);
        request.setAgentIds(agentIds);
        request.setDescription(description);
        request.setTimeoutSeconds(resolveDefaultTimeoutSeconds());
        request.setUserId(currentUserId);
        request.setSourceIp(currentSourceIp != null ? currentSourceIp : "ai-chat");
        request.setSessionId(currentSessionId);
        request.setParameters(parameters);

        AiExecutionResult result;
        try {
            result = aiExecutionService.execute(request);
        } catch (com.easyshell.server.common.exception.BusinessException failed) {
            if (com.easyshell.server.service.DispatchProvenanceService.SCOPE_CHANGED.equals(failed.getMessage()))
                return "当前会话绑定的资源成员已变化，执行范围已失效。请不要重试；请新建会话并重新选择目标主机。";
            return "执行失败: " + failed.getMessage();
        }

        return switch (result.getStatus()) {
            case "executed" -> "脚本已自动执行，任务ID: " + result.getTaskId();
            case "pending_approval" -> {
                yield "脚本包含中/高风险命令，已生成待确认记录。任务ID: " + result.getTaskId()
                        + "\n原因: " + result.getMessage()
                        + "\n请告知用户本人需要在聊天输入框上方的确认卡或任务中心确认；确认后不会重复创建任务。";
            }
            case "rejected" -> "脚本被拒绝执行，封禁命令不能通过审批解除。\n原因: " + result.getMessage();
            default -> "执行状态: " + result.getStatus() + " - " + result.getMessage();
        };
    }

    private int resolveDefaultTimeoutSeconds() {
        if (systemConfigRepository != null) {
            try {
                SystemConfig config = systemConfigRepository.findByConfigKey("task.default.timeout").orElse(null);
                if (config != null && config.getConfigValue() != null && !config.getConfigValue().isBlank()) {
                    int parsed = Integer.parseInt(config.getConfigValue().trim());
                    if (parsed > 0) {
                        return Math.max(MIN_TIMEOUT_SECONDS, Math.min(MAX_TIMEOUT_SECONDS, parsed));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return DEFAULT_TIMEOUT_SECONDS;
    }
}
