package com.easyshell.server.common.exception;

/**
 * A destructive host lifecycle operation was blocked by pending/running jobs.
 * The count is exposed in the error envelope so the UI can ask for explicit confirmation.
 */
public class ActiveTasksException extends BusinessException {

    private final long count;

    public ActiveTasksException(long count) {
        super(409, "ACTIVE_TASKS", "ACTIVE_TASKS: " + count + " active task(s); force is required");
        this.count = count;
    }

    public long getCount() {
        return count;
    }
}
