package com.easyshell.server.model.vo;

import java.time.LocalDateTime;

/** One durable host action row. Contains no command output or secret material. */
public record HostActionVO(
        String id,
        String agentId,
        long generation,
        String action,
        String status,
        Long requestedBy,
        String reason,
        LocalDateTime createdAt,
        LocalDateTime sentAt,
        LocalDateTime completedAt,
        String error) {
}
