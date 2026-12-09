package com.easyshell.server.service.provision;

import com.easyshell.server.service.InventoryAppearanceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Commits installation evidence with authentication. Only optional inventory work is deferred.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RegistrationPostProcessService {
    private static final String PENDING = "PENDING";
    private static final String PROCESSING = "PROCESSING";
    private static final String DONE = "DONE";
    private static final String FAILED = "FAILED";
    private static final int MAX_ATTEMPTS = 5;
    private static final String PROOF = "[a-f0-9]{64}";

    private final JdbcTemplate jdbc;
    private final RegistrationDetectionService detection;
    @Autowired private InventoryAppearanceService inventoryAppearance;

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(String agentId, long generation, String installationProof, String reconnectProof) {
        if (generation <= 0) return;
        if (reconnectProof != null && reconnectProof.matches(PROOF)) {
            var matches = jdbc.queryForList("SELECT a.id FROM host_provision_attempt a JOIN host_managed_install i "
                    + "ON i.id=a.managed_install_id JOIN host_credential c ON c.id=a.credential_id "
                    + "WHERE i.agent_id=? AND a.operation='REINSTALL' AND a.reconnect_proof_sha256=? "
                    + "AND a.reconnect_generation=? "
                    + "AND i.lifecycle IN ('OPERATING','INSTALLED') AND c.latest_attempt_id=a.id "
                    + "AND c.archived_at IS NULL AND a.target_revision=c.target_revision "
                    + "AND a.deadline_at>CURRENT_TIMESTAMP(6)", agentId,
                    AttemptContext.digest(reconnectProof), generation);
            if (matches.size() == 1) recordAttempt(matches.get(0).get("id").toString(), null);
        }
        if (installationProof == null || !installationProof.matches(PROOF)) return;
        var matches = jdbc.queryForList("SELECT i.id,i.attempt_id FROM host_managed_install i "
                + "JOIN host_credential c ON c.id=i.credential_id JOIN host_provision_attempt a ON a.id=i.attempt_id "
                + "LEFT JOIN agent_bootstrap_session s ON s.id=a.bootstrap_session_id "
                + "WHERE i.agent_id=? AND i.install_nonce=? AND COALESCE(s.generation,1)=? "
                + "AND i.lifecycle IN ('PREPARED','INSTALLED') AND c.archived_at IS NULL "
                + "AND c.target_revision=i.target_revision", agentId, installationProof, generation);
        if (matches.size() != 1) return;
        var match = matches.get(0);
        String install = match.get("id").toString();
        if (recordAttempt(match.get("attempt_id").toString(), install)) {
            if (inventoryAppearance != null) inventoryAppearance.inheritRegisteredHost(agentId, generation, install);
            jdbc.update("INSERT INTO host_registration_post_process"
                            + "(id,agent_id,installation_proof,state,attempts,last_error,created_at,updated_at) "
                            + "VALUES(?,?,?,?,0,NULL,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6)) "
                            + "ON DUPLICATE KEY UPDATE id=id",
                    UUID.randomUUID().toString(), agentId, installationProof, PENDING);
        }
    }

    private boolean recordAttempt(String attempt, String install) {
        // All writers serialize on the attempt first; finalization uses the same order.
        var rows = jdbc.queryForList("SELECT credential_id,status,finished_at FROM host_provision_attempt WHERE id=? FOR UPDATE", attempt);
        if (rows.size() != 1) return false;
        var row = rows.get(0);
        String status = row.get("status").toString();
        if (row.get("finished_at") != null && !List.of("INSTALLED_UNVERIFIED", "INSTALLED_VERIFIED").contains(status)) return false;
        int changed = install == null
                ? jdbc.update("UPDATE host_provision_attempt SET reconnect_verified_at=COALESCE(reconnect_verified_at,"
                        + "CURRENT_TIMESTAMP(6)) WHERE id=?", attempt)
                : jdbc.update("UPDATE host_managed_install SET registration_verified_at=COALESCE(registration_verified_at,"
                        + "CURRENT_TIMESTAMP(6)) WHERE id=? AND lifecycle IN ('PREPARED','INSTALLED')", install);
        if (changed != 1) return false;
        if ("INSTALLED_UNVERIFIED".equals(status)) {
            jdbc.update("UPDATE host_provision_attempt SET status='INSTALLED_VERIFIED',summary='REGISTRATION_VERIFIED',"
                    + "stage_log=CONCAT(stage_log,?),updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                    "\n" + java.time.Instant.now() + " REGISTRATION_VERIFIED", attempt);
            jdbc.update("UPDATE host_credential SET provision_status='INSTALLED_VERIFIED' "
                    + "WHERE id=? AND latest_attempt_id=? AND provision_status='INSTALLED_UNVERIFIED'",
                    row.get("credential_id"), attempt);
        }
        return true;
    }

    @Scheduled(fixedDelay = 5_000)
    public void processPending() {
        try {
            Timestamp stale = Timestamp.valueOf(LocalDateTime.now().minusMinutes(2));
            jdbc.update("UPDATE host_registration_post_process SET state=?,updated_at=CURRENT_TIMESTAMP(6) "
                    + "WHERE state=? AND updated_at < ?", PENDING, PROCESSING, stale);
            Timestamp retry = Timestamp.valueOf(LocalDateTime.now().minusSeconds(30));
            List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id,agent_id,installation_proof FROM host_registration_post_process "
                            + "WHERE attempts<? AND (state=? OR (state=? AND updated_at<?)) "
                            + "AND NOT EXISTS (SELECT 1 FROM host_managed_install i WHERE i.agent_id=host_registration_post_process.agent_id "
                            + "AND i.install_nonce=host_registration_post_process.installation_proof AND i.lifecycle='PREPARED') "
                            + "ORDER BY created_at ASC LIMIT 20",
                    MAX_ATTEMPTS, PENDING, FAILED, retry);
            for (var row : rows) {
                String id = String.valueOf(row.get("id"));
                int claimed = jdbc.update("UPDATE host_registration_post_process SET state=?,"
                                + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND (state=? OR state=?)",
                        PROCESSING, id, PENDING, FAILED);
                if (claimed != 1) continue;
                try {
                    detection.registered(String.valueOf(row.get("agent_id")), String.valueOf(row.get("installation_proof")));
                    jdbc.update("UPDATE host_registration_post_process SET state=?,last_error=NULL,"
                            + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=?", DONE, id);
                } catch (RuntimeException failure) {
                    String error = failure.getClass().getSimpleName();
                    jdbc.update("UPDATE host_registration_post_process SET state=?,attempts=attempts+1,"
                            + "last_error=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?", FAILED, error, id);
                    log.warn("Registration post-process failed for {}: {}", id, error);
                }
            }
        } catch (RuntimeException unavailable) {
            log.debug("Registration post-process sweep unavailable: {}", unavailable.getClass().getSimpleName());
        }
    }
}
