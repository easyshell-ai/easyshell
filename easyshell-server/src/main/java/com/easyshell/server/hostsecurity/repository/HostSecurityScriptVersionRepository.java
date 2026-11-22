package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityScriptVersion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface HostSecurityScriptVersionRepository extends JpaRepository<HostSecurityScriptVersion, Long> {

    List<HostSecurityScriptVersion> findByFindingIdOrderByKindAscVersionDesc(Long findingId);

    List<HostSecurityScriptVersion> findByFindingIdAndKindAndActiveTrue(Long findingId,
                                                                      com.easyshell.server.hostsecurity.model.HostSecurityScriptKind kind);

    Optional<HostSecurityScriptVersion> findFirstByFindingIdAndKindOrderByVersionDesc(
            Long findingId, com.easyshell.server.hostsecurity.model.HostSecurityScriptKind kind);

    Optional<HostSecurityScriptVersion> findByIdAndFindingId(Long id, Long findingId);
}
