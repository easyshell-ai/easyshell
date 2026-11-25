package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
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

    /** Report status is a projection of host_security_report; it must not rewrite scan state. */
    @Modifying
    @Query("update HostSecurityScan s set s.reportState = :state where s.id = :id")
    int updateReportState(@Param("id") Long id, @Param("state") String state);

    boolean existsByAiSessionIdIn(Collection<String> aiSessionIds);

    Optional<HostSecurityScan> findByActiveSessionId(String activeSessionId);

    Optional<HostSecurityScan> findByAiTurnId(String aiTurnId);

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
