package com.easyshell.server.service;

import com.easyshell.server.repository.JobRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Coalesces job log lines per job before one atomic append. Pushes stay per line. */
@Slf4j
@Service
public class JobLogBuffer {
    private static final int FLUSH_BYTES = 64 * 1024;
    private final JobRepository jobs;
    private final boolean enabled;
    private final int maxOutputLength;
    private final Map<String, StringBuilder> buffers = new ConcurrentHashMap<>();

    public JobLogBuffer(JobRepository jobs,
                        @Value("${easyshell.task-log.batch.enabled:true}") boolean enabled,
                        @Value("${easyshell.task-log.batch.max-output-length:262144}") int maxOutputLength) {
        this.jobs = jobs;
        this.enabled = enabled;
        this.maxOutputLength = maxOutputLength;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void append(String jobId, String line) {
        if (!enabled) return;
        StringBuilder buffer = buffers.computeIfAbsent(jobId, ignored -> new StringBuilder());
        boolean flushNow;
        synchronized (buffer) {
            if (buffer.length() > 0) buffer.append('\n');
            buffer.append(line);
            flushNow = buffer.length() >= FLUSH_BYTES;
        }
        if (flushNow) flush(jobId);
    }

    public void flush(String jobId) {
        StringBuilder buffer = buffers.remove(jobId);
        if (buffer == null) return;
        String text;
        synchronized (buffer) {
            text = buffer.toString();
        }
        if (text.isEmpty()) return;
        try {
            jobs.appendOutputAtomically(jobId, text, "\n", maxOutputLength);
        } catch (RuntimeException failure) {
            log.warn("Failed to flush buffered log for job {}: {}", jobId, failure.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelay = 200)
    public void flushAll() {
        for (String jobId : buffers.keySet()) flush(jobId);
    }

    @PreDestroy
    public void shutdown() {
        flushAll();
    }
}
