package com.easyshell.server.common.exception;

import com.easyshell.server.model.vo.WorkflowRiskBlockedVO;
import lombok.Getter;

/**
 * Risk gate rejection (§6.2, 449 {@code WORKFLOW_RISK_BLOCKED} / {@code RISK_NEED_APPROVAL}).
 *
 * <p>The response contains only the risk level and matched patterns (B2 #13 / C-9).
 * Do not include {@code RiskAssessment}: each {@code CommandRisk} in commandRisks
 * contains the original command text.</p>
 *
 * <p>Follow the TaskController convention: HTTP 200 with application code 449
 * in the body. The frontend uses the body code to open the approval dialog.</p>
 */
@Getter
public class WorkflowRiskBlockedException extends RuntimeException {

    private final WorkflowRiskBlockedVO blocked;

    public WorkflowRiskBlockedException(WorkflowRiskBlockedVO blocked) {
        super(blocked.getCode() + ": " + blocked.getMessage());
        this.blocked = blocked;
    }
}
