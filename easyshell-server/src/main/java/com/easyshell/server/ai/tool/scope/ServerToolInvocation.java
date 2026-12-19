package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.orchestrator.ToolOutcome;

import java.util.Objects;
import java.util.function.Supplier;

/** Server-generated call identity, never provider/model arguments. Bound only during admitted execution. */
public final class ServerToolInvocation {
    public record Identity(String id, AiToolContext context, String toolName) { }

    /** Internal only. A failed callback can still have a committed business receipt. */
    public record Captured<T>(T value, ToolOutcome outcome, boolean admitted, RuntimeException failure) { }

    private static final class Frame {
        final Identity identity;
        boolean admitted;
        ToolOutcome outcome;

        Frame(Identity identity) { this.identity = identity; }
    }

    private static final ThreadLocal<Frame> CURRENT = new ThreadLocal<>();
    private ServerToolInvocation() { }
    public static String currentId() {
        return Objects.requireNonNull(current(), "Server tool invocation required").id();
    }
    public static Identity current() {
        var frame = CURRENT.get();
        return frame == null ? null : frame.identity;
    }

    /** Mark the boundary before a possible mutation, not a grant to execute it. */
    public static void admitted() {
        var frame = CURRENT.get();
        if (frame != null) frame.admitted = true;
    }

    /** Only the first report from the active, context-bound callback is retained. */
    public static boolean report(ToolOutcome.Status status, String code) {
        var frame = CURRENT.get();
        if (frame == null || frame.identity.context() == null || frame.outcome != null) return false;
        try {
            frame.outcome = new ToolOutcome(frame.identity.id(), frame.identity.toolName(), status, code);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public static <T> T call(String id, Supplier<T> callback) {
        return call(id, null, null, callback);
    }

    public static <T> T call(String id, AiToolContext context, String toolName, Supplier<T> callback) {
        var result = capture(id, context, toolName, callback);
        if (result.failure() != null) throw result.failure();
        return result.value();
    }

    public static <T> Captured<T> capture(String id, AiToolContext context, String toolName, Supplier<T> callback) {
        var previous = CURRENT.get();
        var frame = new Frame(new Identity(Objects.requireNonNull(id), context, toolName));
        CURRENT.set(frame);
        try {
            T value = null;
            RuntimeException failure = null;
            try { value = callback.get(); }
            catch (RuntimeException error) { failure = error; }
            if (frame.admitted && frame.outcome == null) report(ToolOutcome.Status.UNKNOWN, "OUTCOME_UNKNOWN");
            return new Captured<>(value, frame.outcome, frame.admitted, failure);
        }
        finally { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
    }
}
