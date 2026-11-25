package com.easyshell.server.ai.agent;

import com.easyshell.server.common.exception.BusinessException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

/** Workspace identities are independent of legacy executable template names. */
public final class AgentDefinitionCatalog {
    private AgentDefinitionCatalog() {}

    public static final List<String> KEYS = List.of("expert", "operations", "security");
    public static final Map<String, String> LEGACY_ROLE_MAPPING = Map.of(
            "orchestrator", "expert", "planner", "expert", "analyze", "expert",
            "explore", "operations", "execute", "operations", "reviewer", "security");

    public record Edit(
            @NotBlank @Size(max = 100) String displayName,
            @NotBlank @Size(max = 100000) String systemPrompt,
            @Size(max = 50) String modelProvider,
            @Size(max = 100) String modelName) {}

    /** Immutable value; callers can retain it as the configuration snapshot of a run. */
    public record Slot(String key, String displayName, String systemPrompt,
                       String modelProvider, String modelName,
                       boolean canBePrimary, boolean canBeSubagent) {}

    public record Settings(List<Slot> slots, String defaultAgentKey,
                           Map<String, String> legacyRoleMapping,
                           boolean legacyExecutionIntegrated) {}

    public static void requireKey(String key) {
        if (!KEYS.contains(key)) throw new BusinessException(404, "Unknown workspace agent slot");
    }

    public static Slot defaults(String key) {
        requireKey(key);
        return switch (key) {
            case "expert" -> new Slot(key, "Expert", "你是 EasyShell 专家，负责理解需求、分析问题并协调任务。根据需要自主完成或委派工作，不要求固定的多 Agent 流水线。" + SAFETY, null, null, true, true);
            case "operations" -> new Slot(key, "Operations", "你是 EasyShell 资源管理员，负责主机、集群、脚本和工作流的运维管理，核实目标并清晰报告实际执行结果。" + SAFETY, null, null, true, true);
            case "security" -> new Slot(key, "Security", "你是 EasyShell 安全员，负责风险分析、安全检查和结果验证，给出基于真实证据的建议。" + SAFETY, null, null, true, true);
            default -> throw new IllegalStateException("Unknown workspace agent slot");
        };
    }

    private static final String SAFETY = "主会话或子会话是本次调用关系；三个角色可使用相同的平台工具，必须遵守可信资源范围、用户风险确认和平台派发门禁。不得使用直接 SSH 或宿主 shell 绕过平台。";
}
