package com.easyshell.server.service;

import com.easyshell.server.model.dto.AgentRuntimeReport;
import com.easyshell.server.model.entity.Agent;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.List;

/**
 * Persists bounded Agent diagnostics. The authenticated generation is stored separately
 * from the self-report and permits configuration receipts to correlate applied hashes.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentRuntimeService {

    private static final int MAX_RUNTIME_JSON_CHARS = 16_384;

    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    @Transactional
    public void record(Agent agent, AgentRuntimeReport report, Long generation) {
        if (agent == null || report == null) return;
        try {
            String serialized = json.writeValueAsString(report);
            if (serialized.length() > MAX_RUNTIME_JSON_CHARS) {
                log.warn("Ignoring oversized Agent runtime snapshot for {}", agent.getId());
                return;
            }
            agent.setRuntimeJson(serialized);
            agent.setRuntimeUpdatedAt(LocalDateTime.now());
            agent.setRuntimeGeneration(generation);
        } catch (Exception invalid) {
            log.warn("Ignoring invalid Agent runtime snapshot for {}", agent.getId());
            return;
        }
        String hash = report.getConfigHash();
        if (generation != null && hash != null && hash.matches("[a-f0-9]{64}")) {
            // Runs with the authenticated identity lock, in the heartbeat transaction.
            // A report that arrived before the configuration write cannot see this reference.
            jdbc.update("UPDATE host_batch_target SET status='COMPLETED',reason=NULL "
                            + "WHERE agent_id=? AND generation=? AND reference_type='CONFIG_HASH' "
                            + "AND reference_id=? AND status IN ('ACCEPTED','AWAITING_ONLINE')",
                    agent.getId(), generation, hash);
        }
    }

    @Transactional(readOnly = true)
    public void enrich(Agent agent) {
        if (agent == null) return;
        Identity identity = identity(agent.getId());
        String mode = identity.mode();
        String pending = waitingLifecycleMode(agent.getId());
        agent.setLifecyclePending(pending != null);
        // A never-registered allocation has no active mode to show yet.
        if (pending != null && !Agent.hasRegistrationEvidence(agent.getRegisteredAt() != null,
                agent.getLastHeartbeat() != null, agent.getAgentVersion())) mode = pending;
        agent.setAuthMode(mode);
        agent.setGeneration(identity.generation());
        if (agent.getRuntimeJson() == null || agent.getRuntimeJson().isBlank()) {
            agent.setRuntime(null);
            return;
        }
        try {
            agent.setRuntime(json.readValue(agent.getRuntimeJson(), AgentRuntimeReport.class));
        } catch (Exception invalid) {
            agent.setRuntime(null);
        }
    }

    public void enrich(List<Agent> agents) {
        for (Agent agent : agents) enrich(agent);
    }

    public String mode(String agentId) {
        return identity(agentId).mode();
    }

    private String waitingLifecycleMode(String agentId) {
        try {
            var rows = jdbc.query(
                    "SELECT mode FROM agent_bootstrap_session WHERE agent_id = ? AND status = 'WAITING' "
                            + "AND expires_at > ? ORDER BY created_at DESC LIMIT 1",
                    (rs, row) -> rs.getString(1), agentId, Timestamp.from(Instant.now()));
            return rows.size() == 1 ? rows.get(0) : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private Identity identity(String agentId) {
        if (agentId == null || agentId.isBlank()) return new Identity("legacy", null);
        try {
            var rows = jdbc.query(
                    "SELECT i.generation, "
                            + "EXISTS(SELECT 1 FROM agent_bound_key k WHERE k.agent_id = i.agent_id) AS bound "
                            + "FROM host_identity i WHERE i.agent_id = ? AND i.active = 1 AND i.generation > 0",
                    (rs, row) -> new Identity(rs.getBoolean(2) ? "bound" : "legacy",
                            rs.getLong(1)), agentId);
            return rows.size() == 1 ? rows.get(0) : new Identity("legacy", null);
        } catch (RuntimeException unavailable) {
            return new Identity("legacy", null);
        }
    }

    private record Identity(String mode, Long generation) { }
}
