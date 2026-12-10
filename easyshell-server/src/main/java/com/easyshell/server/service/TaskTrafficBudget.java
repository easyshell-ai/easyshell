package com.easyshell.server.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Job traffic enters before any identity/ledger transaction. A fenced lane can hold two connections. */
@Component
public class TaskTrafficBudget {
    private final Semaphore connections;
    private final Semaphore dispatch = new Semaphore(4, true);
    private final Semaphore results = new Semaphore(3, true);
    private final Semaphore logs = new Semaphore(1, true);
    private final Semaphore flush = new Semaphore(1);

    public TaskTrafficBudget(@Value("${spring.datasource.hikari.maximum-pool-size:30}") int poolSize) {
        // Leave at least two connections for other traffic where the configured pool permits it.
        connections = new Semaphore(Math.max(1, (poolSize - 2) / 2), true);
    }

    @Autowired(required = false)
    void registerMetrics(MeterRegistry registry) {
        registerWaiters(registry, "dispatch", dispatch);
        registerWaiters(registry, "result", results);
        registerWaiters(registry, "log", logs);
        registerWaiters(registry, "shared", connections);
    }

    private void registerWaiters(MeterRegistry registry, String lane, Semaphore semaphore) {
        Gauge.builder("easyshell.task.traffic.waiting", semaphore, Semaphore::getQueueLength)
                .tag("lane", lane)
                .register(registry);
    }

    public interface Admission extends AutoCloseable {
        @Override void close();
    }

    private Admission admit(Semaphore lane) {
        lane.acquireUninterruptibly();
        connections.acquireUninterruptibly();
        return () -> {
            connections.release();
            lane.release();
        };
    }

    Admission admitDispatch() {
        return admit(dispatch);
    }

    public Admission admitResult() {
        return admit(results);
    }

    public Admission admitLog() {
        return admit(logs);
    }

    public <T> T result(Supplier<T> action) {
        try (var admission = admitResult()) {
            return action.get();
        }
    }

    public <T> T log(Supplier<T> action) {
        try (var admission = admitLog()) {
            return action.get();
        }
    }

    public void flushLogs(Runnable action) {
        if (!flush.tryAcquire()) return;
        try {
            // Honour queued foreground work even for an immediate, nonblocking flush.
            if (!connections.tryAcquire(0, TimeUnit.NANOSECONDS)) return;
            try {
                action.run();
            } finally {
                connections.release();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            flush.release();
        }
    }
}
