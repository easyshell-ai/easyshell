package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

@Slf4j
@Service
public class BackgroundTaskManager {

    private static final int MAX_TASKS = 1000;
    private static final long COMPLETED_TASK_TTL_MINUTES = 30;
    private static final long BATCH_WAIT_TIMEOUT_MINUTES = 30;

    private final ConcurrentHashMap<String, BackgroundTask> tasks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Void>> completions = new ConcurrentHashMap<>();
    private final ExecutorService executor;
    private final ScheduledExecutorService scheduler;

    public BackgroundTaskManager(AgenticConfigService agenticConfigService) {
        int poolSize = agenticConfigService.getInt("ai.agent.background-pool-size", 5);
        this.executor = Executors.newFixedThreadPool(poolSize, r -> {
            Thread t = new Thread(r, "sub-agent-worker");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "task-timeout-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::cleanupCompletedTasks,
                COMPLETED_TASK_TTL_MINUTES, COMPLETED_TASK_TTL_MINUTES, TimeUnit.MINUTES);
        log.info("BackgroundTaskManager initialized with pool size {}", poolSize);
    }

    public String submit(AgentDefinition agent, String prompt, OrchestratorEngine engine,
                         com.easyshell.server.ai.tool.scope.AiToolContext context) {
        Long userId = context.userId();
        String sourceIp = context.sourceIp();
        if (userId == null || userId <= 0) throw new IllegalArgumentException("Missing user identity");
        users.requireActive(userId);
        ensureCapacity();
        String taskId = "task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        BackgroundTask task = new BackgroundTask(taskId, agent.getName());
        tasks.put(taskId, task);
        CompletableFuture<Void> completion = new CompletableFuture<>();
        completions.put(taskId, completion);

        var parentRun = com.easyshell.server.ai.orchestrator.OrchestrationRun.current();
        Runnable work = () -> {
            task.setStatus("running");
            task.setStartedAt(Instant.now());
            try {
                users.requireActive(userId);
                String result = engine.delegateSubAgent(agent, prompt, agent.getName(), context);
                task.setResult(result);
                task.setStatus("completed");
                task.setCompletedAt(Instant.now());
                task.setDurationMs(task.getCompletedAt().toEpochMilli() - task.getStartedAt().toEpochMilli());
                log.info("Background task {} ({}) completed in {}ms", taskId, agent.getName(), task.getDurationMs());
            } catch (Exception e) {
                task.setError(e.getMessage());
                task.setStatus("failed");
                task.setCompletedAt(Instant.now());
                task.setDurationMs(task.getCompletedAt().toEpochMilli() - task.getStartedAt().toEpochMilli());
                log.error("Background task {} ({}) failed", taskId, agent.getName(), e);
            } finally {
                completion.complete(null);
            }
        };
        if (parentRun == null) executor.submit(work); else {
            parentRun.onCancel(() -> {
                task.setStatus("failed");
                task.setError("Parent execution cancelled");
                task.setCompletedAt(Instant.now());
                completions.getOrDefault(taskId, new CompletableFuture<>()).complete(null);
            });
            parentRun.submit(executor, work);
        }


        return taskId;
    }

    private void ensureCapacity() {
        if (tasks.size() < MAX_TASKS) return;
        cleanupCompletedTasks();
        if (tasks.size() >= MAX_TASKS) {
            tasks.values().stream()
                    .filter(task -> task.getCompletedAt() != null)
                    .min(Comparator.comparing(BackgroundTask::getCompletedAt))
                    .ifPresent(task -> {
                        tasks.remove(task.getTaskId());
                        completions.remove(task.getTaskId());
                    });
        }
        if (tasks.size() >= MAX_TASKS) {
            throw new IllegalStateException("Background task capacity reached; all tasks are still running");
        }
    }

    private void cleanupCompletedTasks() {
        Instant cutoff = Instant.now().minus(COMPLETED_TASK_TTL_MINUTES, ChronoUnit.MINUTES);
        tasks.entrySet().removeIf(entry -> {
            Instant completedAt = entry.getValue().getCompletedAt();
            if (completedAt == null || !completedAt.isBefore(cutoff)) return false;
            completions.remove(entry.getKey());
            return true;
        });
    }

    public List<BackgroundTask> submitBatchAndWait(List<BatchTaskRequest> requests, OrchestratorEngine engine,
                                                    com.easyshell.server.ai.tool.scope.AiToolContext context) {
        List<String> taskIds = new ArrayList<>();
        for (BatchTaskRequest req : requests) {
            String taskId = submit(req.getAgentDefinition(), req.getPrompt(), engine, context);
            BackgroundTask task = tasks.get(taskId);
            if (task != null) {
                task.setHostId(req.getHostId());
                task.setStepIndex(req.getStepIndex());
            }
            taskIds.add(taskId);
        }

        CompletableFuture<?>[] pending = taskIds.stream()
                .map(completions::get)
                .filter(java.util.Objects::nonNull)
                .toArray(CompletableFuture[]::new);
        try {
            CompletableFuture.allOf(pending).get(BATCH_WAIT_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException e) {
            log.warn("Background batch wait ended before every task completed", e);
        }

        List<BackgroundTask> results = new ArrayList<>();
        for (String taskId : taskIds) {
            BackgroundTask task = tasks.get(taskId);
            if (task != null) results.add(task);
        }
        return results;
    }

    public boolean cancelTask(String taskId, Long userId) {
        BackgroundTask task = getTask(taskId, userId);
        if (task == null) return false;
        if ("completed".equals(task.getStatus()) || "failed".equals(task.getStatus())) return false;
        task.setStatus("failed");
        task.setError("Cancelled by user");
        task.setCompletedAt(Instant.now());
        if (task.getStartedAt() != null) {
            task.setDurationMs(task.getCompletedAt().toEpochMilli() - task.getStartedAt().toEpochMilli());
        }
        completions.getOrDefault(taskId, new CompletableFuture<>()).complete(null);
        log.info("Background task {} cancelled", taskId);
        return true;
    }

    public String aggregateResults(List<BackgroundTask> completedTasks) {
        StringBuilder sb = new StringBuilder();
        for (BackgroundTask task : completedTasks) {
            sb.append(String.format("[%s] %s: %s\n",
                    task.getAgentName(),
                    task.getStatus(),
                    "completed".equals(task.getStatus()) ? task.getResult() : task.getError()));
        }
        return sb.toString();
    }

    public BackgroundTask getTask(String taskId, Long userId) {
        if (userId == null || userId <= 0 || taskId == null) return null;
        users.requireActive(userId);
        return tasks.get(taskId);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
        scheduler.shutdown();
        log.info("BackgroundTaskManager shutdown");
    }
}
