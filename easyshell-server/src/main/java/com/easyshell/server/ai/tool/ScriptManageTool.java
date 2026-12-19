package com.easyshell.server.ai.tool;

import com.easyshell.server.model.dto.ScriptRequest;
import com.easyshell.server.model.entity.Script;
import com.easyshell.server.service.ScriptService;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

@Component
public class ScriptManageTool {

    private final ScriptService scriptService;

    private final Long currentUserId;
    private final ScriptAccess access;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformOperationGate gate;

    @org.springframework.beans.factory.annotation.Autowired
    public ScriptManageTool(ScriptService scriptService, ScriptAccess access) {
        this(scriptService, access, null);
    }

    private ScriptManageTool(ScriptService scriptService, ScriptAccess access, Long userId) {
        this.scriptService = scriptService;
        this.access = access;
        this.currentUserId = userId;
    }

    public ScriptManageTool forUser(Long userId, String sourceIp) {
        var bound = new ScriptManageTool(scriptService, access, userId);
        bound.gate = gate;
        return bound;
    }

    @Tool(description = "查询脚本库中的所有脚本列表，包括名称、类型、描述等信息")
    public String listScripts() {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝查询。";
        com.easyshell.server.model.entity.User user;
        try {
            user = access.requireActiveUser(currentUserId);
        } catch (BusinessException e) {
            return "错误：无法确定当前用户身份，已拒绝查询。";
        }
        var scripts = scriptService.findLibrarySummaries();
        if (scripts.isEmpty()) {
            return "脚本库中暂无脚本";
        }

        StringBuilder sb = new StringBuilder("脚本列表:\n");
        for (com.easyshell.server.model.vo.ScriptSummaryVO s : scripts) {
            sb.append(String.format("- [ID:%d] %s | 类型: %s | 描述: %s\n",
                    s.id(),
                    s.name(),
                    s.scriptType(),
                    s.description() != null ? s.description() : "无"));
        }
        return sb.toString();
    }

    @Tool(description = "查询指定脚本的详细信息，包括完整的脚本内容")
    public String getScriptDetail(@ToolParam(description = "脚本 ID") Long id) {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝查询。";
        try {
            Script s = access.requireRead(currentUserId, id);
            return String.format("脚本详情:\n名称: %s\nID: %d\n类型: %s\n描述: %s\n是否公开: %s\n创建时间: %s\n\n脚本内容:\n%s",
                        s.getName(), s.getId(), s.getScriptType(),
                        s.getDescription() != null ? s.getDescription() : "无",
                        s.getIsPublic() != null && s.getIsPublic() ? "是" : "否",
                        StorageTime.iso(s.getCreatedAt()),
                        s.getContent());
        } catch (BusinessException e) {
            return "未找到 ID 为 " + id + " 的脚本";
        }
    }

    @Tool(description = "请求创建一个新的脚本并保存到脚本库中。先生成平台操作确认卡，确认后才会执行。")
    public String requestCreateScript(
            @ToolParam(description = "脚本名称") String name,
            @ToolParam(description = "脚本内容") String content,
            @ToolParam(description = "脚本描述") String description) {
        try {
            var invocation = ServerToolInvocation.current();
            if (invocation != null && !"requestCreateScript".equals(invocation.toolName())) return reject();
            if (currentUserId == null || currentUserId <= 0 || gate == null) return reject();
            String blocked = gate.blockedReason(OrchestrationRun.current());
            if (blocked != null) return blocked;
            if (name == null || name.isBlank()) return reject();
            access.requireActiveUser(currentUserId);
        } catch (RuntimeException unavailable) {
            return reject();
        }
        var intent = new java.util.LinkedHashMap<String, Object>();
        intent.put("action", "CREATE_SCRIPT"); intent.put("name", name.trim());
        if (description != null && !description.isBlank()) intent.put("description", description.trim());
        return gate.request(OrchestrationRun.current(), currentUserId, intent,
                name.trim(), null, () -> save(name, content, description));
    }

    private static String reject() {
        ServerToolInvocation.report(Status.REJECTED, "SCRIPT_CREATION_DENIED");
        return "SCRIPT_CREATION_DENIED";
    }

    public String createScript(
            @ToolParam(description = "脚本名称") String name,
            @ToolParam(description = "脚本内容") String content,
            @ToolParam(description = "脚本描述") String description) {
        if (ServerToolInvocation.current() != null) return reject();
        return save(name, content, description);
    }

    private String save(String name, String content, String description) {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝创建脚本。";
        try {
            access.requireActiveUser(currentUserId);
        } catch (RuntimeException denied) {
            return reject();
        }
        try {
            ScriptRequest request = new ScriptRequest();
            request.setName(name);
            request.setContent(content);
            request.setDescription(description);
            request.setScriptType("shell");
            request.setIsPublic(true);

            Script script = scriptService.create(request, currentUserId);
            var invocation = ServerToolInvocation.current();
            if (invocation != null) {
                if (script == null || script.getId() == null || script.getId() <= 0
                        || !currentUserId.equals(script.getCreatedBy()) || !name.equals(script.getName())
                        || content == null || !content.equals(script.getContent())
                        || !java.util.Objects.equals(description, script.getDescription())
                        || !"shell".equals(script.getScriptType()) || !Boolean.TRUE.equals(script.getIsPublic())
                        || TransactionSynchronizationManager.isActualTransactionActive()) return "SCRIPT_CREATION_UNCERTAIN";
                ServerToolInvocation.report(Status.SUCCEEDED, "SCRIPT_CREATED");
            }
            return String.format("脚本创建成功！ID: %d, 名称: %s", script.getId(), script.getName());
        } catch (RuntimeException uncertain) {
            return "SCRIPT_CREATION_UNCERTAIN";
        }
    }
}
