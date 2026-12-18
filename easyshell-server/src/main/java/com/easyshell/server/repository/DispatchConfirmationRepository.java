package com.easyshell.server.repository;

import com.easyshell.server.model.entity.DispatchConfirmation;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Collection;
import java.util.Optional;
import java.util.List;
import java.time.LocalDateTime;

public interface DispatchConfirmationRepository extends JpaRepository<DispatchConfirmation, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from DispatchConfirmation c where c.id = :id")
    Optional<DispatchConfirmation> lockById(@Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from DispatchConfirmation c where c.pendingTaskId = :taskId")
    Optional<DispatchConfirmation> lockByPendingTaskId(@Param("taskId") String taskId);

    // A primary-key lookup under InnoDB REPEATABLE READ can lock an already approved row
    // even when the status predicate fails. Seek the pending index entry (status, expiry, PK)
    // so a stale decision cannot take the winner's send lock after its commit.
    @Query(value = """
            SELECT id FROM dispatch_confirmation /*! FORCE INDEX (idx_dispatch_confirmation_expiry) */
            WHERE status='pending' AND expires_at=:expiresAt AND id=:id
                AND pending_task_id=:taskId AND source='scheduled' AND consumed_at IS NULL FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<String> tryLockScheduledDecision(@Param("id") String id, @Param("taskId") String taskId,
                                              @Param("expiresAt") LocalDateTime expiresAt);

    Optional<DispatchConfirmation> findByPendingTaskId(String pendingTaskId);

    List<DispatchConfirmation> findByPendingTaskIdIn(Collection<String> pendingTaskIds);

    List<DispatchConfirmation> findTop100ByStatusAndExpiresAtLessThanEqualOrderByExpiresAtAsc(String status, LocalDateTime now);
}
