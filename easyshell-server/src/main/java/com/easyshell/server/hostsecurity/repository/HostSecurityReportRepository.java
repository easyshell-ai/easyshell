package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface HostSecurityReportRepository extends JpaRepository<HostSecurityReport, Long> {

    List<HostSecurityReport> findByScanIdOrderByReportVersionDesc(Long scanId);

    Optional<HostSecurityReport> findFirstByScanIdOrderByReportVersionDesc(Long scanId);

    Optional<HostSecurityReport> findByIdAndScanId(Long id, Long scanId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from HostSecurityReport r where r.id = :id")
    Optional<HostSecurityReport> lockById(@Param("id") Long id);

    @Query("select r.id from HostSecurityReport r where r.status in :statuses "
            + "and coalesce(r.generatedAt, r.createdAt) <= :cutoff order by r.createdAt, r.id")
    List<Long> findExpiredRenderIds(@Param("statuses") Collection<HostSecurityReportStatus> statuses,
                                    @Param("cutoff") LocalDateTime cutoff, Pageable page);
}
