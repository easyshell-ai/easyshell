package com.easyshell.server.repository;

import com.easyshell.server.model.entity.Workflow;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;

@Repository
public interface WorkflowRepository extends JpaRepository<Workflow, Long> {

    /**
     * Global pagination in descending creation order. Admin in the method name is historical and does not affect authorization.
     */
    Page<Workflow> findAllByOrderByCreatedAtDesc(Pageable pageable);

    /**
     * Legacy ownership filter: only workflows created by the user or marked public. The current controller does not use it.
     */
    Page<Workflow> findByVisibilityOrCreatedByOrderByCreatedAtDesc(String visibility, Long createdBy, Pageable pageable);

    Page<Workflow> findByCreatedByOrderByCreatedAtDesc(Long createdBy, Pageable pageable);

    Page<Workflow> findByStatusOrderByCreatedAtDesc(String status, Pageable pageable);

    /**
     * Page through workflows (§6.1 GET /page). Admin is a historical name, not an authorization check.
     * Leave {@code status} unset to disable status filtering.
     *
     * <p>{@code keyword} matches names case-insensitively and {@code category} is an exact
     * match on the {@code idx_wf_category} column. Unset values disable their filters.
     * These are the only filters the controller accepts.</p>
     */
    @Query("select w from Workflow w where (:status is null " +
            "or (:status = 'active' and w.status <> 'archived') " +
            "or w.status = :status) " +
            "and (:keyword is null or lower(w.name) like lower(concat('%', :keyword, '%'))) " +
            "and (:category is null or w.category = :category) " +
            "order by w.createdAt desc")
    Page<Workflow> pageForAdmin(@Param("status") String status, @Param("keyword") String keyword,
                                @Param("category") String category, Pageable pageable);

    /**
     * Legacy paginated ownership filter: workflows created by the user or marked public.
     * The controller no longer calls it; read access requires only an active account and an existing resource.
     */
    @Query("select w from Workflow w where (w.visibility = 'public' or w.createdBy = :userId) " +
            "and (:status is null " +
            "or (:status = 'active' and w.status <> 'archived') " +
            "or w.status = :status) " +
            "and (:keyword is null or lower(w.name) like lower(concat('%', :keyword, '%'))) " +
            "and (:category is null or w.category = :category) " +
            "order by w.createdAt desc")
    Page<Workflow> pageForUser(@Param("status") String status, @Param("userId") Long userId,
                               @Param("keyword") String keyword, @Param("category") String category,
                               Pageable pageable);

    long countByCreatedBy(Long createdBy);

    boolean existsByIdAndCreatedBy(Long id, Long createdBy);

    /**
     * Atomically increment the run count on trigger.
     *
     * <p>A single UPDATE uses the database row lock to serialize increments. Separate
     * reads and writes can lose updates when triggers overlap.</p>
     *
     * @return 1 if incremented; 0 if the workflow does not exist
     */
    @Modifying(flushAutomatically = true)
    @Query("update Workflow w set w.runCount = w.runCount + 1, w.lastRunAt = :lastRunAt where w.id = :id")
    int incrementRunCountAtomically(@Param("id") Long workflowId, @Param("lastRunAt") LocalDateTime lastRunAt);

    /**
     * Atomically increment the success count when a run becomes succeeded.
     *
     * @return 1 if incremented; 0 if the workflow does not exist
     */
    @Modifying(flushAutomatically = true)
    @Query("update Workflow w set w.successCount = w.successCount + 1 where w.id = :id")
    int incrementSuccessCountAtomically(@Param("id") Long workflowId);

    /**
     * Update current_version_id after publication. It is an application-level reference to workflow_version.id.
     *
     * @return 1 if updated; 0 if the workflow does not exist
     */
    @Modifying(flushAutomatically = true)
    @Query("update Workflow w set w.currentVersionId = :versionId where w.id = :id")
    int updateCurrentVersionAtomically(@Param("id") Long workflowId, @Param("versionId") Long versionId);
}
