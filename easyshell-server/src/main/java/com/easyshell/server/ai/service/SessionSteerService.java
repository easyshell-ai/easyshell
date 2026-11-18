package com.easyshell.server.ai.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/** In-memory steering inbox for the currently running turn of one session. */
@Service
public class SessionSteerService {
    private static final int MAX_PENDING = 20;
    private static final int MAX_MESSAGE_CHARS = 20_000;
    private final Map<String, ConcurrentLinkedQueue<String>> pending = new ConcurrentHashMap<>();

    public void enqueue(String sessionId, String message) {
        if (sessionId == null || message == null || message.isBlank()) return;
        String text = message.trim();
        if (text.length() > MAX_MESSAGE_CHARS) text = text.substring(0, MAX_MESSAGE_CHARS);
        ConcurrentLinkedQueue<String> queue = pending.computeIfAbsent(sessionId, ignored -> new ConcurrentLinkedQueue<>());
        while (queue.size() >= MAX_PENDING) queue.poll();
        queue.add(text);
    }

    public List<String> drain(String sessionId) {
        ConcurrentLinkedQueue<String> queue = sessionId == null ? null : pending.get(sessionId);
        if (queue == null) return List.of();
        List<String> drained = new ArrayList<>();
        for (String item = queue.poll(); item != null; item = queue.poll()) drained.add(item);
        if (queue.isEmpty()) pending.remove(sessionId, queue);
        return drained;
    }

    public boolean hasPending(String sessionId) {
        ConcurrentLinkedQueue<String> queue = sessionId == null ? null : pending.get(sessionId);
        return queue != null && !queue.isEmpty();
    }

    public void clear(String sessionId) {
        if (sessionId != null) pending.remove(sessionId);
    }
}
