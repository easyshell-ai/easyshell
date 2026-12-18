package com.easyshell.server.repository;

import com.easyshell.server.model.entity.WorkflowNodeRun;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface WorkflowNodeRunRepository extends JpaRepository<WorkflowNodeRun, String> {

    List<WorkflowNodeRun> findByRunId(String runId);

    List<WorkflowNodeRun> findByRunIdOrderByNodeKeyAscAttemptAsc(String runId);

    List<WorkflowNodeRun> findByTaskId(String taskId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select n from WorkflowNodeRun n where n.id = :id and n.runId = :runId " +
            "and n.nodeKey = :nodeKey and n.attempt = :attempt and n.status = 'running'")
    Optional<WorkflowNodeRun> lockRunningAttempt(@Param("id") String id, @Param("runId") String runId,
                                                @Param("nodeKey") String nodeKey, @Param("attempt") Integer attempt);

    @Modifying(flushAutomatically = true)
    @Query("update WorkflowNodeRun n set n.taskId = :taskId where n.id = :id and n.status = 'running' and n.taskId is null")
    int bindTask(@Param("id") String id, @Param("taskId") String taskId);

    Optional<WorkflowNodeRun> findByRunIdAndNodeKeyAndAttempt(String runId, String nodeKey, Integer attempt);

    Optional<WorkflowNodeRun> findFirstByRunIdAndNodeKeyOrderByAttemptDesc(String runId, String nodeKey);

    /**
     * Derive waiting nodes from node_run rows. The run does not store a waiting_node_key field (MF-9).
     */
    List<WorkflowNodeRun> findByRunIdAndStatus(String runId, String status);

    /** Bounded discovery only; the engine must revalidate ownership under the run lock. */
    @Query("select distinct n.runId from WorkflowNodeRun n where n.status = 'waiting' " +
            "and (:after is null or n.runId > :after) order by n.runId")
    List<String> findWaitingRunIdsAfter(@Param("after") String after,
                                      org.springframework.data.domain.Pageable pageable);

    List<WorkflowNodeRun> findByRunIdAndStatusIn(String runId, Collection<String> statuses);

    long countByRunIdAndStatus(String runId, String status);

    long countByRunIdAndApprovalId(String runId, Long approvalId);

    /**
     * Return the largest attempt number for (runId, nodeKey), or empty if the caller
     * should start at one. uk_node_run guards races between this read and INSERT (§3.6).
     */
    @Query("select max(n.attempt) from WorkflowNodeRun n where n.runId = :runId and n.nodeKey = :nodeKey")
    Optional<Integer> findMaxAttempt(@Param("runId") String runId, @Param("nodeKey") String nodeKey);

    /**
     * Record an attempt conflict without inserting another row with the same unique key (MF-10, N7-f).
     * Conditionally mark the existing attempt failed with reason attempt_conflict.
     *
     * @return 1 if the existing row was marked failed; 0 if it is missing and the caller should only audit
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowNodeRun n set n.status = 'failed', n.errorCode = 'attempt_conflict', n.errorMessage = :reason, " +
            "n.finishedAt = :finishedAt where n.runId = :runId and n.nodeKey = :nodeKey and n.attempt = :attempt and n.status = 'running'")
    int markFailedIfPresent(@Param("runId") String runId,
                            @Param("nodeKey") String nodeKey,
                            @Param("attempt") int attempt,
                            @Param("reason") String reason,
                            @Param("finishedAt") LocalDateTime finishedAt);

    /** Wake only the specified attempt, rechecking its approval binding and decision in the update. */
    @Modifying(flushAutomatically = true)
    @Query(value = "update workflow_node_run n set status = 'running' where n.id = :id " +
            "and n.run_id = :runId and n.status = 'waiting' and n.approval_id = :approvalId " +
            // GROUP BY prevents MySQL from merging the derived table back into the UPDATE target (1093).
            "and not exists (select other.id from (select id, run_id, node_key, attempt, status " +
            "from workflow_node_run where run_id = :runId group by id, run_id, node_key, attempt, status) other where other.run_id = n.run_id " +
            "and other.node_key = n.node_key and other.id <> n.id " +
            "and (other.status = 'waiting' or other.attempt > n.attempt)) " +
            "and exists (select a.id from workflow_approval a where a.id = n.approval_id " +
            "and a.run_id = n.run_id and a.node_key = n.node_key and a.node_type = n.node_type " +
            "and a.status in ('approved', 'rejected', 'timeout', 'cancelled'))", nativeQuery = true)
    int resumeWaitingAttempt(@Param("id") String id, @Param("runId") String runId,
                             @Param("approvalId") Long approvalId);

    /**
     * Propagate cancellation by marking unstarted and waiting nodes cancelled (§3.10).
     * The task layer handles cancellation of jobs already dispatched to an agent idempotently.
     *
     * @return number of updated rows
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowNodeRun n set n.status = 'cancelled', n.errorCode = 'NODE_CANCELLED', n.errorMessage = :reason " +
            "where n.runId = :runId and n.status in ('pending', 'waiting')")
    int cancelUnfinishedNodes(@Param("runId") String runId, @Param("reason") String reason);

    /**
     * Scan attempts by status so the watchdog can detect abandoned or timed-out work.
     */
    List<WorkflowNodeRun> findByStatus(String status);

    /** During late or watchdog finalization, update only terminal fields and preserve stored approval, task, and execution evidence. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update WorkflowNodeRun n set n.status = :status, " +
            "n.inputJson = coalesce(n.inputJson, :inputJson), n.taskId = coalesce(n.taskId, :taskId), " +
            "n.errorCode = :errorCode, n.errorMessage = :errorMessage, n.finishedAt = :finishedAt, n.durationMs = :durationMs " +
            "where n.id = :id and n.status = 'running'")
    int closeStaleAttempt(@Param("id") String id, @Param("status") String status,
                          @Param("inputJson") String inputJson, @Param("taskId") String taskId,
                          @Param("errorCode") String errorCode, @Param("errorMessage") String errorMessage,
                           @Param("finishedAt") LocalDateTime finishedAt, @Param("durationMs") Long durationMs);

    /** Resume dispatch rejection: close only the exact claimed running attempt. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update WorkflowNodeRun n set n.status = 'cancelled', n.errorCode = 'resume_aborted', n.errorMessage = :errorMessage, " +
            "n.finishedAt = :finishedAt, n.durationMs = :durationMs " +
            "where n.id = :id and n.runId = :runId and n.nodeKey = :nodeKey " +
            "and n.attempt = :attempt and n.status = 'running'")
    int closeResumeAbortedAttempt(@Param("id") String id, @Param("runId") String runId,
                                  @Param("nodeKey") String nodeKey, @Param("attempt") Integer attempt,
                                  @Param("errorMessage") String errorMessage,
                                  @Param("finishedAt") LocalDateTime finishedAt,
                                  @Param("durationMs") Long durationMs);

    /**
     * Write the attempt's terminal state in the finishAttempt transaction (§3.2.2).
     *
     * <p>The {@code status = 'running'} condition lets only the first finisher update
     * the attempt. A late result, duplicate report, or executor still running after a
     * timeout sees zero affected rows and does not overwrite the outcome. This mirrors
     * {@code JobRepository.finalizeJobAtomically}.</p>
     *
     * <p>Include inputJson here (MF-13, P-1). The executor populates
     * {@code ctx.nodeRun().setInputJson(...)} after the original INSERT. Without this
     * update, {@code workflow_node_run.input_json} stays null and audit cannot recover
     * the parameters seen by the node.</p>
     *
     * @return 1 if the terminal state was written; 0 if the row is absent or no longer running
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update WorkflowNodeRun n set n.status = :status, n.inputJson = :inputJson, " +
            "n.outputJson = :outputJson, " +
            "n.outputSha256 = :outputSha256, n.previewSha256 = :previewSha256, n.rawParams = :rawParams, " +
            "n.artifactIds = :artifactIds, n.errorCode = :errorCode, n.errorMessage = :errorMessage, " +
            "n.warningMessage = :warningMessage, n.agentVersions = :agentVersions, n.taskId = coalesce(n.taskId, :taskId), " +
            "n.approvalId = case when :preserveApprovalBinding = true or n.nodeType = 'approval' then n.approvalId else :approvalId end, " +
            "n.cancelDelivered = :cancelDelivered, " +
            "n.finishedAt = :finishedAt, n.durationMs = :durationMs " +
            "where n.id = :id and n.status = 'running'")
    int finishAttemptAtomically(@Param("id") String nodeRunId,
                                @Param("status") String status,
                                @Param("inputJson") String inputJson,
                                @Param("outputJson") String outputJson,
                                @Param("outputSha256") String outputSha256,
                                @Param("previewSha256") String previewSha256,
                                @Param("rawParams") String rawParams,
                                @Param("artifactIds") String artifactIds,
                                @Param("errorCode") String errorCode,
                                @Param("errorMessage") String errorMessage,
                                @Param("warningMessage") String warningMessage,
                                @Param("agentVersions") String agentVersions,
                                @Param("taskId") String taskId,
                                @Param("approvalId") Long approvalId,
                                @Param("preserveApprovalBinding") boolean preserveApprovalBinding,
                                @Param("cancelDelivered") boolean cancelDelivered,
                                @Param("finishedAt") LocalDateTime finishedAt,
                                @Param("durationMs") Long durationMs);

    /** Suspend only the specified script-exec attempt with no task or approval binding. */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowNodeRun n set n.status = 'waiting', n.approvalId = :approvalId " +
            "where n.id = :id and n.runId = :runId and n.nodeKey = :nodeKey " +
            "and n.attempt = :attempt and n.nodeType = 'script-exec' and n.status = 'running' " +
            "and n.taskId is null and n.approvalId is null")
    int suspendDispatchAttempt(@Param("id") String id, @Param("runId") String runId,
                               @Param("nodeKey") String nodeKey, @Param("attempt") int attempt,
                               @Param("approvalId") Long approvalId);

    /** For ordinary approvals, bind only the specified running attempt before it has produced side effects. */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowNodeRun n set n.status = 'waiting', n.approvalId = :approvalId " +
            "where n.id = :id and n.runId = :runId and n.nodeKey = :nodeKey " +
            "and n.attempt = :attempt and n.nodeType = 'approval' and n.status = 'running' " +
            "and n.taskId is null and n.approvalId is null")
    int suspendApprovalAttempt(@Param("id") String id, @Param("runId") String runId,
                               @Param("nodeKey") String nodeKey, @Param("attempt") int attempt,
                               @Param("approvalId") Long approvalId);
}
