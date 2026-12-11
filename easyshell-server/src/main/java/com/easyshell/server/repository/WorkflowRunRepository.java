package com.easyshell.server.repository;

import com.easyshell.server.model.entity.WorkflowRun;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import jakarta.persistence.LockModeType;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface WorkflowRunRepository extends JpaRepository<WorkflowRun, String> {

    interface WorkflowRunStatistics {
        Long getWorkflowId();
        long getRunCount();
        long getSuccessCount();
        long getFailedCount();
        long getCancelledCount();
        long getTimeoutCount();
        long getRunningCount();
        long getUnknownCount();
        LocalDateTime getLastRunAt();
    }

    /** One snapshot of all history for the current workflow page, across users and versions.
     * runningCount includes pending, queued, running and waiting; interrupted and unrecognized
     * historical states are unknownCount because they do not establish active execution.
     * lastRunAt is the latest trigger time, including queued runs that have not started yet.
     */
    @Query("select r.workflowId as workflowId, count(r) as runCount, " +
            "sum(case when r.status = 'succeeded' then 1 else 0 end) as successCount, " +
            "sum(case when r.status = 'failed' then 1 else 0 end) as failedCount, " +
            "sum(case when r.status = 'cancelled' then 1 else 0 end) as cancelledCount, " +
            "sum(case when r.status = 'timeout' then 1 else 0 end) as timeoutCount, " +
            "sum(case when r.status in ('pending', 'queued', 'running', 'waiting') " +
            "then 1 else 0 end) as runningCount, " +
            "sum(case when r.status not in ('pending', 'queued', 'running', 'waiting', " +
            "'succeeded', 'failed', 'cancelled', 'timeout') then 1 else 0 end) as unknownCount, " +
            "max(r.createdAt) as lastRunAt " +
            "from WorkflowRun r where r.workflowId in :workflowIds group by r.workflowId")
    List<WorkflowRunStatistics> aggregateByWorkflowIds(@Param("workflowIds") Collection<Long> workflowIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from WorkflowRun r where r.id = :id")
    Optional<WorkflowRun> lockById(@Param("id") String id);

    List<WorkflowRun> findByStatus(String status);

    List<WorkflowRun> findByStatusIn(Collection<String> statuses);

    Page<WorkflowRun> findByWorkflowIdOrderByCreatedAtDesc(Long workflowId, Pageable pageable);

    /**
     * Legacy ownership filter for the run starter or workflow creator. The controller
     * does not call it; GET /runs returns the same list to every active account.
     *
     * <p>Null {@code status} or {@code workflowId} disables that filter.</p>
     */
    @Query("select r from WorkflowRun r where (r.startedBy = :userId or r.workflowId in " +
            "(select w.id from Workflow w where w.createdBy = :userId)) " +
            "and (:status is null or r.status = :status) " +
            "and (:workflowId is null or r.workflowId = :workflowId) " +
            "order by r.createdAt desc")
    Page<WorkflowRun> findVisibleToUser(@Param("userId") Long userId,
                                        @Param("status") String status,
                                        @Param("workflowId") Long workflowId,
                                        Pageable pageable);

    /** Page through all runs for active accounts (GET /runs, §6.1), with the same optional filters. */
    @Query("select r from WorkflowRun r where (:status is null or r.status = :status) " +
            "and (:workflowId is null or r.workflowId = :workflowId) order by r.createdAt desc")
    Page<WorkflowRun> findAllFiltered(@Param("status") String status,
                                      @Param("workflowId") Long workflowId,
                                      Pageable pageable);

    /**
     * Find the first trigger for this user and idempotency key. Repeated triggers
     * return HTTP 200 and the original run ID (§3.5).
     */
    Optional<WorkflowRun> findByStartedByAndIdempotencyKey(Long startedBy, String idempotencyKey);

    /**
     * Count runs against the global concurrency limit. The default is three; excess runs are queued (§3.9).
     */
    long countByStatusIn(Collection<String> statuses);

    boolean existsByStatusAndCancelRequestedFalse(String status);

    @Query("select r.id from WorkflowRun r where r.status = 'queued' and r.cancelRequested = false " +
            "order by r.createdAt, r.id")
    List<String> findQueuedIds(Pageable pageable);

    /**
     * Find timed-out runs for the watchdog when started_at plus the timeout is before now (§3.10).
     */
    List<WorkflowRun> findByStatusInAndStartedAtBefore(Collection<String> statuses, LocalDateTime startedBefore);

    /**
     * Startup check (G-20): reject startup if another instance has an active run with a heartbeat in the past 120 seconds.
     */
    List<WorkflowRun> findByOwnerInstanceNotAndHeartbeatAtAfterAndStatusIn(
            String ownerInstance, LocalDateTime heartbeatAfter, Collection<String> statuses);

    /**
     * Write a terminal state only if the run is not already terminal.
     *
     * <p>Concurrent results, watchdogs, and cancellation can all try to finish a run.
     * One update wins; others get zero affected rows. This prevents late results
     * from overwriting the recorded outcome.</p>
     *
     * @param terminalStatuses the four terminal statuses; do not pass an empty set because
     *     Hibernate treats an empty NOT IN as true
     * @return 1 if the terminal state was written; 0 if the run is missing or already terminal
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowRun r set r.status = :status, r.finishedAt = :finishedAt, " +
            "r.durationMs = :durationMs, r.outputJson = :outputJson, r.errorMessage = :errorMessage " +
            "where r.id = :id and r.status not in (:terminalStatuses)")
    int finishRunAtomically(@Param("id") String runId,
                            @Param("status") String status,
                            @Param("finishedAt") LocalDateTime finishedAt,
                            @Param("durationMs") Long durationMs,
                            @Param("outputJson") String outputJson,
                            @Param("errorMessage") String errorMessage,
                            @Param("terminalStatuses") Collection<String> terminalStatuses);

    /**
     * Transition running to waiting only after every node in the wave is terminal
     * or waiting. Otherwise let the ten-second scanner recheck (MF-9).
     *
     * @return 1 if suspended; 0 if the run is absent or cannot transition
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowRun r set r.status = 'waiting' where r.id = :id and r.status = 'running'")
    int suspendIfRunning(@Param("id") String runId);

    /**
     * Wake an approved run by transitioning waiting to running (§3.8).
     * Treat an update affecting no rows as a no-op.
     *
     * @return 1 if woken; 0 if the run is missing or no longer waiting
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowRun r set r.status = 'running' where r.id = :id and r.status = 'waiting'")
    int resumeIfWaiting(@Param("id") String runId);

    /**
     * Set the cancellation flag only on a nonterminal run with no existing request (§3.10).
     *
     * @return 1 if this call set the flag; 0 if the run was absent or ineligible
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowRun r set r.cancelRequested = true where r.id = :id and r.cancelRequested = false " +
            "and r.status not in ('succeeded', 'failed', 'cancelled', 'timeout')")
    int requestCancelAtomically(@Param("id") String runId);

    /**
     * Checkpoint the heartbeat, active wave nodes, and complete scalar-variable snapshot in one write (§3.7).
     *
     * @return 1 if updated; 0 if the run was missing or terminal
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowRun r set r.heartbeatAt = :heartbeatAt, r.currentNodes = :currentNodes, " +
            "r.variablesJson = :variablesJson, r.variablesTruncated = :variablesTruncated " +
            "where r.id = :id and r.status not in ('succeeded', 'failed', 'cancelled', 'timeout')")
    int checkpointAtomically(@Param("id") String runId,
                             @Param("heartbeatAt") LocalDateTime heartbeatAt,
                             @Param("currentNodes") String currentNodes,
                             @Param("variablesJson") String variablesJson,
                             @Param("variablesTruncated") boolean variablesTruncated);

    /** Promote a queued run only while it is still eligible; cancellation can win concurrently. */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowRun r set r.status = 'running', r.startedAt = :startedAt, " +
            "r.heartbeatAt = :startedAt, r.ownerInstance = :ownerInstance " +
            "where r.id = :id and r.status = 'queued' and r.cancelRequested = false")
    int startQueued(@Param("id") String runId,
                    @Param("startedAt") LocalDateTime startedAt,
                    @Param("ownerInstance") String ownerInstance);
}
