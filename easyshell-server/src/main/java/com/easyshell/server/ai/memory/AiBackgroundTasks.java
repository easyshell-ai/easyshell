package com.easyshell.server.ai.memory;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.Set;
import java.util.concurrent.*;

/** Shared, bounded lane for optional summary and SOP work; never runs on the submitter. */
@Slf4j
@Component
public class AiBackgroundTasks {
    private final ThreadPoolExecutor executor;
    private final Set<String> pending = ConcurrentHashMap.newKeySet();

    public AiBackgroundTasks(
            @Value("${easyshell.ai.background.concurrency:1}") int concurrency,
            @Value("${easyshell.ai.background.queue-capacity:32}") int queueCapacity) {
        if (concurrency < 1 || queueCapacity < 1) {
            throw new IllegalArgumentException("AI background concurrency and queue capacity must be positive");
        }
        executor = new ThreadPoolExecutor(concurrency, concurrency, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), task -> {
                    Thread thread = new Thread(task, "ai-background");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    public boolean submit(String stage, String sessionId, Runnable task) {
        String key = stage + ":" + sessionId;
        if (!pending.add(key)) return false;
        try {
            executor.execute(() -> {
                try { task.run(); }
                catch (Exception failure) { logFailure(stage, sessionId, failure); }
                finally { pending.remove(key); }
            });
            return true;
        } catch (RejectedExecutionException rejected) {
            pending.remove(key);
            log.warn("AI_BACKGROUND_REJECTED stage={} session={} reason={} active={} queued={}",
                    stage, sessionId, executor.isShutdown() ? "shutdown" : "saturated",
                    executor.getActiveCount(), executor.getQueue().size());
            return false;
        }
    }

    /** Never log provider messages, bodies, endpoint URLs or exception stacks. */
    public static void logFailure(String stage, String sessionId, Throwable failure) {
        Integer status = null;
        Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof RestClientResponseException http) status = http.getStatusCode().value();
            if (cause instanceof WebClientResponseException http) status = http.getStatusCode().value();
        }
        log.warn("AI_BACKGROUND_FAILED stage={} session={} exceptionClass={} httpStatus={}",
                stage, sessionId, failure.getClass().getName(), status);
    }

    @PreDestroy
    public void close() { executor.shutdownNow(); }
}
