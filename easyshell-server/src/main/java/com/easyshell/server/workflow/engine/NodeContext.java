package com.easyshell.server.workflow.engine;

import com.easyshell.server.workflow.expression.VariableResolver;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Execution context passed to a blocking node executor (§3.3).
 *
 * @param run current run metadata; only the engine changes its state
 * @param nodeRun attempt row, where the executor records task_id, approval_id, and other results
 * @param node node definition
 * @param definition immutable versioned workflow definition
 * @param variables variable store restricted to the node's ancestors (§2.2)
 * @param pool engine thread pool; do not wait for work that cannot run until this executor exits
 * @param cancelled flag set on user cancellation
 * @param nodeCancelled attempt cancellation flag set by the engine on a node timeout
 * @param dryRun preview flag
 * @param eventSink node event destination
 * @param resolver expression variable resolver, backed by variables
 */
public record NodeContext(WorkflowRun run, WorkflowNodeRun nodeRun, WorkflowNode node,
                          WorkflowDefinition definition, VariableStore variables, ExecutorService pool,
                          AtomicBoolean cancelled, AtomicBoolean nodeCancelled, boolean dryRun,
                          Consumer<WorkflowEvent> eventSink, VariableResolver resolver) {

    /** Check once per iteration during long work. This is the sole cancellation checkpoint (§3.10). */
    public boolean isCancelled() {
        return cancelled.get() || nodeCancelled.get();
    }

    public void emit(String type, String message) {
        if (eventSink != null) {
            eventSink.accept(new WorkflowEvent(type, run.getId(), node.getKey(), message, null, java.time.Instant.now()));
        }
    }
}
