package com.easyshell.server.service;

import com.easyshell.server.repository.JobRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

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

    public JobLogBuffer(JobRepository jobs,
                        @Value("${easyshell.task-log.batch.enabled:true}") boolean enabled,
                        @Value("${easyshell.task-log.batch.max-output-length:262144}") int maxOutputLength) {
        this.jobs = jobs;
        this.enabled = enabled;
        this.maxOutputLength = maxOutputLength;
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
        if (flushNow.get()) flush(jobId);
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
                jobs.appendOutputAtomically(jobId, text, "\n", maxOutputLength);
            } catch (RuntimeException failure) {
                log.warn("Failed to flush buffered log for job {}: {}", jobId, failure.getClass().getSimpleName());
                requeue(jobId, text);
            }
        } finally {
            current.flushLock.unlock();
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
