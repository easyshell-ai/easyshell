package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.TaskAccessQueryRepository;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** A single model read may wait for a remote job. Never hold a transaction across the wait. */
public final class TaskDetailWait {
    private static final long[] DELAYS_MS = {500, 1000, 1000, 2000, 2000, 3000};

    private TaskDetailWait() {}

    static long budgetMs(Task task) {
        Integer timeout = task.getTimeoutSeconds();
        if (timeout == null || timeout <= 0) return 615_000L;
        return Math.max(60_000L, Math.min(900_000L, timeout * 1000L + 15_000L));
    }

    public static TaskDetailVO read(Supplier<TaskDetailVO> authorized, BooleanSupplier running) {
        var first = authorized.get();
        var task = first.getTask();
        if (!TaskAccessQueryRepository.inFlight(task.getStatus(), task.getFinishedAt() != null)) return first;
        await(running, budgetMs(task), OrchestrationRun.current());
        return authorized.get();
    }

    public static void await(BooleanSupplier running, long budgetMs, OrchestrationRun run) {
        var stop = new CountDownLatch(1);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        try (var hook = run == null ? null : run.onCancel(stop::countDown)) {
            int poll = 0;
            while (true) {
                long delay = TimeUnit.MILLISECONDS.toNanos(DELAYS_MS[Math.min(poll++, DELAYS_MS.length - 1)]);
                if (stop.await(Math.min(delay, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    throw new CancellationException();
                }
                if (deadline - System.nanoTime() <= 0 || !running.getAsBoolean()) return;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
