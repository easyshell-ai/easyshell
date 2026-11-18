package com.easyshell.server.ai.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/** In-memory steering inbox for the currently running turn of one session. */
@Service
public class SessionSteerService {
    private static final int MAX_PENDING = 20;
    private static final int MAX_MESSAGE_CHARS = 20_000;
    private final Map<String, Gate> gates = new ConcurrentHashMap<>();

    private static final class Gate {
        boolean open;
        final ConcurrentLinkedQueue<Steer> pending = new ConcurrentLinkedQueue<>();
    }

    public record Steer(String id, String text) {}

    /** A run owns the inbox while it is executing; a closed gate rejects new steers. */
    public void open(String sessionId) {
        if (sessionId == null) return;
        Gate gate = gates.computeIfAbsent(sessionId, ignored -> new Gate());
        synchronized (gate) { gate.open = true; }
    }

    /** Accept only while the run is still able to drain the inbox at its next iteration. */
    public String accept(String sessionId, String message) {
        if (sessionId == null || message == null || message.isBlank()) return null;
        String text = message.trim();
        if (text.length() > MAX_MESSAGE_CHARS) text = text.substring(0, MAX_MESSAGE_CHARS);
        Gate gate = gates.get(sessionId);
        if (gate == null) return null;
        synchronized (gate) {
            if (!gate.open) return null;
            while (gate.pending.size() >= MAX_PENDING) gate.pending.poll();
            String id = UUID.randomUUID().toString();
            gate.pending.add(new Steer(id, text));
            return id;
        }
    }

    public void remove(String sessionId, String id) {
        Gate gate = sessionId == null ? null : gates.get(sessionId);
        if (gate == null || id == null) return;
        synchronized (gate) { gate.pending.removeIf(steer -> id.equals(steer.id())); }
    }

    public List<String> drain(String sessionId) {
        Gate gate = sessionId == null ? null : gates.get(sessionId);
        if (gate == null) return List.of();
        synchronized (gate) {
            List<String> drained = new ArrayList<>();
            for (Steer item = gate.pending.poll(); item != null; item = gate.pending.poll()) drained.add(item.text());
            return drained;
        }
    }

    /** Close the inbox and return anything accepted before the close, atomically. */
    public List<String> closeAndDrain(String sessionId) {
        Gate gate = sessionId == null ? null : gates.get(sessionId);
        if (gate == null) return List.of();
        synchronized (gate) {
            gate.open = false;
            List<String> drained = new ArrayList<>();
            for (Steer item = gate.pending.poll(); item != null; item = gate.pending.poll()) drained.add(item.text());
            if (gate.pending.isEmpty()) gates.remove(sessionId, gate);
            return drained;
        }
    }

    public void close(String sessionId) {
        if (sessionId == null) return;
        Gate gate = gates.get(sessionId);
        if (gate == null) return;
        synchronized (gate) {
            // An abnormal end cannot deliver pending steers; drop them so the next
            // run does not replay the already-persisted user message twice.
            gate.open = false;
            gate.pending.clear();
            gates.remove(sessionId, gate);
        }
    }

    public boolean hasPending(String sessionId) {
        Gate gate = sessionId == null ? null : gates.get(sessionId);
        if (gate == null) return false;
        synchronized (gate) { return !gate.pending.isEmpty(); }
    }

    /** Test/helper path: forces a pending item regardless of the run gate. */
    public void enqueue(String sessionId, String message) {
        if (sessionId == null || message == null || message.isBlank()) return;
        open(sessionId);
        accept(sessionId, message);
    }
}
