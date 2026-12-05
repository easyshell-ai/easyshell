package com.easyshell.server.workflow.engine;

import java.time.Duration;
import java.time.LocalDateTime;

/** Elapsed wall-clock metric fallback for runs resumed after a process restart. */
public final class WorkflowElapsedTime {
    private WorkflowElapsedTime() { }

    public static long nonNegativeMillis(LocalDateTime startedAt, LocalDateTime finishedAt) {
        if (startedAt == null || finishedAt == null) return 0L;
        return Math.max(0L, Duration.between(startedAt, finishedAt).toMillis());
    }
}
