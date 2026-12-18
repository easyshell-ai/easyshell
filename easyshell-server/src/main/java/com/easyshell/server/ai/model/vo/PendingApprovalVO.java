package com.easyshell.server.ai.model.vo;

import com.easyshell.server.ai.ops.repair.AiOpsRepairService;

/** Minimal approval projection for a chat session; never includes command text. */
public record PendingApprovalVO(String id, String name, String riskLevel, String approvalStatus,
                                String createdAt, String sessionId, String confirmationId,
                                String confirmationStatus, String expiresAt, boolean canConfirm,
                                String dispatchedTaskId, String source, boolean eligible,
                                AiOpsRepairService.ApprovalEvidence repairEvidence, AiChatSessionVO.OpsSession opsSession) {
}
