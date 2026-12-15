package com.easyshell.server.monitor.service;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiPredicate;

/** Local dispatch ownership. The database probe lock remains authoritative across servers. */
final class MonitorRunWindow {
    private static final class Flight {
        final boolean shell;
        Long queuedVersion;
        Long followUp;

        Flight(boolean shell, Long queuedVersion) {
            this.shell = shell;
            this.queuedVersion = queuedVersion;
        }
    }

    private final Map<Long, Flight> running = new HashMap<>();
    private final BiPredicate<Long, Long> enqueue;

    MonitorRunWindow(BiPredicate<Long, Long> enqueue) {
        this.enqueue = enqueue;
    }

    /** A keyed network request has already claimed its run in the caller's transaction. */
    boolean add(long id) {
        return add(id, false, null);
    }

    synchronized boolean add(long id, boolean shell, Long manualNetworkVersion) {
        Flight current = running.get(id);
        if (current == null) {
            running.put(id, new Flight(shell, manualNetworkVersion));
            return true;
        }
        if (!current.shell && manualNetworkVersion != null && !manualNetworkVersion.equals(current.queuedVersion)) {
            current.followUp = manualNetworkVersion;
        }
        return false;
    }

    synchronized void starting(long id) {
        running.get(id).queuedVersion = null;
    }

    synchronized void remove(long id) {
        Flight current = running.get(id);
        if (current == null) return;
        if (current.followUp != null) {
            // Transfer the marker atomically. Enqueue only; never acquire the database lock here.
            current.queuedVersion = current.followUp;
            current.followUp = null;
            if (enqueue.test(id, current.queuedVersion)) return;
        }
        running.remove(id);
    }
}
