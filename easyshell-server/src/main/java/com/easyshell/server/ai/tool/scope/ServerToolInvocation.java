package com.easyshell.server.ai.tool.scope;

import java.util.Objects;
import java.util.function.Supplier;

/** Server-generated call identity, never provider/model arguments. Bound only during admitted execution. */
public final class ServerToolInvocation {
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();
    private ServerToolInvocation() { }
    public static String currentId() {
        return Objects.requireNonNull(CURRENT.get(), "Server tool invocation required");
    }
    public static <T> T call(String id, Supplier<T> callback) {
        Objects.requireNonNull(id);
        String previous = CURRENT.get();
        CURRENT.set(id);
        try { return callback.get(); }
        finally { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
    }
}
