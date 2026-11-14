package com.easyshell.server.ai.team.model;

import java.util.Objects;

/**
 * Only SUCCESS carries text. UNKNOWN has null counts, never fabricated zeroes. KNOWN is a
 * validated provider-native cumulative usage report, not a chunk sum or local estimate.
 * requestMayHaveBeenSent is conservative: true once stream invocation begins, not proof of
 * delivery or remote exit. UNKNOWN after possible sending requires conservative reservation.
 */
public record ModelResult(String text, Status status, Usage usage, boolean requestMayHaveBeenSent) {
    public enum Status { SUCCESS, TRUNCATED, CANCELLED, TIMED_OUT, TOOL_REQUEST_REJECTED, BUDGET_EXCEEDED, FAILED }
    public record Usage(boolean known, Integer promptTokens, Integer completionTokens, Integer totalTokens) {
        public static final Usage UNKNOWN = new Usage(false, null, null, null);
        public Usage {
            if (known ? promptTokens == null || completionTokens == null || totalTokens == null
                    || promptTokens < 0 || completionTokens < 0 || totalTokens < 0
                    || (long) promptTokens + completionTokens != totalTokens
                    : promptTokens != null || completionTokens != null || totalTokens != null) {
                throw new IllegalArgumentException("Invalid usage evidence");
            }
        }
    }
    public ModelResult(String text, Status status, Usage usage) { this(text, status, usage, false); }
    public ModelResult {
        Objects.requireNonNull(text);
        Objects.requireNonNull(status);
        Objects.requireNonNull(usage);
        if (status != Status.SUCCESS && !text.isEmpty()) throw new IllegalArgumentException("Failed result cannot carry text");
    }
    public static ModelResult empty(Status status) { return new ModelResult("", status, Usage.UNKNOWN, false); }
}
