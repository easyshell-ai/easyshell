package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Optional;

@Repository
public interface HostSecurityScanRepository extends JpaRepository<HostSecurityScan, Long> {

    Optional<HostSecurityScan> findByActorUserIdAndSubmissionKeyDigest(Long actorUserId, String submissionKeyDigest);

    Optional<HostSecurityScan> findByActiveSessionId(String activeSessionId);

    long countByStatusIn(Collection<HostSecurityScanStatus> statuses);
}
