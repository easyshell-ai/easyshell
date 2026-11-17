package com.easyshell.server.ai.service;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** In-process waiter for a persisted user question; late answers are retained for the tool. */
@Service
public class QuestionWaiter {
    public enum Status { ANSWERED, SKIPPED, REJECTED, EXPIRED, TIMEOUT }
    public record Outcome(Status status, String answerJson) {}

    private final Map<String, CompletableFuture<Outcome>> pending = new ConcurrentHashMap<>();
    private final Map<String, Outcome> early = new ConcurrentHashMap<>();

    public Outcome await(String questionId, Duration timeout) {
        Outcome already = early.remove(questionId);
        if (already != null) return already;
        CompletableFuture<Outcome> future = pending.computeIfAbsent(questionId, ignored -> new CompletableFuture<>());
        already = early.remove(questionId);
        if (already != null) {
            pending.remove(questionId, future);
            return already;
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeoutError) {
            pending.remove(questionId, future);
            return new Outcome(Status.TIMEOUT, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            pending.remove(questionId, future);
            return new Outcome(Status.TIMEOUT, null);
        } catch (ExecutionException failed) {
            pending.remove(questionId, future);
            return new Outcome(Status.EXPIRED, null);
        }
    }

    public void complete(String questionId, Outcome outcome) {
        if (questionId == null || outcome == null) return;
        CompletableFuture<Outcome> future = pending.remove(questionId);
        if (future != null) {
            future.complete(outcome);
        } else {
            if (early.size() > 1000) early.clear();
            early.putIfAbsent(questionId, outcome);
        }
    }

    public int pendingCount() { return pending.size(); }
}
