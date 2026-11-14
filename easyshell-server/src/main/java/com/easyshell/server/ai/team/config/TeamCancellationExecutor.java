package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.team.worker.CancellationExecutor;

import java.util.concurrent.*;

/** Dedicated one-thread cancellation lane; never queues or invokes callbacks on the caller. */
public final class TeamCancellationExecutor implements CancellationExecutor {
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(), runnable -> {
                var thread = new Thread(runnable, "team-model-cancellation");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    @Override public boolean tryExecute(Runnable cancellation) {
        try { executor.execute(cancellation); return true; }
        catch (RejectedExecutionException busyOrStopped) { return false; }
    }

    void shutdown() { executor.shutdown(); }
    void await(long deadline) {
        try { executor.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
