package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface HostSecurityFindingRepository extends JpaRepository<HostSecurityFinding, Long> {

    Optional<HostSecurityFinding> findByAgentIdAndGenerationAndFingerprint(
            String agentId, Long generation, String fingerprint);

    /** Serializes script version numbering and result application for one finding. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from HostSecurityFinding f where f.id = :id")
    Optional<HostSecurityFinding> lockById(@Param("id") Long id);

    @Query("""
            select f from HostSecurityFinding f
            where (:severity is null or f.severity = :severity)
              and (:disposition is null or f.disposition = :disposition)
              and (:agentId is null or f.agentId = :agentId)
              and (:scanId is null or exists (
                    select 1 from HostSecurityObservation o
                    where o.findingId = f.id and o.scanId = :scanId))
              and (:keyword is null
                   or lower(f.title) like :keyword
                   or lower(f.assetKey) like :keyword
                   or lower(f.location) like :keyword)
            """)
    Page<HostSecurityFinding> search(@Param("severity") HostSecuritySeverity severity,
                                     @Param("disposition") HostSecurityDisposition disposition,
                                     @Param("agentId") String agentId,
                                     @Param("scanId") Long scanId,
                                     @Param("keyword") String keyword,
                                     Pageable pageable);

    @Query("""
            select f from HostSecurityFinding f
            where (:severity is null or f.severity = :severity)
              and (:disposition is null or f.disposition = :disposition)
              and (lower(f.agentId) like :hostLike or f.agentId in :agentIds)
              and (:scanId is null or exists (
                    select 1 from HostSecurityObservation o
                    where o.findingId = f.id and o.scanId = :scanId))
              and (:keyword is null
                   or lower(f.title) like :keyword
                   or lower(f.assetKey) like :keyword
                   or lower(f.location) like :keyword)
            """)
    Page<HostSecurityFinding> searchByHostMatch(@Param("severity") HostSecuritySeverity severity,
                                                @Param("disposition") HostSecurityDisposition disposition,
                                                @Param("hostLike") String hostLike,
                                                @Param("agentIds") Collection<String> agentIds,
                                                @Param("scanId") Long scanId,
                                                @Param("keyword") String keyword,
                                                Pageable pageable);

    @Query("select f.severity, count(f) from HostSecurityFinding f group by f.severity")
    List<Object[]> countGroupedBySeverity();

    @Query("select f.disposition, count(f) from HostSecurityFinding f group by f.disposition")
    List<Object[]> countGroupedByDisposition();
}
