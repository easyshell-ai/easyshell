package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface HostSecurityScanRepository extends JpaRepository<HostSecurityScan, Long> {

    Optional<HostSecurityScan> findByActorUserIdAndSubmissionKeyDigest(Long actorUserId, String submissionKeyDigest);

    /** Serializes report version allocation for one scan; the unique key stays the final guard. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from HostSecurityScan s where s.id = :id")
    Optional<HostSecurityScan> lockById(@Param("id") Long id);

    /** A late outcome for an older version must not replace a supplement's state. */
    @Modifying
    @Query("update HostSecurityScan s set s.reportState = :state where s.id = :id "
            + "and not exists (select r.id from HostSecurityReport r "
            + "where r.scanId = :id and r.reportVersion > :version)")
    int updateLatestReportState(@Param("id") Long id, @Param("version") int version,
                                @Param("state") String state);

    boolean existsByAiSessionIdIn(Collection<String> aiSessionIds);

    @Query("select distinct s.aiSessionId from HostSecurityScan s where s.aiSessionId in :aiSessionIds")
    List<String> findAiSessionIdsIn(@Param("aiSessionIds") Collection<String> aiSessionIds);

    Optional<HostSecurityScan> findByActiveSessionId(String activeSessionId);

    Optional<HostSecurityScan> findFirstByAiSessionIdOrderByIdDesc(String aiSessionId);

    Optional<HostSecurityScan> findByAiTurnId(String aiTurnId);

    /** Latest investigation admitted for a chat session; used when a failed manual scan resumes. */
    Optional<HostSecurityScan> findFirstByAiSessionIdAndScanTypeOrderByIdDesc(
            String aiSessionId, HostSecurityScanType scanType);

    boolean existsByScheduledTaskIdAndStatusIn(Long scheduledTaskId,
                                               Collection<HostSecurityScanStatus> statuses);

    Optional<HostSecurityScan> findFirstByScheduledTaskIdAndStatusInOrderByIdDesc(
            Long scheduledTaskId, Collection<HostSecurityScanStatus> statuses);

    Optional<HostSecurityScan> findTopByScheduledTaskIdOrderByIdDesc(Long scheduledTaskId);

    List<HostSecurityScan> findTop50ByStatusOrderByUpdatedAtAsc(HostSecurityScanStatus status);

    @Query("select s from HostSecurityScan s where (:status is null or s.status = :status)")
    Page<HostSecurityScan> search(@Param("status") HostSecurityScanStatus status, Pageable pageable);

    Page<HostSecurityScan> findByStatusIn(Collection<HostSecurityScanStatus> statuses, Pageable pageable);

    long countByStatusIn(Collection<HostSecurityScanStatus> statuses);
}
