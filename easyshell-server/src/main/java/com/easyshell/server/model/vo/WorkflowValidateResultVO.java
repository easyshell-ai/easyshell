package com.easyshell.server.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Validation result (§6.1, POST /{id}/validate): issues[] and a pre-interpolation risk estimate.
 *
 * <p>The UI must label estimatedRisk and riskMatches as estimates; the assessment
 * before dispatch is authoritative (G-16). Store only matched patterns in
 * riskMatches, never original command text (C-9).</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowValidateResultVO {

    private Boolean valid;
    private List<ValidationIssue> issues;
    private String estimatedRisk;
    private List<String> riskMatches;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ValidationIssue {
        private String severity;
        private String code;
        private String message;
        private String nodeKey;

        public static ValidationIssue from(com.easyshell.server.workflow.graph.ValidationIssue issue) {
            return ValidationIssue.builder()
                    .severity(issue.severity().name())
                    .code(issue.code())
                    .message(issue.message())
                    .nodeKey(issue.nodeKey())
                    .build();
        }
    }
}
