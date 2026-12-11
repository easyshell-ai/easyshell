package com.easyshell.server.workflow.engine;

/**
 * The node was cancelled by run-level cancellation or its own timeout. Mark it cancelled without retrying.
 */
public class NodeCancelledException extends RuntimeException {

    public NodeCancelledException(String message) {
        super(message);
    }
}
