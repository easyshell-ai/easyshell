package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface HostSecurityScanRepository extends JpaRepository<HostSecurityScan, Long> {

    Optional<HostSecurityScan> findByActorUserIdAndSubmissionKeyDigest(Long actorUserId, String submissionKeyDigest);

    Optional<HostSecurityScan> findByActiveSessionId(String activeSessionId);

    boolean existsByScheduledTaskIdAndStatusIn(Long scheduledTaskId,
                                               Collection<HostSecurityScanStatus> statuses);

    Optional<HostSecurityScan> findFirstByScheduledTaskIdAndStatusInOrderByIdDesc(
            Long scheduledTaskId, Collection<HostSecurityScanStatus> statuses);

    Optional<HostSecurityScan> findTopByScheduledTaskIdOrderByIdDesc(Long scheduledTaskId);

    List<HostSecurityScan> findTop50ByStatusOrderByUpdatedAtAsc(HostSecurityScanStatus status);

    @Query("select s from HostSecurityScan s where (:status is null or s.status = :status)")
    Page<HostSecurityScan> search(@Param("status") HostSecurityScanStatus status, Pageable pageable);

    long countByStatusIn(Collection<HostSecurityScanStatus> statuses);
}
