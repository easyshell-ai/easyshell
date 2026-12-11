package com.easyshell.server.workflow.config;

import com.easyshell.server.workflow.properties.WorkflowProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Workflow engine thread pools (two of the four thread groups in §3.2.1).
 *
 * <p>SF-5: keep {@code workflow-scheduler-} separate. Five scheduled jobs already
 * share four {@code ai-scheduler-} threads (SchedulerConfig.java:14). Sharing
 * would let workflow watchdogs/scans and AI jobs starve each other.</p>
 *
 * <p>Use explicit bean names and {@code @Qualifier}. Scheduling still resolves
 * {@code taskScheduler} to the existing AI scheduler. The three workflow jobs
 * choose their own scheduler and run on {@code workflow-scheduler-} threads.</p>
 */
@Configuration
public class WorkflowEngineConfig {

    /**
     * Register the expression evaluator (§2.5). {@code ExpressionEvaluator} is a pure
     * utility, but {@code DagValidator}, five node executors, and {@code WorkflowEngine}
     * need it in their constructors. Missing registration previously stopped context
     * startup even though 559 unit tests passed with the full-context test disabled.
     */
    @Bean
    public com.easyshell.server.workflow.expression.ExpressionEvaluator expressionEvaluator(
            com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        return new com.easyshell.server.workflow.expression.ExpressionEvaluator(objectMapper);
    }

    /**
     * The {@code workflow-engine} pool runs the drive loop and node execution on daemon threads.
     *
     * <p>Size the pool for all three execution layers. The first two wait for work submitted
     * to the same pool:</p>
     * <ol>
     *   <li>{@code drive()} waits for the current {@code runWave} to finish.</li>
     *   <li>{@code runNode()} waits for the executor with a node-level timeout.</li>
     *   <li>{@code executor.execute(ctx)} performs the actual work.</li>
     * </ol>
     *
     * <p>Each run needs one driver thread plus two per in-flight node. The pool therefore
     * needs at least {@code maxConcurrentRuns * (1 + 2 * maxConcurrentNodes)} threads.
     * Below that size, every worker can be waiting for a queued task that cannot start.
     * A stuck running workflow without the expected approval row is one symptom.</p>
     *
     * <p>Threads are started on demand. {@code poolCore} and {@code poolMax} remain lower
     * bounds, so explicit operator increases still apply.</p>
     */
    @Bean(name = "workflowEnginePool")
    public ExecutorService workflowEnginePool(WorkflowProperties properties) {
        WorkflowProperties.Engine engine = properties.getEngine();
        int runs = Math.max(1, engine.getMaxConcurrentRuns());
        int nodesPerWave = Math.max(1, engine.getMaxConcurrentNodes());
        // Wakeups from post-commit approval resume, queue scanning, and retry backoff also submit
        // drive tasks to this pool. Reserve capacity for them alongside new triggers.
        int nestedThreads = runs * (1 + 2 * nodesPerWave) + runs;
        int core = Math.max(Math.max(1, engine.getPoolCore()), nestedThreads);
        org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executor =
                new org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(Math.max(core, engine.getPoolMax()));
        executor.setQueueCapacity(Math.max(1, engine.getPoolQueue()));
        executor.setThreadFactory(daemonFactory("workflow-engine-"));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor.getThreadPoolExecutor();
    }

    /**
     * Dedicated bounded {@code workflowAiPool} for ai-analyze nodes.
     *
     * <p>Do not share the workflow-engine pool: LLM calls may block for tens of
     * seconds and starve drivers and node work. Use two core threads, four maximum,
     * and eight queue slots. Reject when full, reporting AI_UNAVAILABLE rather
     * than accumulating work without a bound.</p>
     */
    @Bean(name = "workflowAiPool")
    public ExecutorService workflowAiPool() {
        org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executor =
                new org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(8);
        executor.setThreadFactory(daemonFactory("workflow-ai-"));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor.getThreadPoolExecutor();
    }

    /** Scheduler for retry backoff and watchdogs, independent of ai-scheduler- (SF-5). */
    @Bean(name = "workflowScheduler")
    public TaskScheduler workflowScheduler(WorkflowProperties properties) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(Math.max(1, properties.getEngine().getSchedulerPoolSize()));
        scheduler.setThreadNamePrefix("workflow-scheduler-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        return scheduler;
    }

    /** Daemon thread factory matching the shape of DagExecutor's dag-executor threads. */
    private static java.util.concurrent.ThreadFactory daemonFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Expose pool exhaustion for tests and backpressure monitoring. */
    static boolean isSaturated(ThreadPoolExecutor executor) {
        return executor.getActiveCount() >= executor.getMaximumPoolSize();
    }
}
