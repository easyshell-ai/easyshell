package com.easyshell.server.workflow.engine;

/**
 * Node execution result.
 *
 * <p>WAITING means the node suspended itself. It must already have persisted an
 * approval and a waiting node_run and released its thread. The caller maps
 * exceptions to FAILED.</p>
 */
public enum NodeOutcome {

    SUCCEEDED,
    FAILED,
    SKIPPED,
    WAITING
}
