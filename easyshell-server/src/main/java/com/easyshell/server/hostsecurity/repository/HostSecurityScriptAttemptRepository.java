package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityScriptAttempt;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptExecutionState;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface HostSecurityScriptAttemptRepository extends JpaRepository<HostSecurityScriptAttempt, Long> {

    Optional<HostSecurityScriptAttempt> findByFindingIdAndIdempotencyKey(Long findingId, String idempotencyKey);

    Optional<HostSecurityScriptAttempt> findByIdAndFindingId(Long id, Long findingId);

    Page<HostSecurityScriptAttempt> findByFindingId(Long findingId, Pageable pageable);

    /** Bounded poll window; the service re-checks each row under lock. */
    List<HostSecurityScriptAttempt> findTop50ByExecutionStateInOrderByIdAsc(
            Collection<HostSecurityScriptExecutionState> states);

    /**
     * H-2A may reconcile an UNKNOWN job once an authenticated late result arrives. Only that
     * already-terminal job is eligible; this never turns UNKNOWN into a new dispatch.
     */
    @Query("select a from HostSecurityScriptAttempt a, Job j "
            + "where a.jobId = j.id and a.executionState = :state and a.applyState = :applyState "
            + "and j.status = 2 and j.resultPayload is not null order by a.id")
    List<HostSecurityScriptAttempt> findLateResultReady(
            @Param("state") HostSecurityScriptExecutionState state,
            @Param("applyState") com.easyshell.server.hostsecurity.model.HostSecurityScriptApplyState applyState);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from HostSecurityScriptAttempt a where a.id = :id")
    Optional<HostSecurityScriptAttempt> lockById(@Param("id") Long id);
}
