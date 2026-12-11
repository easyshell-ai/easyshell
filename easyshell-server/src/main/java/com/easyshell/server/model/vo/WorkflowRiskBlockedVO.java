package com.easyshell.server.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Risk gate response for application code 449 (§6.2, WORKFLOW_RISK_BLOCKED / RISK_NEED_APPROVAL).
 *
 * <p>Include only the risk level and matched patterns (B2 #13 / C-9).
 * Exclude {@code RiskAssessment.commandRisks} because its {@code CommandRisk}
 * entries contain original command text.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowRiskBlockedVO {

    private String code;
    private String message;
    private String riskLevel;
    private List<String> riskMatches;
    private String riskPolicy;
    private String nodeKey;
}
