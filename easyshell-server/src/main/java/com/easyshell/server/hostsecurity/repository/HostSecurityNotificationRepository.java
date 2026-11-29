package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityNotification;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface HostSecurityNotificationRepository extends JpaRepository<HostSecurityNotification, Long> {

    Optional<HostSecurityNotification> findByDedupeKeyAndChannel(String dedupeKey, String channel);

    long countByEventId(String eventId);
}
