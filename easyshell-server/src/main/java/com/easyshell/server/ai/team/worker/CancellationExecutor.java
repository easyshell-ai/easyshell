package com.easyshell.server.ai.team.worker;

/** Config-owned, nonblocking submission to one cancellation thread with no queue.
 * Never caller-runs, waits for a task, or creates replacement threads while a callback blocks.
 * false means rejected; cancellation is best effort and remote termination is never guaranteed.
 */
@FunctionalInterface
public interface CancellationExecutor {
    boolean tryExecute(Runnable cancellation);
}
