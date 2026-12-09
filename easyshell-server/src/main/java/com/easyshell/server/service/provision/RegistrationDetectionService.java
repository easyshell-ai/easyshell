package com.easyshell.server.service.provision;

import com.easyshell.server.ai.service.HostIntelligenceService;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.inventory.HostInventoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** One exact built-in detection per proven installation, attributed to its initiating user. */
@Service
@Slf4j
@RequiredArgsConstructor
public class RegistrationDetectionService {
    private final JdbcTemplate jdbc;
    private final HostIntelligenceService intelligence;
    private final HostInventoryService inventory;
    private final LiteUserAccess users;
    private final com.easyshell.server.service.HostLifecycleService lifecycle;
    @org.springframework.beans.factory.annotation.Value("${easyshell.host.takeover-auto-retire-enabled:false}")
    private boolean takeoverAutoRetireEnabled;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void registered(String agentId, String proof) {
        // Older/manual registration has no installation actor and grants no user capability.
        if (proof == null || !proof.matches("[a-f0-9]{64}")) return;
        var rows = jdbc.queryForList("SELECT i.id,i.install_nonce,a.initiated_by FROM host_managed_install i JOIN host_provision_attempt a ON a.id=i.attempt_id JOIN host_credential c ON c.id=i.credential_id WHERE i.agent_id=? AND i.install_nonce=? AND i.lifecycle='INSTALLED' AND i.registration_verified_at IS NOT NULL AND a.status='INSTALLED_VERIFIED' AND c.target_revision=i.target_revision AND c.archived_at IS NULL", agentId, proof);
        if (rows.size() != 1) return;
        var row = rows.get(0);
        if (!MessageDigest.isEqual(proof.getBytes(StandardCharsets.US_ASCII),
                row.get("install_nonce").toString().getBytes(StandardCharsets.US_ASCII))) return;
        String install = row.get("id").toString();
        if (!jdbc.queryForList("SELECT install_id FROM host_registration_detection WHERE install_id=?", install).isEmpty()) return;
        Long actor = ((Number) row.get("initiated_by")).longValue();
        users.requireActive(actor);
        // This method retains the fixed script verifier and the sole TaskService risk gate.
        // Let the post-process outbox retry a dispatch failure; the Agent auth response is
        // already committed and never depends on this call.
        String task = inventory.collect(agentId, actor);
        jdbc.update("INSERT INTO host_registration_detection(install_id,agent_id,actor_id,task_id,created_at) VALUES(?,?,?,?,CURRENT_TIMESTAMP(6))", install, agentId, actor, task);
        if (takeoverAutoRetireEnabled) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { retireProvenTakeoverIdentity(install, agentId, actor); }
                    });
        }
    }

    /**
     * The replacement has registered, so a takeover's proven old identity can now be
     * retired. Never retire an identity that shares the replacement's credential: that
     * would archive the live connection record during its own registration.
     */
    private void retireProvenTakeoverIdentity(String install, String newAgentId, long actor) {
        try {
            var rows = jdbc.queryForList("SELECT a.takeover_old_agent_id,i.credential_id "
                    + "FROM host_managed_install i JOIN host_provision_attempt a ON a.id=i.attempt_id "
                    + "WHERE i.id=?", install);
            if (rows.size() != 1) return;
            Object oldValue = rows.get(0).get("takeover_old_agent_id");
            if (oldValue == null) return;
            String oldAgentId = String.valueOf(oldValue);
            if (oldAgentId.equals(newAgentId)) return;
            Object credential = rows.get(0).get("credential_id");
            if (credential != null) {
                Integer shared = jdbc.queryForObject("SELECT COUNT(*) FROM host_managed_install "
                        + "WHERE agent_id=? AND credential_id=?", Integer.class, oldAgentId,
                        ((Number) credential).longValue());
                if (shared != null && shared > 0) return;
            }
            lifecycle.removeHost(oldAgentId, actor, "TAKEOVER", true);
        } catch (RuntimeException failure) {
            log.warn("Takeover identity retirement deferred for install {}: {}", install,
                    failure.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void collectCompleted() {
        for (var row : jdbc.queryForList("SELECT d.install_id,d.agent_id,d.actor_id,d.task_id,j.status,r.status AS inventory_status "
                + "FROM host_registration_detection d JOIN job j ON j.task_id=d.task_id "
                + "LEFT JOIN host_inventory_run r ON r.task_id=d.task_id "
                + "WHERE d.parsed_at IS NULL AND ((r.task_id IS NULL AND j.status>=2) "
                + "OR r.status IN ('COMPLETED','FAILED','UNKNOWN')) "
                + "GROUP BY d.install_id,d.agent_id,d.actor_id,d.task_id,j.status,r.status HAVING COUNT(*)=1")) {
            String task = row.get("task_id").toString();
            try {
                // Generic runs store their own receipts. Only pre-upgrade jobs use the legacy parser.
                if (row.get("inventory_status") == null && ((Number) row.get("status")).intValue() == 2)
                    intelligence.parseAndStoreAuthorized(task, row.get("agent_id").toString(), ((Number) row.get("actor_id")).longValue());
                jdbc.update("UPDATE host_registration_detection SET parsed_at=CURRENT_TIMESTAMP(6) WHERE install_id=? AND parsed_at IS NULL", row.get("install_id"));
            } catch (RuntimeException rejected) {
                // Never redispatch an uncertain/failed task; retain it for manual inspection.
                log.warn("Initial inventory collection rejected for installation {} ({})",
                        row.get("install_id"), rejected.getClass().getSimpleName());
                jdbc.update("UPDATE host_registration_detection SET parsed_at=CURRENT_TIMESTAMP(6) WHERE install_id=? AND parsed_at IS NULL", row.get("install_id"));
            }
        }
    }
}
