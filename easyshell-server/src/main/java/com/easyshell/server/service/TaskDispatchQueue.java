package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Bounded handoff of committed pending jobs. Never repopulated from the database on restart. */
@Slf4j
@Component
public class TaskDispatchQueue {
    private static final long MAX_QUEUE_NANOS = TimeUnit.MINUTES.toNanos(2);
    private final TaskTrafficBudget budget;
    private final Semaphore slots;
    private final Semaphore outstanding;
    private final ThreadPoolExecutor workers;
    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();

    public TaskDispatchQueue(TaskTrafficBudget budget,
                             @Value("${easyshell.task.dispatch.queue-capacity:1024}") int capacity,
                             @Value("${easyshell.task.dispatch.outstanding:12}") int window) {
        if (capacity < 1 || window < 1) throw new IllegalArgumentException("Task dispatch limits must be positive");
        this.budget = budget;
        slots = new Semaphore(capacity);
        outstanding = new Semaphore(window, true);
        workers = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity),
                runnable -> {
                    Thread thread = new Thread(runnable, "task-dispatch-after-commit");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Autowired(required = false)
    void registerMetrics(MeterRegistry registry) {
        registry.gauge("easyshell.task.dispatch.queued", this, queue -> queue.entries.values().stream()
                .filter(Entry::queued).count());
        registry.gauge("easyshell.task.dispatch.oldest.seconds", this, queue -> queue.entries.values().stream()
                .filter(Entry::queued).mapToDouble(entry -> (System.nanoTime() - entry.queuedAt) / 1e9)
                .max().orElse(0));
        registry.gauge("easyshell.task.dispatch.outstanding", this, queue -> queue.entries.values().stream()
                .filter(entry -> !entry.queued()).count());
    }

    /** Try the entire submission atomically; never block a transaction holding target identity locks. */
    public Reservation reserve(int count) {
        if (workers.isShutdown() || !slots.tryAcquire(count)) {
            throw new BusinessException(503, "Task dispatch queue is full. Try again shortly.");
        }
        Reservation reservation = new Reservation(count);
        try {
            TransactionSynchronizationManager.registerSynchronization(reservation);
        } catch (RuntimeException failure) {
            slots.release(count);
            throw failure;
        }
        return reservation;
    }

    public record Dispatch(String jobId, int timeoutSeconds, BooleanSupplier execute, Runnable expire) {}

    /** Local to one committed callback. Only a known pre-claim lock conflict may defer it. */
    public static final class ClaimWindow {
        private static final int MAX_DEFERRALS = 5;
        private static final long WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(180);
        private int deferrals;
        private long deadline;

        public boolean expired() {
            return deferrals > 0 && System.nanoTime() - deadline >= 0;
        }

        public boolean defer() {
            if (deferrals >= MAX_DEFERRALS || TransactionSynchronizationManager.isActualTransactionActive()
                    || TransactionSynchronizationManager.isSynchronizationActive()) return false;
            long now = System.nanoTime();
            if (deferrals == 0) deadline = now + WINDOW_NANOS;
            long delay = TimeUnit.MILLISECONDS.toNanos(10L * ++deferrals);
            if (deadline - now <= delay) return false;
            try {
                TimeUnit.NANOSECONDS.sleep(delay);
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
                return false;
            }
            return !expired();
        }
    }

    public final class Reservation implements TransactionSynchronization {
        private final int count;
        private List<Dispatch> jobs = List.of();

        private Reservation(int count) {
            this.count = count;
        }

        public void stage(List<Dispatch> jobs) {
            this.jobs = jobs;
            jobs.forEach(job -> entries.put(job.jobId(), new Entry()));
        }

        @Override
        public void afterCompletion(int status) {
            if (status != STATUS_COMMITTED) {
                jobs.forEach(job -> entries.remove(job.jobId()));
                slots.release(count);
                return;
            }
            slots.release(count - jobs.size());
            for (Dispatch job : jobs) {
                Entry entry = entries.get(job.jobId());
                try {
                    workers.execute(() -> execute(job, entry));
                } catch (RejectedExecutionException stopping) {
                    entries.remove(job.jobId(), entry);
                    slots.release();
                    // No JDBC work on commit threads. Recovery will mark the abandoned job UNKNOWN.
                    log.warn("Dispatch queue stopped before handing off job {}", job.jobId());
                }
            }
        }
    }

    private void execute(Dispatch job, Entry entry) {
        try {
            outstanding.acquire();
        } catch (InterruptedException stopping) {
            entries.remove(job.jobId(), entry);
            slots.release();
            Thread.currentThread().interrupt();
            return;
        }
        boolean keepUntilReceipt = true;
        try (var admission = budget.admitDispatch()) {
            entry.started = true;
            slots.release();
            if (workers.isShutdown()) {
                keepUntilReceipt = false;
            } else if (System.nanoTime() - entry.queuedAt >= MAX_QUEUE_NANOS) {
                job.expire().run();
                keepUntilReceipt = false;
            } else {
                keepUntilReceipt = job.execute().getAsBoolean();
            }
        } catch (RuntimeException failure) {
            // A failure can occur after a durable claim. Keep its window until the lease horizon.
            log.error("Dispatch failed for job {}", job.jobId(), failure);
        } finally {
            synchronized (entry) {
                entry.releaseAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(job.timeoutSeconds() + 60L);
                if (!keepUntilReceipt || entry.receiptCommitted) release(job.jobId(), entry);
            }
        }
    }

    public boolean ownsPending(String jobId) {
        return entries.containsKey(jobId);
    }

    /** Only call after an authoritative receipt commits, including late results after local cancellation. */
    public void receiptCommitted(String jobId) {
        Entry entry = entries.get(jobId);
        if (entry == null) return;
        synchronized (entry) {
            entry.receiptCommitted = true;
            if (entry.releaseAt != 0) release(jobId, entry);
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void expireLeases() {
        long now = System.nanoTime();
        entries.forEach((id, entry) -> {
            synchronized (entry) {
                if (entry.releaseAt != 0 && now - entry.releaseAt >= 0) release(id, entry);
            }
        });
    }

    private void release(String jobId, Entry entry) {
        if (entries.remove(jobId, entry)) outstanding.release();
    }

    public void shutdown() {
        workers.shutdownNow();
    }

    private static final class Entry {
        private final long queuedAt = System.nanoTime();
        private volatile boolean started;
        private boolean receiptCommitted;
        private long releaseAt;

        private boolean queued() {
            return !started;
        }
    }
}
