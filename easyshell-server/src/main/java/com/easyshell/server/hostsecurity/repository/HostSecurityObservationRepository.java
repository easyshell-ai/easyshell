package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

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

    List<HostSecurityObservation> findTop5ByFindingIdOrderByReceivedAtDescIdDesc(Long findingId);

    Optional<HostSecurityObservation> findTopByFindingIdOrderByIdDesc(Long findingId);

    long countByScanId(Long scanId);

    @Query("select count(distinct o.findingId) from HostSecurityObservation o where o.scanId = :scanId")
    long countDistinctFindingIdsByScanId(@Param("scanId") Long scanId);
}
