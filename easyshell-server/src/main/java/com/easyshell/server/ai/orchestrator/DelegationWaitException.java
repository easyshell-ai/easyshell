package com.easyshell.server.ai.orchestrator;

/** Internal signal: a synchronous delegated child stopped for user input. */
public class DelegationWaitException extends RuntimeException {
    private final String childSessionId;
    private final String childRunId;
    private final String childContinuationId;

    public DelegationWaitException(String childSessionId, String childRunId, String childContinuationId) {
        super("Delegated child is waiting for user input");
        this.childSessionId = childSessionId;
        this.childRunId = childRunId;
        this.childContinuationId = childContinuationId;
    }

    public String childSessionId() { return childSessionId; }
    public String childRunId() { return childRunId; }
    public String childContinuationId() { return childContinuationId; }
}
