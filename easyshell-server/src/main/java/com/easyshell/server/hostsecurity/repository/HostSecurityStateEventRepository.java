package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

/** Append-only repository: state history is written once and never rewritten. */
@org.springframework.stereotype.Repository
public interface HostSecurityStateEventRepository extends Repository<HostSecurityStateEvent, Long> {

    <S extends HostSecurityStateEvent> S save(S entity);

    List<HostSecurityStateEvent> findByFindingIdOrderByCreatedAtAscIdAsc(Long findingId);

    @Query("""
            select e from HostSecurityStateEvent e where e.findingId in :findingIds
            order by e.findingId, e.createdAt, e.id
            """)
    List<HostSecurityStateEvent> findReportEvents(@Param("findingIds") Collection<Long> findingIds);

    List<HostSecurityStateEvent> findTop10ByFindingIdOrderByCreatedAtDescIdAsc(Long findingId);
}
