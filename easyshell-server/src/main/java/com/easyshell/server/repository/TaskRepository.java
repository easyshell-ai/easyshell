package com.easyshell.server.repository;

import com.easyshell.server.model.entity.Task;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface TaskRepository extends JpaRepository<Task, String> {

    @Query("select t.id from Task t where t.id in :ids")
    List<String> existingIds(@Param("ids") java.util.Set<String> ids);

    @Modifying(flushAutomatically = true)
    @Query("update Task t set t.source = 'workflow' where t.id = :id")
    int markWorkflowSource(@Param("id") String id);

    List<Task> findByCreatedByOrderByCreatedAtDesc(Long createdBy);


    List<Task> findAllByOrderByCreatedAtDesc();

    List<Task> findByStatus(Integer status);

    Page<Task> findAllByOrderByCreatedAtDesc(Pageable pageable);

    Page<Task> findByStatusOrderByCreatedAtDesc(Integer status, Pageable pageable);

    /**
     * Legacy owner-filtered pagination (B2). Current task read endpoints do not restrict by creator; retain this query for older callers.
     */
    Page<Task> findByCreatedByOrderByCreatedAtDesc(Long createdBy, Pageable pageable);

    Page<Task> findByStatusAndCreatedByOrderByCreatedAtDesc(Integer status, Long createdBy, Pageable pageable);

    long countByCreatedAtAfter(LocalDateTime time);

    long countByStatusAndCreatedAtAfter(Integer status, LocalDateTime time);

    long countByStatus(Integer status);

    long countByApprovalStatus(String approvalStatus);

    record InboxTask(String id, String name, Long createdBy, LocalDateTime createdAt, String source,
                     String approvalStatus, String riskLevel, String scriptContent) {}

    List<InboxTask> findByApprovalStatusInOrderByCreatedAtDescIdDesc(
            java.util.Collection<String> statuses, Pageable page);

    List<Task> findByApprovalStatusInOrderByCreatedAtDesc(java.util.Collection<String> approvalStatuses);

    /**
     * Read-only projection of task success, failure, and total counts.
     * A scalar database query avoids a stale Task entity in the persistence context
     * so completion uses the latest counts from the atomic update.
     */
    interface TaskCountProjection {

        Integer getSuccessCount();

        Integer getFailedCount();

        Integer getTotalCount();
    }

    @Query("select t.successCount as successCount, t.failedCount as failedCount, t.totalCount as totalCount " +
            "from Task t where t.id = :id")
    Optional<TaskCountProjection> findCountsById(@Param("id") String taskId);

    /**
     * Increment task success and failure counts atomically.
     *
     * <p>A single UPDATE serializes increments under the row lock. Concurrent
     * read-modify-write operations could lose increments and leave a task running
     * because the completed count never matches the total.</p>
     *
     * <p>flushAutomatically = true persists pending job and task changes in the
     * same transaction. Otherwise the first update in createAndDispatch can miss
     * a task row whose INSERT has not yet executed.</p>
     *
     * @return 1 if counts were updated; 0 if the task is missing and the caller should stop
     */
    @Modifying(flushAutomatically = true)
    @Query("update Task t set " +
            "t.successCount = t.successCount + case when :status = 2 then 1 else 0 end, " +
            "t.failedCount = t.failedCount + case when :status = 3 or :status = 4 then 1 else 0 end " +
            "where t.id = :id")
    int incrementCountersAtomically(@Param("id") String taskId, @Param("status") int status);

    /** Non-final result: count it and release the task row without a separate counts read. */
    @Modifying(flushAutomatically = true)
    @Query("update Task t set " +
            "t.successCount = t.successCount + case when :status = 2 then 1 else 0 end, " +
            "t.failedCount = t.failedCount + case when :status = 3 or :status = 4 then 1 else 0 end " +
            "where t.id = :id and t.status = 1 and t.successCount + t.failedCount + 1 < t.totalCount")
    int incrementCountersWhileRunning(@Param("id") String taskId, @Param("status") int status);

    /**
     * Finish a task atomically, only while its status is running (1).
     *
     * <p>Concurrent result handlers may all find that every job has finished.
     * The status predicate ensures only one writes the terminal state and prevents
     * later results from overwriting it. A no-op can be skipped safely.</p>
     *
     * @return 1 if this update finished the task; 0 if the task is absent or already terminal
     */
    @Modifying(flushAutomatically = true)
    @Query("update Task t set t.status = :status, t.finishedAt = :finishedAt " +
            "where t.id = :id and t.status = 1")
    int finishTaskAtomically(@Param("id") String taskId,
                             @Param("status") int status,
                             @Param("finishedAt") LocalDateTime finishedAt);
}
