package com.easyshell.server.service;

import com.easyshell.server.model.dto.AgentRuntimeReport;
import com.easyshell.server.model.entity.Agent;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Persists bounded Agent diagnostics. The authenticated generation is stored separately
 * from the self-report and permits configuration receipts to correlate applied hashes.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentRuntimeService {

    private static final int MAX_RUNTIME_JSON_CHARS = 16_384;
    private static final int READ_BATCH = 1_000;
    private static final Identity LEGACY = new Identity("legacy", null);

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
            agent.setRuntimeUpdatedAt(com.easyshell.server.common.time.StorageTime.now());
            agent.setRuntimeGeneration(generation);
        } catch (Exception invalid) {
            log.warn("Ignoring invalid Agent runtime snapshot for {}", agent.getId());
            return;
        }
        String hash = AgentConfigService.verifiedHash(report);
        if (generation != null && hash != null) {
            // Runs with the authenticated identity lock, in the heartbeat transaction.
            // A report that arrived before the configuration write cannot see this reference.
            jdbc.update("UPDATE host_batch_target SET status='COMPLETED',reason=NULL "
                            + "WHERE agent_id=? AND generation=? AND reference_type='CONFIG_HASH' "
                            + "AND reference_id=? AND status IN ('ACCEPTED','AWAITING_ONLINE') "
                            + "AND OCTET_LENGTH(agent_id)=OCTET_LENGTH(?) AND CAST(agent_id AS BINARY(256))=CAST(? AS BINARY(256))",
                    agent.getId(), generation, hash, agent.getId(), agent.getId());
        }
    }

    @Transactional(readOnly = true)
    public void enrich(Agent agent) {
        if (agent == null) return;
        apply(agent, identity(agent.getId()), waitingLifecycleMode(agent.getId()));
    }

    private void apply(Agent agent, Identity identity, String pending) {
        String mode = identity.mode();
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
        var ids = agents.stream().filter(Objects::nonNull).map(Agent::getId)
                .filter(id -> id != null && !id.isBlank()).distinct().toList();
        var identities = new HashMap<String, Identity>();
        var waiting = new HashMap<String, String>();
        var named = new NamedParameterJdbcTemplate(jdbc);
        var now = Timestamp.from(Instant.now());
        for (int start = 0; start < ids.size(); start += READ_BATCH) {
            var batch = ids.subList(start, Math.min(start + READ_BATCH, ids.size()));
            // Older schemas can lack either source independently. Never fall back to per-host reads.
            try {
                named.query("""
                        SELECT i.agent_id,i.generation,
                               EXISTS(SELECT 1 FROM agent_bound_key k WHERE k.agent_id=i.agent_id) AS bound
                        FROM host_identity i WHERE i.agent_id IN (:ids) AND i.active=1 AND i.generation>0
                        """, Map.of("ids", batch), rs -> {
                    identities.put(rs.getString(1), new Identity(rs.getBoolean(3) ? "bound" : "legacy", rs.getLong(2)));
                });
            } catch (RuntimeException unavailable) {
                log.debug("Agent identity metadata unavailable", unavailable);
            }
            try {
                named.query("""
                        SELECT agent_id,mode FROM (
                            SELECT agent_id,mode,ROW_NUMBER() OVER (
                                PARTITION BY agent_id ORDER BY created_at DESC,id DESC) AS rn
                            FROM agent_bootstrap_session
                            WHERE agent_id IN (:ids) AND status='WAITING' AND expires_at>:now
                        ) ranked WHERE rn=1
                        """, Map.of("ids", batch, "now", now), rs -> {
                    waiting.put(rs.getString(1), rs.getString(2));
                });
            } catch (RuntimeException unavailable) {
                log.debug("Agent lifecycle metadata unavailable", unavailable);
            }
        }
        for (Agent agent : agents) {
            if (agent != null) apply(agent, identities.getOrDefault(agent.getId(), LEGACY), waiting.get(agent.getId()));
        }
    }

    private String waitingLifecycleMode(String agentId) {
        try {
            var rows = jdbc.query(
                    "SELECT mode FROM agent_bootstrap_session WHERE agent_id = ? AND status = 'WAITING' "
                            + "AND expires_at > ? ORDER BY created_at DESC,id DESC LIMIT 1",
                    (rs, row) -> rs.getString(1), agentId, Timestamp.from(Instant.now()));
            return rows.size() == 1 ? rows.get(0) : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private Identity identity(String agentId) {
        if (agentId == null || agentId.isBlank()) return LEGACY;
        try {
            var rows = jdbc.query(
                    "SELECT i.generation, "
                            + "EXISTS(SELECT 1 FROM agent_bound_key k WHERE k.agent_id = i.agent_id) AS bound "
                            + "FROM host_identity i WHERE i.agent_id = ? AND i.active = 1 AND i.generation > 0",
                    (rs, row) -> new Identity(rs.getBoolean(2) ? "bound" : "legacy",
                            rs.getLong(1)), agentId);
            return rows.size() == 1 ? rows.get(0) : LEGACY;
        } catch (RuntimeException unavailable) {
            return LEGACY;
        }
    }

    private record Identity(String mode, Long generation) { }
}
