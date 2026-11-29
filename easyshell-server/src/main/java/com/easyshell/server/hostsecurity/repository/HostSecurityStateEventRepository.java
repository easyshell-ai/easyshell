package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import org.springframework.data.repository.Repository;

import java.util.List;

/** Append-only repository: state history is written once and never rewritten. */
@org.springframework.stereotype.Repository
public interface HostSecurityStateEventRepository extends Repository<HostSecurityStateEvent, Long> {

    <S extends HostSecurityStateEvent> S save(S entity);

    List<HostSecurityStateEvent> findByFindingIdOrderByCreatedAtAscIdAsc(Long findingId);

    List<HostSecurityStateEvent> findTop10ByFindingIdOrderByCreatedAtDescIdAsc(Long findingId);
}
