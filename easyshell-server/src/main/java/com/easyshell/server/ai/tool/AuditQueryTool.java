package com.easyshell.server.ai.tool;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.AuditLog;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.repository.UserRepository;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class AuditQueryTool {

    private final AuditLogService auditLogService;
    private final UserRepository users;
    private final Long currentUserId;

    @Autowired
    public AuditQueryTool(AuditLogService auditLogService, UserRepository users) {
        this(auditLogService, users, null);
    }

    private AuditQueryTool(AuditLogService auditLogService, UserRepository users, Long currentUserId) {
        this.auditLogService = auditLogService;
        this.users = users;
        this.currentUserId = currentUserId;
    }

    public AuditQueryTool forUser(Long userId, String sourceIp) {
        return new AuditQueryTool(auditLogService, users, userId);
    }

    @Tool(description = "查询操作审计日志，可按操作类型过滤。操作类型包括: LOGIN, SCRIPT_EXECUTE, AI_CHAT, SCHEDULED_TASK_EXECUTE 等")
    public String queryAuditLogs(
            @ToolParam(description = "操作类型过滤，为空则查询全部。例如: LOGIN, SCRIPT_EXECUTE, AI_CHAT") String action,
            @ToolParam(description = "返回条数，默认 20") int limit) {
        try {
            if (currentUserId == null || currentUserId <= 0 || users.findById(currentUserId)
                    .filter(user -> Integer.valueOf(1).equals(user.getStatus()))
                    .isEmpty()) return "错误：无权查询审计日志。";
        } catch (RuntimeException ex) {
            return "错误：无权查询审计日志。";
        }
        if (limit <= 0) limit = 20;
        if (limit > 100) limit = 100;
        if (action != null && !action.isBlank() && !action.strip().matches("[A-Za-z0-9_.:-]{1,64}")) {
            return "INVALID_AUDIT_ACTION";
        }

        PageRequest pageable = PageRequest.of(0, limit, Sort.by(Sort.Direction.DESC, "createdAt"));

        Page<AuditLog> page;
        if (action != null && !action.isBlank()) {
            page = auditLogService.findByAction(action.trim(), pageable);
        } else {
            page = auditLogService.findAll(pageable);
        }

        if (page.isEmpty()) {
            return action != null && !action.isBlank()
                    ? "未找到操作类型为 \"" + action + "\" 的审计日志"
                    : "暂无审计日志记录";
        }

        StringBuilder sb = new StringBuilder();
        for (AuditLog log : page.getContent()) {
            // Resource IDs and free-form details can contain personal grants, arguments and raw output.
            if ("ai_ops_authorization".equalsIgnoreCase(log.getResourceType())
                    || "AI_OPS_REPAIR_REVOKE".equalsIgnoreCase(log.getAction())) continue;
            sb.append(String.format("[%s] %s | 用户 ID: %s | 资源类型: %s | 结果: %s\n",
                    StorageTime.iso(log.getCreatedAt()), code(log.getAction()), log.getUserId(),
                    code(log.getResourceType()), code(log.getResult())));
        }
        return sb.isEmpty() ? "本页无可共享的审计记录" : "本页可共享的审计记录：\n" + sb;
    }

    private static String code(String value) {
        return value != null && value.matches("[A-Za-z0-9_.:-]{1,64}") ? value : "-";
    }
}
