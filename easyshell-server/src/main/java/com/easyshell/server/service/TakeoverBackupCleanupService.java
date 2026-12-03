package com.easyshell.server.service;

import com.easyshell.server.websocket.AgentWebSocketHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Deletes a takeover recovery copy only after the replacement Agent is connected. */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "easyshell.host.takeover-backup-cleanup-enabled", havingValue = "true")
public class TakeoverBackupCleanupService {
    private final JdbcTemplate jdbc;
    private final ManagedHostLifecycleService lifecycle;
    private final AgentWebSocketHandler sockets;

    @Scheduled(fixedDelay = 10_000)
    public void cleanConnectedTakeovers() {
        var rows = jdbc.queryForList("SELECT a.id attempt_id,a.initiated_by,i.agent_id "
                + "FROM host_provision_attempt a "
                + "JOIN host_managed_install i ON i.attempt_id=a.id "
                + "WHERE a.operation='TAKEOVER' AND a.status='INSTALLED_VERIFIED' "
                + "AND i.lifecycle='INSTALLED' AND i.registration_verified_at IS NOT NULL "
                + "AND a.takeover_backup_cleaned_at IS NULL");
        for (var row : rows) {
            String attemptId = String.valueOf(row.get("attempt_id"));
            String agentId = String.valueOf(row.get("agent_id"));
            if (!sockets.isAgentConnected(agentId)) continue;
            long actorId = ((Number) row.get("initiated_by")).longValue();
            try {
                if (!lifecycle.cleanupTakeoverBackup(agentId, attemptId, actorId)) continue;
                jdbc.update("UPDATE host_provision_attempt SET takeover_backup_cleaned_at=CURRENT_TIMESTAMP(6) "
                        + "WHERE id=? AND takeover_backup_cleaned_at IS NULL", attemptId);
            } catch (RuntimeException failure) {
                // Retain the copy and retry on a later sweep; the new Agent stays live.
                log.warn("Takeover backup cleanup deferred for attempt {}: {}", attemptId,
                        failure.getClass().getSimpleName());
            }
        }
    }
}
