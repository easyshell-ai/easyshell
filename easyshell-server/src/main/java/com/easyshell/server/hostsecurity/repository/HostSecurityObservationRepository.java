package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Append-only repository: only insert and read are declared. There is deliberately no
 * update/delete method for callers to misuse.
 */
@org.springframework.stereotype.Repository
public interface HostSecurityObservationRepository extends Repository<HostSecurityObservation, Long> {

    <S extends HostSecurityObservation> S save(S entity);

    List<HostSecurityObservation> findByFindingIdOrderByReceivedAtDescIdDesc(Long findingId);

    @Query("""
            select o from HostSecurityObservation o
            where o.scanId = :scanId and o.findingId in :findingIds
            order by o.findingId, o.receivedAt desc, o.id desc
            """)
    List<HostSecurityObservation> findReportObservations(@Param("scanId") Long scanId,
                                                         @Param("findingIds") Collection<Long> findingIds);

    List<HostSecurityObservation> findTop5ByFindingIdOrderByReceivedAtDescIdDesc(Long findingId);

    Optional<HostSecurityObservation> findTopByFindingIdOrderByIdDesc(Long findingId);

    List<HostSecurityObservation> findTop2ByFindingIdAndScanIdAndSessionIdAndTaskIdAndSourceAndJobIdIsNotNullOrderByIdAsc(
            Long findingId, Long scanId, String sessionId, String taskId,
            com.easyshell.server.hostsecurity.model.HostSecurityObservationSource source);

    Optional<HostSecurityObservation> findFirstByFindingIdAndScanIdAndSessionIdAndTaskIdAndSourceAndJobIdOrderByIdAsc(
            Long findingId, Long scanId, String sessionId, String taskId,
            com.easyshell.server.hostsecurity.model.HostSecurityObservationSource source, String jobId);

    /** Policy routing for late verify events: recover the scan that first observed the finding. */
    Optional<HostSecurityObservation> findTopByFindingIdAndScanIdIsNotNullOrderByIdDesc(Long findingId);

    long countByScanId(Long scanId);

    boolean existsByScanIdAndFindingId(Long scanId, Long findingId);

    /** Findings that belong to a scan, without copying observations into the report row. */
    @Query("select distinct o.findingId from HostSecurityObservation o where o.scanId = :scanId")
    List<Long> findFindingIdsByScanId(@Param("scanId") Long scanId);

    @Query("select count(distinct o.findingId) from HostSecurityObservation o where o.scanId = :scanId")
    long countDistinctFindingIdsByScanId(@Param("scanId") Long scanId);

    @Query("select o.scanId, count(distinct o.findingId) from HostSecurityObservation o "
            + "where o.scanId in :scanIds group by o.scanId")
    List<Object[]> countDistinctFindingIdsByScanIds(@Param("scanIds") Collection<Long> scanIds);
}
