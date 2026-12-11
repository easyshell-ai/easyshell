package com.easyshell.server.workflow.engine;

import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.workflow.graph.ValidationIssue;

import java.util.List;

/**
 * Node executor contract (§3.3), with one implementation per node type selected by {@link NodeExecutorRegistry}.
 */
public interface NodeExecutor {

    NodeType supports();

    /** Validate node configuration at publication. Error codes appear in the issues panel. */
    default void validate(WorkflowNode node, WorkflowDefinition def, ValidationIssue.Sink issues) {
    }

    /**
     * Execute synchronously. WAITING means the node suspended itself; persist the
     * suspension and release the thread before returning. The caller maps thrown
     * exceptions to FAILED. Check {@code ctx.isCancelled()} during long operations.
     */
    NodeOutcome execute(NodeContext ctx);

    /** Retryability (§3.12): timeouts, network or I/O errors, and disconnected agents may be retried; type, validation, BANNED, permission, and attempt conflicts may not. */
    default boolean retryable(Throwable t) {
        return false;
    }
}
