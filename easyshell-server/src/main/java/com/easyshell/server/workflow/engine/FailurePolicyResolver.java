package com.easyshell.server.workflow.engine;

import com.easyshell.server.workflow.model.FailurePolicy;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowEdge;
import com.easyshell.server.workflow.model.WorkflowNode;

/**
 * Resolve failure policies (§2.8).
 *
 * <p>Use the edge's {@code onUpstreamFailure}, then the node's {@code onFailure},
 * then the definition's {@code defaultOnUpstreamFailure}, then {@code skip}.
 * When upstream policies disagree, use the strictest: ABORT, SKIP, then PARTIAL.
 * Treat unknown values as ABORT so an unrecognized policy cannot continue execution.</p>
 */
public final class FailurePolicyResolver {

    private FailurePolicyResolver() {
    }

    /** Failure policy for this incoming edge. */
    public static FailurePolicy resolve(WorkflowEdge edge, WorkflowNode downstream, WorkflowDefinition def) {
        String code = null;
        if (edge != null && edge.getOnUpstreamFailure() != null && !edge.getOnUpstreamFailure().isBlank()) {
            code = edge.getOnUpstreamFailure();
        } else if (downstream != null && downstream.getOnFailure() != null && !downstream.getOnFailure().isBlank()) {
            code = downstream.getOnFailure();
        } else if (def != null) {
            code = def.defaultOnUpstreamFailureOrSkip();
        }
        FailurePolicy policy = FailurePolicy.fromCode(code);
        return policy == null ? FailurePolicy.ABORT : policy;   // fail-closed
    }

    /** Policy for this node's own failure: abort ends the run; skip and partial record the failure and continue. */
    public static FailurePolicy ownFailure(WorkflowNode node, WorkflowDefinition def) {
        String code = node != null && node.getOnFailure() != null && !node.getOnFailure().isBlank()
                ? node.getOnFailure()
                : def != null ? def.defaultOnUpstreamFailureOrSkip() : FailurePolicy.SKIP.code();
        FailurePolicy policy = FailurePolicy.fromCode(code);
        return policy == null ? FailurePolicy.ABORT : policy;
    }
}
