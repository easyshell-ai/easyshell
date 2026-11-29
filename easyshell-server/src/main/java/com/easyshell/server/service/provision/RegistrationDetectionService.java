package com.easyshell.server.service.provision;

import com.easyshell.server.ai.service.HostIntelligenceService;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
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
    private final LiteUserAccess users;

    @Transactional
    public void registered(String agentId, String proof) {
        // Older/manual registration has no installation actor and grants no user capability.
        if (proof == null || !proof.matches("[a-f0-9]{64}")) return;
        var rows = jdbc.queryForList("SELECT i.id,i.install_nonce,a.initiated_by FROM host_managed_install i JOIN host_provision_attempt a ON a.id=i.attempt_id JOIN host_credential c ON c.id=i.credential_id WHERE i.agent_id=? AND i.lifecycle IN ('PREPARED','INSTALLED') AND c.target_revision=i.target_revision AND c.archived_at IS NULL FOR UPDATE", agentId);
        if (rows.size() != 1) return;
        var row = rows.get(0);
        if (!MessageDigest.isEqual(proof.getBytes(StandardCharsets.US_ASCII),
                row.get("install_nonce").toString().getBytes(StandardCharsets.US_ASCII))) return;
        String install = row.get("id").toString();
        if (!jdbc.queryForList("SELECT install_id FROM host_registration_detection WHERE install_id=?", install).isEmpty()) return;
        Long actor = ((Number) row.get("initiated_by")).longValue();
        users.requireActive(actor);
        // This method retains the fixed script verifier and the sole TaskService risk gate.
        String task = intelligence.triggerDetection(agentId, actor);
        jdbc.update("INSERT INTO host_registration_detection(install_id,agent_id,actor_id,task_id,created_at) VALUES(?,?,?,?,CURRENT_TIMESTAMP(6))", install, agentId, actor, task);
    }

    @Scheduled(fixedDelay = 5000)
    public void collectCompleted() {
        for (var row : jdbc.queryForList("SELECT d.install_id,d.agent_id,d.actor_id,d.task_id,j.status "
                + "FROM host_registration_detection d JOIN job j ON j.task_id=d.task_id "
                + "WHERE d.parsed_at IS NULL AND j.status>=2 "
                + "GROUP BY d.install_id,d.agent_id,d.actor_id,d.task_id,j.status HAVING COUNT(*)=1")) {
            String task = row.get("task_id").toString();
            try {
                if (Integer.valueOf(2).equals(((Number) row.get("status")).intValue()))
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
