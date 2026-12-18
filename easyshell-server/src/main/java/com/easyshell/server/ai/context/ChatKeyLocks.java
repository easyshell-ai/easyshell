package com.easyshell.server.ai.context;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Local serialization for one operation and one exact key, including callers already waiting. */
public final class ChatKeyLocks {
    private static final class Entry {
        int users;
    }

    private final Map<String, Entry> entries = new HashMap<>();

    public <T> T call(String key, Supplier<T> action) {
        Entry entry;
        synchronized (entries) {
            entry = entries.computeIfAbsent(key, ignored -> new Entry());
            entry.users++;
        }
        // Never run application code under the registry lock, even for colliding keys.
        try {
            synchronized (entry) {
                return action.get();
            }
        } finally {
            synchronized (entries) {
                if (--entry.users == 0) entries.remove(key);
            }
        }
    }

    public void run(String key, Runnable action) {
        call(key, () -> {
            action.run();
            return null;
        });
    }
}
