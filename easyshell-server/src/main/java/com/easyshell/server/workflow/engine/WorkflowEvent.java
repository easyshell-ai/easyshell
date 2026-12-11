package com.easyshell.server.workflow.engine;

import java.time.Instant;

/**
 * Workflow event. Before WebSocket support in M1, the shared outlet only logged redacted messages (§6.7.1, outlet 2).
 *
 * @param type RUN_STARTED, NODE_STARTED, NODE_SUCCEEDED, NODE_FAILED, NODE_SKIPPED,
 *             NODE_WAITING, NODE_CANCELLED, APPROVAL_REQUESTED, APPROVAL_DECIDED,
 *             RUN_WAITING, RUN_SUCCEEDED, RUN_FAILED, RUN_CANCELLED, or RUN_TIMEOUT
 * @param runId run ID
 * @param nodeKey associated node, or null for run-level events
 * @param message human-readable message, filtered before publication
 * @param payload structured data, excluded from M1 logs to keep node output private
 * @param at event time
 */
public record WorkflowEvent(String type, String runId, String nodeKey, String message, Object payload,
                            Instant at) {

    public static WorkflowEvent of(String type, String runId, String nodeKey, String message) {
        return new WorkflowEvent(type, runId, nodeKey, message, null, Instant.now());
    }
}
