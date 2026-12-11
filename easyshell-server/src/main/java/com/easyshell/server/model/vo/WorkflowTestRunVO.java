package com.easyshell.server.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Single-node test run result (§6.1, POST /runs/{runId}/nodes/{nodeKey}/test-run).
 *
 * <p>M1 previews without dispatch: it runs all six stages in §2.4.3 (static checks,
 * evaluation, and L1 through L4) and returns rendered data and the risk assessment
 * without writing Task or Job rows. Actual dispatch needs run context and agents
 * and was deferred to M2 (E2). The original design restricted renderedScript to
 * the workflow owner through requireWorkflowOwner.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowTestRunVO {

    private String nodeKey;
    private String nodeType;

    /** ok / blocked */
    private String status;

    private String riskLevel;
    private List<String> riskMatches;
    private String riskPolicy;

    /** Full rendered script after L2. Null for a condition node. */
    private String renderedScript;

    /** Evaluated parameters as a map, separate from the full rendered script. */
    private Map<String, String> resolvedParameters;

    /** Result of evaluating the condition node. */
    private Boolean conditionResult;

    /** Number of resolved target agents for script-exec. */
    private Integer targetAgentCount;

    private List<String> warnings;
}
