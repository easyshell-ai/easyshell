package com.easyshell.server.ai.usage;

import java.time.Instant;

/**
 * Durable legacy-chat boundary. One invocationId per dispatched provider request, reused across
 * stream chunks and lifecycle updates. Team calls remain exclusively in their existing ledger.
 */
@FunctionalInterface
public interface ActualUsageRecorder {
    void record(Observation observation);

    default void admit(Observation running, Request request) {
        throw new IllegalStateException("USAGE_ADMISSION_UNAVAILABLE");
    }

    default void received(String invocationId) {}

    record Request(long actorId, String runId, int iteration, int retry, String snapshotJson) {
        public Request {
            if (actorId <= 0 || runId == null || runId.isBlank() || runId.length() > 64
                    || iteration < 1 || retry < 0 || retry > 1 || snapshotJson == null || snapshotJson.isBlank())
                throw new IllegalArgumentException("INVALID_USAGE_REQUEST");
        }
    }

    enum Outcome { RUNNING, REPORTED, UNKNOWN, NOT_SENT }

    record Observation(String invocationId, String sessionId, String agentIdentityId,
                       String provider, String model, Instant startedAt, Outcome outcome,
                       Long inputTokens, Long outputTokens) {
        public Observation {
            if (invocationId == null || invocationId.isBlank() || invocationId.length() > 128
                    || invocationId.startsWith("team:") || startedAt == null || outcome == null)
                throw new IllegalArgumentException("Invocation identity, time and outcome are required");
            if (sessionId == null || sessionId.isBlank() || sessionId.length() > 64)
                throw new IllegalArgumentException("Chat session identity is required");
            for (String value : new String[]{agentIdentityId, provider, model})
                if (value != null && (value.isBlank() || value.length() > 256))
                    throw new IllegalArgumentException("Invalid usage dimension");
            if (agentIdentityId != null && agentIdentityId.length() > 64)
                throw new IllegalArgumentException("Invalid agent identity");
            // Database precision is microseconds; retries compare the same canonical timestamp.
            startedAt = startedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            if (outcome == Outcome.REPORTED) {
                if (inputTokens == null || outputTokens == null || inputTokens < 0 || outputTokens < 0)
                    throw new IllegalArgumentException("Provider-reported input and output are required");
                Math.addExact(inputTokens, outputTokens);
            } else if (inputTokens != null || outputTokens != null) {
                throw new IllegalArgumentException("Unknown and not-sent observations have no token values");
            }
        }
    }
}
