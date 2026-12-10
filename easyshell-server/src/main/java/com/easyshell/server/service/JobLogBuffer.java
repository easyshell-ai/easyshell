package com.easyshell.server.service;

import com.easyshell.server.repository.JobRepository;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/** Coalesces job log lines per job before one atomic append. Pushes stay per line. */
@Slf4j
@Service
public class JobLogBuffer {
    private static final int MAX_BUFFERED_JOBS = 128;
    private static final int MAX_BATCH_CHARS = 1024 * 1024;
    private static final String TRUNCATION_PREFIX = "[SYSTEM] Output exceeded limit\n";
    private final JobRepository jobs;
    private final boolean enabled;
    private final int maxOutputLength;
    private final int maxBatchChars;
    // A null value reserves the job's slot while its batch is being written outside the lock.
    private final Map<String, Buffer> buffers = new LinkedHashMap<>();
    private final LongAdder droppedAppends = new LongAdder();
    private final ReentrantLock standaloneFlush = new ReentrantLock();
    @Autowired(required = false)
    private TaskTrafficBudget taskTrafficBudget;
    private volatile TransactionTemplate requiresNew;

    @Autowired
    public JobLogBuffer(JobRepository jobs,
                        @Value("${easyshell.task-log.batch.enabled:true}") boolean enabled,
                        @Value("${easyshell.task-log.batch.max-output-length:262144}") int maxOutputLength) {
        this.jobs = jobs;
        this.enabled = enabled;
        this.maxOutputLength = maxOutputLength;
        this.maxBatchChars = Math.min(maxOutputLength, MAX_BATCH_CHARS);
    }

    @Autowired(required = false)
    void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager == null) {
            this.requiresNew = null;
            return;
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.requiresNew = template;
    }

    @Autowired(required = false)
    void setMetrics(MeterRegistry registry) {
        FunctionCounter.builder("easyshell.task.logs.buffer.dropped", droppedAppends, LongAdder::sum)
                .description("Log appends omitted because all job buffer slots are occupied")
                .register(registry);
    }

    private static final class Buffer {
        private final StringBuilder text = new StringBuilder();
        private boolean truncated;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void append(String jobId, String line) {
        if (!enabled || maxBatchChars <= 0) return;
        Objects.requireNonNull(jobId, "jobId");
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    appendCommitted(jobId, line);
                }
            });
        } else {
            appendCommitted(jobId, line);
        }
    }

    private void appendCommitted(String jobId, String line) {
        synchronized (buffers) {
            Buffer buffer = buffers.get(jobId);
            if (buffer == null) {
                if (buffers.size() >= MAX_BUFFERED_JOBS && !buffers.containsKey(jobId)) {
                    droppedAppends.increment();
                    return;
                }
                buffer = new Buffer();
                buffers.put(jobId, buffer);
            }
            appendTail(buffer, String.valueOf(line));
        }
    }

    private int tailLimit(Buffer buffer) {
        return buffer.truncated && maxBatchChars >= TRUNCATION_PREFIX.length()
                ? maxBatchChars - TRUNCATION_PREFIX.length() : maxBatchChars;
    }

    private void appendTail(Buffer buffer, CharSequence line) {
        int currentLength = buffer.text.length();
        int separator = currentLength > 0 ? 1 : 0;
        if (line.length() > tailLimit(buffer) - currentLength - separator) {
            buffer.truncated = true;
            int limit = tailLimit(buffer);
            if (line.length() >= limit) {
                buffer.text.setLength(0);
                buffer.text.append(line, tailStart(line, line.length() - limit), line.length());
                return;
            }
            int trim = currentLength + separator + line.length() - limit;
            buffer.text.delete(0, tailStart(buffer.text, trim));
        }
        if (buffer.text.length() > 0) buffer.text.append('\n');
        buffer.text.append(line);
    }

    private static int tailStart(CharSequence text, int start) {
        if (start > 0 && start < text.length() && Character.isSurrogatePair(text.charAt(start - 1), text.charAt(start))) {
            return start + 1;
        }
        return start;
    }

    private void flushPending(String jobId) {
        Buffer batch;
        synchronized (buffers) {
            batch = buffers.replace(jobId, null);
        }
        if (batch == null) return;
        boolean completed = false;
        try {
            String text = batch.truncated && maxBatchChars >= TRUNCATION_PREFIX.length()
                    ? TRUNCATION_PREFIX + batch.text : batch.text.toString();
            // The append's status predicate makes the authoritative terminal result win the race,
            // whether this write takes the job row before or after that result.
            if (!text.isEmpty()) persistAppend(jobId, text);
            completed = true;
        } catch (RuntimeException failure) {
            log.warn("Failed to flush buffered log for job {}: {}", jobId, failure.getClass().getSimpleName());
        } finally {
            synchronized (buffers) {
                Buffer newer = buffers.get(jobId);
                if (completed) {
                    if (newer == null) buffers.remove(jobId);
                } else if (newer == null || !newer.truncated) {
                    if (newer != null && newer.text.length() > 0) appendTail(batch, newer.text);
                    buffers.put(jobId, batch);
                }
            }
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

    @Scheduled(fixedDelay = 200)
    public void flushAll() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) return;
        List<String> jobIds;
        synchronized (buffers) {
            if (buffers.isEmpty()) return;
            jobIds = List.copyOf(buffers.keySet());
        }
        if (taskTrafficBudget != null) {
            // Yield shared DB capacity between jobs so foreground traffic is not stuck behind a sweep.
            jobIds.forEach(jobId -> taskTrafficBudget.flushLogs(() -> flushPending(jobId)));
        } else if (standaloneFlush.tryLock()) {
            try {
                jobIds.forEach(this::flushPending);
            } finally {
                standaloneFlush.unlock();
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        flushAll();
    }
}
