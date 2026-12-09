package com.easyshell.server.ai.tool;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.inventory.HostInventoryService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class SoftwareDetectTool {
    private final HostInventoryService inventory;
    private final Long currentUserId;

    @org.springframework.beans.factory.annotation.Autowired
    public SoftwareDetectTool(HostInventoryService inventory) {
        this(inventory, null);
    }

    private SoftwareDetectTool(HostInventoryService inventory, Long userId) {
        this.inventory = inventory;
        this.currentUserId = userId;
    }

    public SoftwareDetectTool forUser(Long userId, String sourceIp) {
        return new SoftwareDetectTool(inventory, userId);
    }

    @Tool(description = "Start the same built-in software and system collection available from the host details. Returns a task ID, not a completed inventory.")
    public String detectSoftware(@ToolParam(description = "Agent ID of the host the user asked to inventory") String agentId) {
        if (currentUserId == null || currentUserId <= 0) return "错误：无法确定当前用户身份，已拒绝执行。";
        try {
            return "Inventory collection submitted. Task ID: " + inventory.collect(agentId, currentUserId);
        } catch (BusinessException failure) {
            return "Could not start inventory collection: " + failure.getMessage();
        }
    }
}
