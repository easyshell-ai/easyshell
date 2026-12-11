package com.easyshell.server.workflow.engine;

/**
 * Attempt claim collision (MF-10 / §3.6). uk_node_run prevents a second INSERT
 * for an attempt already claimed in this JVM or by an earlier executor before
 * adoption. Abandon the claim and terminate the run. Without a visible node_run
 * row, the next findReady could see pending again and retry the same INSERT
 * indefinitely without backoff or logging.
 */
public class AttemptConflictException extends RuntimeException {

    private final String runId;
    private final String nodeKey;
    private final int attempt;

    public AttemptConflictException(String runId, String nodeKey, int attempt) {
        super("attempt 冲突: run=" + runId + " node=" + nodeKey + " attempt=" + attempt);
        this.runId = runId;
        this.nodeKey = nodeKey;
        this.attempt = attempt;
    }

    public String getRunId() {
        return runId;
    }

    public String getNodeKey() {
        return nodeKey;
    }

    public int getAttempt() {
        return attempt;
    }
}
