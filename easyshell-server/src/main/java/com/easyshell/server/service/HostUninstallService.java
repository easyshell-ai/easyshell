package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** Managed uninstall orchestration and an independent terminal-state finalizer. */
@Slf4j
@Service
@RequiredArgsConstructor
public class HostUninstallService {
    private static final String FINALIZE_PENDING = "PENDING";
    private static final String FINALIZE_PROCESSING = "PROCESSING";
    private static final String FINALIZE_FAILED = "FAILED";
    private static final int MAX_FINALIZE_ATTEMPTS = 5;

    private final AgentRepository agents;
    private final HostProvisionAttempts attempts;
    private final HostLifecycleService lifecycle;
    private final JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.ai.service.ChatNotificationService notifications;

    public record Info(boolean managed, String command) {
    }

    public record UninstallTicket(String attemptId, Long credentialId) { }

    public Info info(String agentId) {
        requireAgent(agentId);
        if (attempts.managedCredentialForAgent(agentId) != null) return new Info(true, null);
        return new Info(false, HostUninstallCommand.render(agentId));
    }

    /**
     * Queues the managed uninstall and returns its task id immediately. The remote Agent is
     * never touched without proof. The scheduled finalizer retires the platform identity
     * after the remote attempt reaches UNINSTALLED, independent of this HTTP request.
     */
    public UninstallTicket requestUninstall(String agentId, long actorId, String actorName, boolean force) {
        requireAgent(agentId);
        Long credentialId = attempts.managedCredentialForAgent(agentId);
        if (credentialId == null) throw new BusinessException(409, "UNINSTALL_NOT_MANAGED");
        if (!force && lifecycle.activeJobs(agentId) > 0) throw new BusinessException(409, "ACTIVE_TASKS");

        var confirmation = attempts.prepareConfirmation(credentialId, "UNINSTALL");
        String attemptId = attempts.consumeConfirmation(credentialId, confirmation.id());
        return new UninstallTicket(attemptId, credentialId);
    }

