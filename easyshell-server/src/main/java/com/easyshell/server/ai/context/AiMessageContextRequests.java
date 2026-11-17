package com.easyshell.server.ai.context;

/** Request data only. The transactional adapter must authenticate and verify stored boundaries. */
public final class AiMessageContextRequests {
    private AiMessageContextRequests() { }

    public record RevisionRequest(long expectedRevision) { }

    /** Excludes this user message and the suffix that follows it. */
    public record RevertRequest(long messageId, long expectedRevision) { }

    /** BEFORE accepts a user message; THROUGH accepts a completed assistant turn. */
    public record ForkRequest(long messageId, Boundary boundary, long expectedRevision) { }

    public enum Boundary { BEFORE, THROUGH }
}
