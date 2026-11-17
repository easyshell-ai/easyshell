package com.easyshell.server.ai.service;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * In-process waiter for human approvals. A blocked AI tool registers before the user can
 * decide; an early decision is retained so the register/await race cannot lose it.
 */
@Service
public class ApprovalWaiter {
    public enum Status { APPROVED, REJECTED, EXPIRED, TIMEOUT }
    public record Outcome(Status status, String taskId) {}

    private final Map<String, CompletableFuture<Outcome>> pending = new ConcurrentHashMap<>();
    private final Map<String, Outcome> early = new ConcurrentHashMap<>();

    public Outcome await(String pendingTaskId, Duration timeout) {
        Outcome already = early.remove(pendingTaskId);
        if (already != null) return already;
        CompletableFuture<Outcome> future = pending.computeIfAbsent(pendingTaskId, ignored -> new CompletableFuture<>());
        // Close the race where complete() arrived between the first read and registration.
        already = early.remove(pendingTaskId);
        if (already != null) {
            pending.remove(pendingTaskId, future);
            return already;
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeoutError) {
            pending.remove(pendingTaskId, future);
            return new Outcome(Status.TIMEOUT, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            pending.remove(pendingTaskId, future);
            return new Outcome(Status.TIMEOUT, null);
        } catch (ExecutionException failed) {
            pending.remove(pendingTaskId, future);
            return new Outcome(Status.EXPIRED, null);
        }
    }

    /** Called after the approval transaction commits, so the waiter observes the dispatched task. */
    public void complete(String pendingTaskId, Outcome outcome) {
        if (pendingTaskId == null || outcome == null) return;
        CompletableFuture<Outcome> future = pending.remove(pendingTaskId);
        if (future != null) {
            future.complete(outcome);
        } else {
            if (early.size() > 1000) early.clear();
            early.putIfAbsent(pendingTaskId, outcome);
        }
    }

    public int pendingCount() { return pending.size(); }
}
