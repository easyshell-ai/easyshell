package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTargetId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface HostSecurityScanTargetRepository extends JpaRepository<HostSecurityScanTarget, HostSecurityScanTargetId> {

    @Query("select t from HostSecurityScanTarget t where t.id.scanId = :scanId order by t.id.agentId")
    List<HostSecurityScanTarget> findByScanId(@Param("scanId") Long scanId);

    @Query("select t from HostSecurityScanTarget t where t.id.scanId in :scanIds order by t.id.scanId, t.id.agentId")
    List<HostSecurityScanTarget> findByScanIdIn(@Param("scanIds") Collection<Long> scanIds);

    @Query("select t from HostSecurityScanTarget t where t.id.scanId = :scanId and t.id.agentId = :agentId")
    Optional<HostSecurityScanTarget> findFrozenTarget(@Param("scanId") Long scanId,
                                                      @Param("agentId") String agentId);

    @Query("select t.id.scanId, count(t) from HostSecurityScanTarget t "
            + "where t.id.scanId in :scanIds group by t.id.scanId")
    List<Object[]> countByScanIdIn(@Param("scanIds") Collection<Long> scanIds);
}
