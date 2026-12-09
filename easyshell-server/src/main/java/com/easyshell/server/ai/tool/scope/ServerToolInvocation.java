package com.easyshell.server.ai.tool.scope;

import java.util.Objects;
import java.util.function.Supplier;

/** Server-generated call identity, never provider/model arguments. Bound only during admitted execution. */
public final class ServerToolInvocation {
    public record Identity(String id, AiToolContext context, String toolName) { }

    private static final ThreadLocal<Identity> CURRENT = new ThreadLocal<>();
    private ServerToolInvocation() { }
    public static String currentId() {
        return Objects.requireNonNull(current(), "Server tool invocation required").id();
    }
    public static Identity current() { return CURRENT.get(); }

    public static <T> T call(String id, Supplier<T> callback) {
        return call(id, null, null, callback);
    }

    public static <T> T call(String id, AiToolContext context, String toolName, Supplier<T> callback) {
        Identity previous = CURRENT.get();
        CURRENT.set(new Identity(Objects.requireNonNull(id), context, toolName));
        try { return callback.get(); }
        finally { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
    }
}
