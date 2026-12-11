package com.easyshell.server.service.impl;

import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Write task counters and terminal states.
 *
 * <p>Keep this entry point in a separate bean: createAndDispatch dispatches in
 * {@code TransactionSynchronization.afterCommit()}, when the committed
 * transaction's EntityManager is still bound to the thread. Without a usable
 * transaction, Hibernate rejects {@code @Modifying} queries with
 * {@code TransactionRequiredException}, translated by Spring as
 * {@code InvalidDataAccessApiUsageException}. {@code save()} can appear to
 * succeed but silently lose changes because there is no flush. REQUIRES_NEW
 * provides a fresh transaction for post-commit writes.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskCounterService {

    private final TaskRepository taskRepository;
    private final JobRepository jobRepository;
    private org.springframework.jdbc.core.JdbcTemplate sendProtocolJdbc;

    @org.springframework.beans.factory.annotation.Autowired
    public void setSendProtocolJdbc(org.springframework.jdbc.core.JdbcTemplate jdbc) { this.sendProtocolJdbc = jdbc; }

    /**
     * Finish a job after dispatch fails, then update task counts atomically.
     *
     * <p>REQUIRES_NEW suspends the outer synchronization whose transaction has already
     * committed but has not yet released resources. Both writes commit through a
     * new EntityManager and transaction. The afterCommit caller can use this whether
     * or not it still has an active transaction.</p>
     *
     * @param job the job with terminal status, output, and finishedAt set
     * @param jobStatus 2 for success, 3 for failure, 4 for timeout; other statuses are not counted
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void applyJobResultInNewTransaction(Job job, int jobStatus) {
        if (jobStatus != 2 && jobStatus != 3 && jobStatus != 4 && jobStatus != 5) {
            throw new IllegalArgumentException("Invalid terminal job status");
        }
        if (jobRepository.finalizeJobAtomically(job.getId(), jobStatus, job.getExitCode(),
                job.getOutput(), job.getFinishedAt() == null ? LocalDateTime.now() : job.getFinishedAt()) == 1) {
            incrementCounters(job.getTaskId(), jobStatus);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean failPendingDispatch(Job job, int status, String output) {
        if (status != 3 && status != 4) throw new IllegalArgumentException("Invalid unclaimed job status");
        if (jobRepository.failUnclaimedDispatch(job.getId(), status, output, LocalDateTime.now()) != 1) return false;
        incrementCounters(job.getTaskId(), status);
        return true;
    }

    /** Compare-and-set and counters share one transaction, including late UNKNOWN reconciliation. */
    @Transactional
    public boolean resolveSentJob(String jobId, String taskId, int status, Integer exitCode, String output, String resultPayload) {
        if (status != 2 && status != 3 && status != 4) return false;
        if (jobRepository.resolveSentJobAtomically(jobId, status, exitCode, output, resultPayload,
                LocalDateTime.now()) != 1) return false;
        incrementCounters(taskId, status);
        return true;
    }

    /**
     * Apply a terminal job result to the task in the caller's transaction.
     *
     * <p>Use this from transactional paths (reportJobResult, timeoutStaleJobs,
     * failRunningJobsForAgent, and the synchronous createAndDispatch failure path).
     * REQUIRED keeps both writes in one commit, so a terminal job is never visible
     * without its corresponding count update.</p>
     *
     * @param taskId the task ID
     * @param jobStatus 2 for success, 3 for failure, 4 for timeout; other statuses are not counted
     */
    @Transactional
    public void applyJobResult(String taskId, int jobStatus) {
        incrementCounters(taskId, jobStatus);
    }

    /**
     * Apply a terminal job result to the task atomically.
     *
     * <p>The old approach read all jobs, recalculated counts, then saved the task.
     * Concurrent results could overwrite one another, leaving the task running
     * because the completed count never reached the total.</p>
     *
     * <p>First call {@link TaskRepository#incrementCountersAtomically}; its affected
     * row count indicates whether the task exists. Read fresh counts with a scalar
     * projection, then call {@link TaskRepository#finishTaskAtomically} if all jobs
     * are terminal. The status = 1 predicate allows only one terminal update. Each
     * job is counted once because finishing the job itself uses a conditional UPDATE.</p>
     *
     * @param jobStatus 2 for success, 3 for failure, 4 for timeout; other statuses are not counted
     */
    private void incrementCounters(String taskId, int jobStatus) {
        if ((jobStatus == 2 || jobStatus == 3 || jobStatus == 4)
                && taskRepository.incrementCountersWhileRunning(taskId, jobStatus) == 1) {
            return;
        }

        int incremented = taskRepository.incrementCountersAtomically(taskId, jobStatus);
        if (incremented == 0) {
            log.warn("Task {} not found while applying job status {}", taskId, jobStatus);
            return;
        }

        TaskRepository.TaskCountProjection counts = taskRepository.findCountsById(taskId).orElse(null);
        if (counts == null) {
            return;
        }

        int success = counts.getSuccessCount() != null ? counts.getSuccessCount() : 0;
        int failed = counts.getFailedCount() != null ? counts.getFailedCount() : 0;
        int total = counts.getTotalCount() != null ? counts.getTotalCount() : 0;

        // Finish only after every job is terminal. The status = 1 predicate ensures one writer wins under concurrency.
        if (total > 0 && success + failed >= total) {
            int status;
            if (failed == 0) {
                status = 2; // success
            } else if (success == 0) {
                status = 4; // failed
            } else {
                status = 3; // partial_success
            }
            int finished = taskRepository.finishTaskAtomically(taskId, status, LocalDateTime.now());
            if (finished == 0 && sendProtocolJdbc != null) {
                finished = sendProtocolJdbc.update("UPDATE task SET status = ?, finished_at = ? WHERE id = ? AND status = 7 AND NOT EXISTS (SELECT 1 FROM job j WHERE j.task_id = task.id AND j.status = 6)",
                        status, LocalDateTime.now(), taskId);
            }
            if (finished == 0) {
                log.debug("Task {} was already finalized by a concurrent report", taskId);
            }
        }
    }
}
