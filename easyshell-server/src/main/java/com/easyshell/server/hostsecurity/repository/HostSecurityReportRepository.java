package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface HostSecurityReportRepository extends JpaRepository<HostSecurityReport, Long> {

    List<HostSecurityReport> findByScanIdOrderByReportVersionDesc(Long scanId);

    Optional<HostSecurityReport> findFirstByScanIdOrderByReportVersionDesc(Long scanId);

    Optional<HostSecurityReport> findByIdAndScanId(Long id, Long scanId);

    /**
     * Only one renderer may move a report out of PENDING/FAILED. A repeat call sees zero rows
     * and returns the already claimed/ready row instead of rendering a second time.
     */
    @Modifying
    @Query("update HostSecurityReport r set r.status = :to where r.id = :id and r.status in :from")
    int claimRender(@Param("id") Long id,
                    @Param("to") HostSecurityReportStatus to,
                    @Param("from") Collection<HostSecurityReportStatus> from);
}
