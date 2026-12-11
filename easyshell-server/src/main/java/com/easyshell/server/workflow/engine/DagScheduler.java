package com.easyshell.server.workflow.engine;

import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.workflow.model.NodeType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Find ready nodes for the next wave, following {@code ai/orchestrator/DagExecutor.findReadySteps}.
 * A pending node is ready once every incoming edge's source has reached an outcome.
 *
 * <p>Use the latest persisted {@code workflow_node_run} attempt for each node.
 * Failed attempts are eligible if they have retries left and {@code retryDue} allows
 * them past backoff. A skipped upstream node also has an outcome; the downstream
 * failure policy decides whether to skip or continue (§2.8).</p>
 */
public final class DagScheduler {

    /** Upstream statuses that already have an outcome and no longer block this wave. */
    private static final Set<String> SETTLED = Set.of(
            "succeeded", "failed", "skipped", "cancelled", "timeout");

    private DagScheduler() {
    }

    /** Latest attempt row for each nodeKey. */
    public static Map<String, com.easyshell.server.model.entity.WorkflowNodeRun> latestByKey(
            List<com.easyshell.server.model.entity.WorkflowNodeRun> rows) {
        Map<String, com.easyshell.server.model.entity.WorkflowNodeRun> latest = new LinkedHashMap<>();
        for (com.easyshell.server.model.entity.WorkflowNodeRun row : rows) {
            com.easyshell.server.model.entity.WorkflowNodeRun current = latest.get(row.getNodeKey());
            if (current == null || row.getAttempt() >= current.getAttempt()) {
                latest.put(row.getNodeKey(), row);
            }
        }
        return latest;
    }

    /**
     * Return nodes ready for this wave in definition order for testing and audit.
     *
     * @param retryDue predicate indicating that a node's retry backoff has elapsed;
     *     {@code n -> true} allows immediate retries
     */
    public static List<WorkflowNode> findReady(WorkflowDefinition def,
                                        Map<String, com.easyshell.server.model.entity.WorkflowNodeRun> latest,
                                        Predicate<WorkflowNode> retryDue) {
        List<WorkflowNode> ready = new ArrayList<>();
        for (WorkflowNode node : def.getNodes()) {
            com.easyshell.server.model.entity.WorkflowNodeRun row = latest.get(node.getKey());
            if (row == null) {
                // A node that has never started is ready once all incoming sources have outcomes.
                if (allPredecessorsSettled(def, node, latest)) {
                    ready.add(node);
                }
                continue;
            }
            String status = row.getStatus();
            if ("pending".equals(status) || "running".equals(status) || "waiting".equals(status)) {
                continue;   // A node is already in progress. Resume wakes waiting nodes separately.
            }
            if ("failed".equals(status) || "timeout".equals(status)) {
                // Retry only when attempts remain and backoff has elapsed.
                if (hasRetryRemaining(node, row) && retryDue.test(node)) {
                    ready.add(node);
                }
                continue;
            }
            // Succeeded, skipped, and cancelled nodes are terminal and do not become ready again.
        }
        return ready;
    }

    private static boolean allPredecessorsSettled(WorkflowDefinition def, WorkflowNode node,
                                           Map<String, com.easyshell.server.model.entity.WorkflowNodeRun> latest) {
        for (var edge : def.inEdges(node.getKey())) {
            com.easyshell.server.model.entity.WorkflowNodeRun upstream = latest.get(edge.getFrom());
            if (upstream == null) {
                return false;   // The upstream node has not started yet.
            }
            if (!SETTLED.contains(upstream.getStatus())) {
                return false;   // The upstream node is still pending, running, or waiting.
            }
        }
        return true;
    }

    /** Detect failed nodes with retries left so drive() knows whether to wait for backoff or stop. */
    public static boolean hasPendingRetry(WorkflowDefinition def,
                                          Map<String, com.easyshell.server.model.entity.WorkflowNodeRun> latest) {
        for (WorkflowNode node : def.getNodes()) {
            com.easyshell.server.model.entity.WorkflowNodeRun row = latest.get(node.getKey());
            if (row == null) {
                continue;
            }
            String status = row.getStatus();
            if ("failed".equals(status) || "timeout".equals(status)) {
                if (hasRetryRemaining(node, row)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A timed-out external call may already be accepted; no blind automatic replay. */
    public static boolean automaticRetryAllowed(WorkflowNode node) {
        return node.nodeType() != NodeType.SCRIPT_EXEC && node.nodeType() != NodeType.NOTIFY
                && node.nodeType() != NodeType.CODE;
    }

    /** The persisted error message starts with the error code followed by a colon. */
    public static boolean hasRetryRemaining(WorkflowNode node,
            com.easyshell.server.model.entity.WorkflowNodeRun row) {
        if (!("failed".equals(row.getStatus()) || "timeout".equals(row.getStatus()))) {
            return false;
        }
        String error = row.getErrorMessage();
        int attempt = row.getAttempt() == null ? 1 : row.getAttempt();
        return automaticRetryAllowed(node)
                && (error == null || !error.startsWith("WAITING_UNSUPPORTED:"))
                && attempt < node.retryMaxOrDefault(0) + 1;
    }
}
