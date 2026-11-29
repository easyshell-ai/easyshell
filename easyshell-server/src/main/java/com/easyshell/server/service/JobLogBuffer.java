package com.easyshell.server.service;

import com.easyshell.server.repository.JobRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Coalesces job log lines per job before one atomic append. Pushes stay per line. */
@Slf4j
@Service
public class JobLogBuffer {
    private static final int FLUSH_BYTES = 64 * 1024;
    private static final int MAX_RETRY_BYTES = 1024 * 1024;
    private final JobRepository jobs;
    private final boolean enabled;
    private final int maxOutputLength;
    private final Map<String, Buffer> buffers = new ConcurrentHashMap<>();
    private volatile TransactionTemplate requiresNew;

    @Autowired
    public JobLogBuffer(JobRepository jobs,
                        @Value("${easyshell.task-log.batch.enabled:true}") boolean enabled,
                        @Value("${easyshell.task-log.batch.max-output-length:262144}") int maxOutputLength) {
        this.jobs = jobs;
        this.enabled = enabled;
        this.maxOutputLength = maxOutputLength;
    }

    @Autowired(required = false)
    void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager == null) {
            this.requiresNew = null;
            return;
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNew = template;
    }

    private static final class Buffer {
        private final StringBuilder text = new StringBuilder();
        private final java.util.concurrent.locks.ReentrantLock flushLock = new java.util.concurrent.locks.ReentrantLock();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void append(String jobId, String line) {
        if (!enabled) return;
        AtomicBoolean flushNow = new AtomicBoolean();
        buffers.compute(jobId, (id, existing) -> {
            Buffer buffer = existing == null ? new Buffer() : existing;
            synchronized (buffer) {
                if (buffer.text.length() > 0) buffer.text.append('\n');
                buffer.text.append(line);
                flushNow.set(buffer.text.length() >= FLUSH_BYTES);
            }
            return buffer;
        });
        if (flushNow.get()) {
            // Never open a REQUIRES_NEW update against the job row while an outer transaction
            // (e.g. HTTP log ingestion holding job FOR UPDATE) is still active — flush after commit
            // or on the next 200ms scheduled cycle to avoid self-deadlock.
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            JobLogBuffer.this.flush(jobId);
                        }
                    });
                }
            } else {
                flush(jobId);
            }
        }
    }

    public void flush(String jobId) {
        flush(jobId, false);
    }

    /** Scheduled/shutdown flush waits for an in-flight writer so no tail is stranded. */
    private void flushBlocking(String jobId) {
        flush(jobId, true);
    }

    private void flush(String jobId, boolean blocking) {
        Buffer current = buffers.get(jobId);
        if (current == null) return;
        if (blocking) {
            current.flushLock.lock();
        } else if (!current.flushLock.tryLock()) {
            // Another flush owns this job; its next scheduled run will pick up new lines.
            return;
        }
        try {
            AtomicReference<String> drained = new AtomicReference<>();
            buffers.computeIfPresent(jobId, (id, buffer) -> {
                if (buffer != current) return buffer;
                synchronized (buffer) {
                    if (buffer.text.length() == 0) return buffer;
                    drained.set(buffer.text.toString());
                    buffer.text.setLength(0);
                }
                return null;
            });
            String text = drained.get();
            if (text == null || text.isEmpty()) return;
            try {
                persistAppend(jobId, text);
            } catch (RuntimeException failure) {
                log.warn("Failed to flush buffered log for job {}: {}", jobId, failure.getClass().getSimpleName());
                requeue(jobId, text);
            }
        } finally {
            current.flushLock.unlock();
        }
    }

    private void persistAppend(String jobId, String text) {
        TransactionTemplate tx = this.requiresNew;
        if (tx != null) {
            tx.executeWithoutResult(status -> jobs.appendOutputAtomically(jobId, text, "\n", maxOutputLength));
        } else {
            jobs.appendOutputAtomically(jobId, text, "\n", maxOutputLength);
        }
    }

    private void requeue(String jobId, String failedText) {
        buffers.compute(jobId, (id, existing) -> {
            Buffer buffer = existing == null ? new Buffer() : existing;
            synchronized (buffer) {
                String merged = buffer.text.length() == 0 ? failedText : failedText + "\n" + buffer.text;
                if (merged.length() > MAX_RETRY_BYTES) {
                    merged = merged.substring(merged.length() - MAX_RETRY_BYTES);
                }
                buffer.text.setLength(0);
                buffer.text.append(merged);
            }
            return buffer;
        });
    }

    @Scheduled(fixedDelay = 200)
    public void flushAll() {
        for (String jobId : buffers.keySet()) flushBlocking(jobId);
    }

    @PreDestroy
    public void shutdown() {
        flushAll();
    }
}
