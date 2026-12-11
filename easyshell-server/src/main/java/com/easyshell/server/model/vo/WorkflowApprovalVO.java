package com.easyshell.server.model.vo;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * Approval response for GET /approvals/pending and POST /approvals/{approvalId}/decision (§6.1).
 *
 * <p>Decode the immutable {@code detailJson} snapshot as {@code detail}, expose
 * {@code decisionComment} as {@code reason}, and look up {@code workflowId}
 * and {@code workflowName} by {@code runId} so the approval center can identify
 * the workflow and node.</p>
 *
 * <p>Return {@code riskMatches} as stored, with matched patterns and no original command text (B2 #13 / C-9).</p>
 */
@Data
@Builder
public class WorkflowApprovalVO {

    private Long id;

    private String runId;

    /** Look up the workflow using run.workflowId so the approval center can display its name. */
    private Long workflowId;

    private String workflowName;

    private String nodeKey;

    /** approval / human-confirm */
    private String nodeType;

    private String title;

    /** Immutable snapshot rendered once at creation and decoded from detail_json. */
    private Map<String, Object> detail;

    /** LOW / MEDIUM / HIGH / BANNED */
    private String riskLevel;

    /** Store matched patterns only. Do not retain the original command text. */
    private String riskMatches;

    /** pending / approved / rejected / timeout / cancelled */
    private String status;

    private String approverRole;

    private Long decidedBy;

    private LocalDateTime decidedAt;

    /** Decision note stored as decisionComment on the entity. */
    private String reason;

    private LocalDateTime expiresAt;

    private LocalDateTime createdAt;

    private boolean canApprove;
    private boolean canReject;
    private String approveUnavailableReason;
    private String rejectUnavailableReason;
}
