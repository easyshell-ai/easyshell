package com.easyshell.server.repository;

import com.easyshell.server.model.entity.WorkflowApproval;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface WorkflowApprovalRepository extends JpaRepository<WorkflowApproval, Long> {

    List<WorkflowApproval> findByRunId(String runId);

    Optional<WorkflowApproval> findByRunIdAndNodeKey(String runId, String nodeKey);

    /**
     * Return only pending, unexpired approvals awaiting a decision (§3.8). The watchdog times out expired rows.
     */
    List<WorkflowApproval> findByStatusAndExpiresAtAfter(String status, LocalDateTime now);

    List<WorkflowApproval> findTop100ByOrderByCreatedAtDesc();

    List<WorkflowApproval> findTop100ByStatusOrderByCreatedAtDesc(String status);

    /**
     * Watchdog scan for approvals that have passed expires_at (§3.10).
     */
    List<WorkflowApproval> findByStatusAndExpiresAtBefore(String status, LocalDateTime now);

    /**
     * Sole write path for the decision endpoint (MF-8); only transition the state.
     *
     * <p>Require pending status and the expected version. The same statement
     * increments version on success. Zero affected rows means a decision already
     * landed (409 APPROVAL_DECIDED) or the version advanced. Do not retry the write.</p>
     *
     * @return 1 if the decision was stored; 0 if not pending or the version did not match
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowApproval a set a.status = :status, a.decidedBy = :decidedBy, " +
            "a.decidedAt = :decidedAt, a.decisionComment = :decisionComment, a.version = a.version + 1 " +
            "where a.id = :id and a.status = 'pending' and a.version = :expectedVersion " +
            "and a.expiresAt is not null and a.expiresAt > :decidedAt")
    int decideIfPending(@Param("id") Long approvalId,
                        @Param("status") String status,
                        @Param("decidedBy") Long decidedBy,
                        @Param("decidedAt") LocalDateTime decidedAt,
                        @Param("decisionComment") String decisionComment,
                        @Param("expectedVersion") int expectedVersion);

    /**
     * Cancel any remaining pending approvals when their run becomes terminal (SF-7).
     *
     * @return number of affected rows
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowApproval a set a.status = 'cancelled' where a.runId = :runId and a.status = 'pending'")
    int cancelPendingByRunId(@Param("runId") String runId);

    /**
     * Expire an approval once it reaches expires_at (§3.10, approval-level timeout).
     *
     * <p>Use the same version check as {@link #decideIfPending}. The watchdog and a
     * manual decision race; the first update wins and the second does nothing.</p>
     *
     * @return 1 if it was timed out; 0 if not pending or the version did not match
     */
    @Modifying(flushAutomatically = true)
    @Query("update WorkflowApproval a set a.status = 'timeout' " +
            "where a.id = :id and a.status = 'pending' and a.version = :expectedVersion")
    int expireIfPending(@Param("id") Long approvalId, @Param("expectedVersion") int expectedVersion);
}
