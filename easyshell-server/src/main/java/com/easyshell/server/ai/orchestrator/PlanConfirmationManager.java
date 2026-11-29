package com.easyshell.server.ai.orchestrator;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

@Slf4j
@Component
public class PlanConfirmationManager {

    public record PendingPlan(String planId, Long actorId, CompletableFuture<Boolean> future) {}

    private final ConcurrentHashMap<String, PendingPlan> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingPlan> stepCheckpoints = new ConcurrentHashMap<>();

    public PendingPlan waitForConfirmation(String sessionId, int timeoutSeconds) {
        throw new IllegalArgumentException("Execution actor is required");
    }

    public PendingPlan waitForConfirmation(String sessionId, Long actorId, int timeoutSeconds) {
        requireActor(actorId);
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        PendingPlan registration = new PendingPlan(UUID.randomUUID().toString(), actorId, future);
        if (pending.putIfAbsent(sessionId, registration) != null) {
            throw new IllegalStateException("A plan is already awaiting confirmation for this session");
        }
        future.whenComplete((result, ex) -> pending.remove(sessionId, registration));
        future.orTimeout(timeoutSeconds, TimeUnit.SECONDS);
        return registration;
    }

    public boolean confirm(String sessionId, String planId) {
        return false;
    }

    public boolean reject(String sessionId, String planId) {
        return false;
    }

    public boolean confirm(String sessionId, String planId, Long actorId) {
        return complete(sessionId, planId, actorId, true);
    }

    public boolean reject(String sessionId, String planId, Long actorId) {
        return complete(sessionId, planId, actorId, false);
    }

    private boolean complete(String sessionId, String planId, Long actorId, boolean accepted) {
        PendingPlan registration = pending.get(sessionId);
        if (registration == null || actorId == null || !actorId.equals(registration.actorId())
                || planId == null || !registration.planId().equals(planId)) {
            return false;
        }
        // Future completion arbitrates atomically against timeout, cancellation and replay.
        return registration.future().complete(accepted);
    }

    // --- Step-level checkpoint methods for DAG workflow ---

    private String stepCheckpointKey(String sessionId, int stepIndex) {
        return sessionId + ":step:" + stepIndex;
    }

    public CompletableFuture<Boolean> waitForStepCheckpoint(String sessionId, int stepIndex, int timeoutSeconds) {
        throw new IllegalArgumentException("Execution actor is required");
    }

    public CompletableFuture<Boolean> waitForStepCheckpoint(String sessionId, int stepIndex, Long actorId, int timeoutSeconds) {
        requireActor(actorId);
        String key = stepCheckpointKey(sessionId, stepIndex);
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        PendingPlan registration = new PendingPlan(UUID.randomUUID().toString(), actorId, future);
        if (stepCheckpoints.putIfAbsent(key, registration) != null) {
            throw new IllegalStateException("A step is already awaiting confirmation");
        }
        future.whenComplete((result, ex) -> stepCheckpoints.remove(key, registration));
        future.orTimeout(timeoutSeconds, TimeUnit.SECONDS);
        return future;
    }

    public void confirmStepCheckpoint(String sessionId, int stepIndex) {
        throw new IllegalArgumentException("Execution actor is required");
    }

    public void rejectStepCheckpoint(String sessionId, int stepIndex) {
        throw new IllegalArgumentException("Execution actor is required");
    }

    public void confirmStepCheckpoint(String sessionId, int stepIndex, Long actorId) {
        completeStep(sessionId, stepIndex, actorId, true);
    }

    public void rejectStepCheckpoint(String sessionId, int stepIndex, Long actorId) {
        completeStep(sessionId, stepIndex, actorId, false);
    }

    private void completeStep(String sessionId, int stepIndex, Long actorId, boolean decision) {
        String key = stepCheckpointKey(sessionId, stepIndex);
        PendingPlan registration = stepCheckpoints.get(key);
        if (registration == null || actorId == null || !actorId.equals(registration.actorId())
                || !registration.future().complete(decision))
            throw new com.easyshell.server.common.exception.BusinessException(409, "Checkpoint is not awaiting this actor's confirmation");
    }

    private static void requireActor(Long actorId) {
        if (actorId == null || actorId <= 0) throw new IllegalArgumentException("Execution actor is required");
    }
}