    /**
     * Reconciles terminal uninstalls whose original request already disappeared. The claim
     * update makes the finalization single-writer across threads and restarted instances.
     */
    @Scheduled(fixedDelay = 5_000)
    public void finalizeCompletedUninstalls() {
        List<java.util.Map<String, Object>> rows;
        Instant now = Instant.now();
        try {
            // Older builds left the deleting badge on failed attempts. Clear only when
            // the host has no active or successfully executed uninstall still to finish.
            jdbc.update("UPDATE agent SET lifecycle_state=NULL WHERE lifecycle_state='DELETING' AND id IN ("
                    + "SELECT i.agent_id FROM host_managed_install i JOIN host_provision_attempt a ON a.managed_install_id=i.id "
                    + "JOIN host_credential c ON c.latest_attempt_id=a.id WHERE a.operation='UNINSTALL' "
                    + "AND a.finished_at IS NOT NULL AND a.status IN ('FAILED','INTERRUPTED_UNKNOWN','CANCELLED')) "
                    + "AND id NOT IN (SELECT i.agent_id FROM host_managed_install i "
                    + "JOIN host_provision_attempt a ON a.managed_install_id=i.id WHERE a.operation='UNINSTALL' "
                    + "AND (a.finished_at IS NULL OR (a.status='UNINSTALLED' AND "
                    + "(a.finalize_state IS NULL OR a.finalize_state IN ('PENDING','PROCESSING')))))");
            // Historical builds used summary as a lock. Migrate that marker into the
            // structured state without replaying any remote operation.
            jdbc.update("UPDATE host_provision_attempt SET finalize_state=?,updated_at=? "
                            + "WHERE operation='UNINSTALL' AND status='UNINSTALLED' "
                            + "AND finalize_state IS NULL AND summary='UNINSTALL_FINALIZING'",
                    FINALIZE_PENDING, Timestamp.from(now));
            // A process crash while finalizing leaves PROCESSING behind. Reclaim only stale
            // claims; never replay the remote uninstall itself.
            jdbc.update("UPDATE host_provision_attempt SET finalize_state=?,updated_at=? "
                            + "WHERE operation='UNINSTALL' AND status='UNINSTALLED' AND finalize_state=? "
                            + "AND finalize_started_at < ?",
                    FINALIZE_PENDING, Timestamp.from(now), FINALIZE_PROCESSING, Timestamp.from(now.minusSeconds(120)));
            rows = jdbc.queryForList("SELECT a.id,a.initiated_by,i.agent_id "
                    + "FROM host_provision_attempt a "
                    + "JOIN host_managed_install i ON i.id=a.managed_install_id "
                    + "JOIN host_credential c ON c.id=a.credential_id "
                    + "WHERE a.operation='UNINSTALL' AND a.status='UNINSTALLED' "
                    + "AND a.finished_at IS NOT NULL AND c.active_attempt_id IS NULL "
                    + "AND a.finalize_attempts<? "
                    + "AND (a.finalize_state IS NULL OR a.finalize_state=? OR "
                    + "(a.finalize_state=? AND a.updated_at<?)) "
                    + "ORDER BY a.finished_at ASC LIMIT 20",
                    MAX_FINALIZE_ATTEMPTS, FINALIZE_PENDING, FINALIZE_FAILED,
                    Timestamp.from(now.minusSeconds(30)));
        } catch (RuntimeException unavailable) {
            // A startup race with schema validation must not stop the application.
            log.debug("Uninstall finalizer query unavailable: {}", unavailable.getClass().getSimpleName());
            return;
        }
        for (var row : rows) {
            String attemptId = String.valueOf(row.get("id"));
            Timestamp claimedAt = Timestamp.from(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
            int claimed = jdbc.update("UPDATE host_provision_attempt SET finalize_state=?,"
                            + "finalize_started_at=?,updated_at=? "
                            + "WHERE id=? AND operation='UNINSTALL' AND status='UNINSTALLED' "
                            + "AND (finalize_state IS NULL OR finalize_state=? OR finalize_state=?)",
                    FINALIZE_PROCESSING, claimedAt, claimedAt, attemptId, FINALIZE_PENDING, FINALIZE_FAILED);
            if (claimed != 1) continue;
            String agentId = String.valueOf(row.get("agent_id"));
            long actorId = ((Number) row.get("initiated_by")).longValue();
            try {
                lifecycle.finalizeManagedUninstall(attemptId, agentId, claimedAt);
            } catch (RuntimeException failure) {
                log.warn("Uninstall finalization failed for attempt {}: {}", attemptId,
                        failure.getClass().getSimpleName());
                int failed = jdbc.update("UPDATE host_provision_attempt SET finalize_state=?,"
                                + "finalize_attempts=finalize_attempts+1,finalize_error=?,"
                                + "updated_at=? WHERE id=? AND finalize_state='PROCESSING' AND finalize_started_at=?",
                        FINALIZE_FAILED, failure.getClass().getSimpleName(), Timestamp.from(Instant.now()), attemptId, claimedAt);
                if (failed == 1) notifyFinalization(actorId, agentId, attemptId, "FAILED");
                continue;
            }
            notifyFinalization(actorId, agentId, attemptId, "DONE");
        }
    }

    private void notifyFinalization(long actorId, String agentId, String attemptId, String status) {
        if (notifications == null) return;
        try {
            notifications.hostOperation(actorId, "HOST_UNINSTALL", "action=UNINSTALL target=" + agentId + " status=" + status,
                    "host-uninstall:" + attemptId, "hp:" + credentialIdOf(attemptId) + ":" + attemptId);
        } catch (RuntimeException failure) {
            log.warn("Uninstall finalization notification failed for attempt {}: {}", attemptId,
                    failure.getClass().getSimpleName());
        }
    }

    private Long credentialIdOf(String attemptId) {
        return jdbc.queryForObject("SELECT credential_id FROM host_provision_attempt WHERE id=?", Long.class, attemptId);
    }

    private void requireAgent(String agentId) {
        if (agentId == null || agentId.isBlank() || agents.findById(agentId).isEmpty()) {
            throw new BusinessException(404, "Agent not found: " + agentId);
        }
    }
}
