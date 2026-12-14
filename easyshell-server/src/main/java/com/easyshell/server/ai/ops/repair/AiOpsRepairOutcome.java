package com.easyshell.server.ai.ops.repair;

/** Published within the persisted status transaction; consumers decide delivery policy. */
public record AiOpsRepairOutcome(long planId, long incidentId, long attemptId, long actorId,
                                 String sessionId, String taskId, State state) {
    public enum State { FAILED, UNKNOWN, NOT_VERIFIED, VERIFIED }
}
