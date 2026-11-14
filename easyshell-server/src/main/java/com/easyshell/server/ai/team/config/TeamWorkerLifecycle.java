package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.team.worker.BoundedTeamWorker;
import org.springframework.context.SmartLifecycle;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Stops new ticks and waits a bounded total time. Does not claim cancellation or remote exit. */
public final class TeamWorkerLifecycle implements SmartLifecycle {
    private final BoundedTeamWorker worker;
    private final TeamRuntimeSettings settings;
    private final TeamCancellationExecutor cancellations;
    private final AtomicBoolean running = new AtomicBoolean();
    private boolean started;
    private ScheduledThreadPoolExecutor executionScheduler;
    private ScheduledThreadPoolExecutor maintenanceScheduler;
    private ThreadPoolExecutor execution;

    TeamWorkerLifecycle(BoundedTeamWorker worker, TeamRuntimeSettings settings, TeamCancellationExecutor cancellations) {
        this.worker = worker;
        this.settings = settings;
        this.cancellations = cancellations;
        if (settings.maintenanceInterval().multipliedBy(3).compareTo(settings.lease()) >= 0) {
            throw new IllegalStateException("TEAM_RUNTIME_MAINTENANCE_INTERVAL_INVALID");
        }
    }

    @Override public synchronized void start() {
        if (running.get()) return;
        if (started) throw new IllegalStateException("TEAM_RUNTIME_RESTART_UNSUPPORTED");
        started = true;
        running.set(true);
        execution = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                factory("team-model"), new ThreadPoolExecutor.AbortPolicy());
        executionScheduler = scheduler("team-execution-tick");
        maintenanceScheduler = scheduler("team-maintenance-tick");
        executionScheduler.scheduleWithFixedDelay(this::submitExecution,
                settings.executionInterval().toMillis(), settings.executionInterval().toMillis(), TimeUnit.MILLISECONDS);
        maintenanceScheduler.scheduleWithFixedDelay(() -> {
            if (running.get()) worker.maintenanceTick();
        }, settings.maintenanceInterval().toMillis(), settings.maintenanceInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    private void submitExecution() {
        if (!running.get()) return;
        try {
            execution.execute(() -> { if (running.get()) worker.executionTick(); });
        } catch (RejectedExecutionException busyOrStopping) {
            // No queue and no caller-runs fallback. The next periodic tick may try again.
        }
    }

    @Override public synchronized void stop() {
        if (!running.getAndSet(false)) return;
        long deadline = System.nanoTime() + settings.shutdownWait().toNanos();
        worker.requestStop();
        executionScheduler.shutdownNow();
        maintenanceScheduler.shutdown();
        maintenanceScheduler.getQueue().clear();
        execution.shutdown();
        // Keep the cancellation lane open while an older callback may still own it. Retry
        // only submission, never the callback itself, and never extend the shared deadline.
        int attempts = Math.toIntExact(settings.shutdownWait().toMillis() / 10 + 1);
        for (int attempt = 0; attempt < attempts && System.nanoTime() < deadline; attempt++) {
            if (worker.tryCancelActive()) break;
            if (Thread.currentThread().isInterrupted()) break;
            java.util.concurrent.locks.LockSupport.parkNanos(Math.min(TimeUnit.MILLISECONDS.toNanos(10),
                    Math.max(0, deadline - System.nanoTime())));
        }
        cancellations.shutdown();
        await(executionScheduler, deadline);
        await(maintenanceScheduler, deadline);
        await(execution, deadline);
        cancellations.await(deadline);
    }

    @Override public void stop(Runnable callback) { try { stop(); } finally { callback.run(); } }
    @Override public boolean isRunning() { return running.get(); }
    @Override public int getPhase() { return Integer.MAX_VALUE; }

    private static void await(ExecutorService executor, long deadline) {
        try { executor.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
    private static ThreadFactory factory(String name) {
        return runnable -> { Thread thread = new Thread(runnable, name); thread.setDaemon(true); return thread; };
    }
    private static ScheduledThreadPoolExecutor scheduler(String name) {
        var scheduler = new ScheduledThreadPoolExecutor(1, factory(name));
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        return scheduler;
    }
}
