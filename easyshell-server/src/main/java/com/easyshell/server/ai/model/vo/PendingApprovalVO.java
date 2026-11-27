package com.easyshell.server.ai.model.vo;

/** Minimal approval projection for a chat session; never includes command text. */
public record PendingApprovalVO(String id, String name, String riskLevel, String approvalStatus,
                                String createdAt, String sessionId, String confirmationId,
                                String confirmationStatus, String expiresAt, boolean canConfirm,
                                String dispatchedTaskId, String source) {
}
