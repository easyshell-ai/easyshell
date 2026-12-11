package com.easyshell.server.repository;

import com.easyshell.server.model.entity.WorkflowVersion;
import com.easyshell.server.model.entity.Workflow;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface WorkflowVersionRepository extends JpaRepository<WorkflowVersion, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from Workflow w where w.id = :id")
    Optional<Workflow> lockWorkflow(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from WorkflowVersion v where v.workflowId = :workflowId and v.isValid = false order by v.version desc")
    List<WorkflowVersion> lockDrafts(@Param("workflowId") Long workflowId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from WorkflowVersion v where v.id = :id and v.workflowId = :workflowId")
    Optional<WorkflowVersion> lockVersion(@Param("id") Long id, @Param("workflowId") Long workflowId);

    List<WorkflowVersion> findByWorkflowIdOrderByVersionDesc(Long workflowId);

    Optional<WorkflowVersion> findByWorkflowIdAndVersion(Long workflowId, Integer version);

    Optional<WorkflowVersion> findByIdAndWorkflowId(Long id, Long workflowId);

    Optional<WorkflowVersion> findFirstByWorkflowIdOrderByVersionDesc(Long workflowId);

    /**
     * Read-only projection of {@code [id, version]} for filling {@code Workflow.currentVersion} on the list page.
     *
     * <p>Do not load entire entities: a 20-workflow page would otherwise pull 20
     * MEDIUMTEXT definitions into memory.</p>
     */
    @Query("select v.id, v.version from WorkflowVersion v where v.id in :ids")
    List<Object[]> findIdAndVersionByIdIn(@Param("ids") Collection<Long> ids);

    boolean existsByWorkflowIdAndVersion(Long workflowId, Integer version);

    /**
     * The next version is the current maximum plus one, or one if there are no versions.
     * uk_wv_workflow_version protects the read-to-INSERT race. The caller translates
     * DataIntegrityViolationException to 409 VERSION_CONFLICT.
     */
    @Query("select coalesce(max(v.version), 0) from WorkflowVersion v where v.workflowId = :workflowId")
    int findMaxVersion(@Param("workflowId") Long workflowId);

    /**
     * Read-only projection of definition JSON. The drive() loop deserializes it
     * on each pass; skip the rest of the row so other large columns do not enter
     * the persistence context.
     */
    @Query("select v.definitionJson from WorkflowVersion v where v.id = :id")
    Optional<String> findDefinition(@Param("id") Long versionId);

    /**
     * The current draft is the workflow's highest-numbered unpublished version, used as the editor's working copy.
     */
    Optional<WorkflowVersion> findFirstByWorkflowIdAndIsValidFalseOrderByVersionDesc(Long workflowId);

    /**
     * Optimistic lock for draft saves (§6.1, PUT /{id}/versions/draft).
     * Match {@code base_version} and increment it on success. The next save must
     * send the new token.
     *
     * <p>Zero updated rows means the client token is stale, so return 409
     * VERSION_CONFLICT with the three choices. Do not merge automatically.</p>
     *
     * @return 1 if saved; 0 if base_version did not match
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update WorkflowVersion v set v.definitionJson = :definitionJson, " +
            "v.definitionSha256 = :definitionSha256, v.changelog = :changelog, " +
            "v.baseVersion = v.baseVersion + 1 " +
            "where v.id = :id and v.isValid = false and v.baseVersion = :expectedBaseVersion " +
            "and v.definitionSha256 = :expectedSha256")
    int saveDraftIfBaseVersionMatches(@Param("id") Long versionId,
                                      @Param("definitionJson") String definitionJson,
                                      @Param("definitionSha256") String definitionSha256,
                                      @Param("changelog") String changelog,
                                       @Param("expectedBaseVersion") int expectedBaseVersion,
                                       @Param("expectedSha256") String expectedSha256);

    /**
     * Publish by changing the draft's is_valid from false to true and filling
     * publishedAt, publishedBy, and estimatedRisk. The row is immutable thereafter;
     * definition_sha256 is the canonical execution fingerprint (§5.2).
     *
     * @return 1 if published; 0 if the row is missing or already published
     */
    @Deprecated
    default int publishDraftAtomically(Long versionId, LocalDateTime publishedAt, Long publishedBy,
                                       String estimatedRisk) {
        throw new UnsupportedOperationException("Publishing requires the validated draft snapshot");
    }

    /** Publish exactly the snapshot validated by the caller, including its changelog atomically. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update WorkflowVersion v set v.isValid = true, v.publishedAt = :publishedAt, " +
            "v.publishedBy = :publishedBy, v.estimatedRisk = :estimatedRisk, v.changelog = :changelog, " +
            "v.definitionJson = :frozenJson, v.definitionSha256 = :frozenSha256 " +
            "where v.id = :id and v.isValid = false and v.baseVersion = :baseVersion " +
            "and v.definitionSha256 = :definitionSha256")
    int publishValidatedDraftAtomically(@Param("id") Long versionId,
                                @Param("publishedAt") LocalDateTime publishedAt,
                                @Param("publishedBy") Long publishedBy,
                                @Param("estimatedRisk") String estimatedRisk,
                                @Param("changelog") String changelog,
                                @Param("baseVersion") int baseVersion,
                                @Param("definitionSha256") String definitionSha256,
                                 @Param("frozenJson") String frozenJson,
                                 @Param("frozenSha256") String frozenSha256);
}
