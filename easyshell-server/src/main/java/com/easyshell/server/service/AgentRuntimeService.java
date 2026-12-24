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
import java.util.Optional;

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

    /** One Lite inventory snapshot: no ID round trip, managed entities or per-host database reads. */
    public List<Agent> inventory(long actor) {
        return inventory(actor, null);
    }

    public Optional<Agent> detail(long actor, String id) {
        if (id == null || id.isBlank()) return Optional.empty();
        return inventory(actor, id).stream().filter(agent -> id.equals(agent.getId())).findFirst();
    }

    // A saved SSH target represents its own unregistered allocation. This is not a
    // managed binding: standalone installs and registered hosts remain independent.
    private static final String INVENTORY_FILTER = """
            WHERE NOT EXISTS (
                SELECT 1 FROM agent_bootstrap_session s
                JOIN host_credential c ON c.bootstrap_session_id=s.id
                  AND OCTET_LENGTH(c.bootstrap_session_id)=OCTET_LENGTH(s.id)
                  AND CAST(c.bootstrap_session_id AS BINARY(36))=CAST(s.id AS BINARY(36))
                WHERE a.status=0 AND a.registered_at IS NULL AND a.registered_epoch_ms IS NULL
                  AND a.last_heartbeat IS NULL AND a.last_heartbeat_epoch_ms IS NULL
                  AND NULLIF(TRIM(a.agent_version),'') IS NULL
                  AND s.agent_id=a.id AND s.generation=i.generation
                  AND OCTET_LENGTH(s.agent_id)=OCTET_LENGTH(a.id)
                  AND CAST(s.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
                  AND s.mode='bound' AND s.operation='INSTALL' AND s.status='WAITING'
            ) ORDER BY a.id
            """;

    private List<Agent> inventory(long actor, String id) {
        if (actor <= 0) return List.of();
        var now = com.easyshell.server.common.time.StorageTime.now();
        String sql = """
                SELECT a.id,a.hostname,a.ip,a.reported_ip,a.connection_ip,a.ip_source,a.os,a.arch,a.kernel,
                       a.cpu_model,a.cpu_cores,a.mem_total,a.agent_version,a.status,a.last_heartbeat,
                       a.last_heartbeat_epoch_ms,a.registered_at,a.registered_epoch_ms,a.lifecycle_state,
                       a.created_at,a.updated_at,a.runtime_json,a.runtime_updated_at,a.runtime_generation,
                       a.cpu_usage,a.mem_usage,a.disk_usage,a.metric_sample_id,a.metric_generation,
                       a.metric_sampled_at,a.metric_received_at,i.generation,
                       EXISTS(SELECT 1 FROM agent_bound_key k WHERE k.agent_id=i.agent_id
                            AND OCTET_LENGTH(k.agent_id)=OCTET_LENGTH(i.agent_id)
                            AND CAST(k.agent_id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))) AS bound,
                       (SELECT s.mode FROM agent_bootstrap_session s WHERE s.agent_id=a.id
                            AND OCTET_LENGTH(s.agent_id)=OCTET_LENGTH(a.id)
                            AND CAST(s.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
                            AND s.status='WAITING' AND s.expires_at>? ORDER BY s.created_at DESC,s.id DESC LIMIT 1) AS pending
                FROM agent a JOIN host_identity i ON i.agent_id=a.id AND i.active=1 AND i.generation>0
                  AND OCTET_LENGTH(i.agent_id)=OCTET_LENGTH(a.id)
                  AND CAST(i.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
                JOIN sys_user u ON u.id=? AND u.status=1
                """ + (id == null ? INVENTORY_FILTER : " WHERE a.id=?");
        var expiresAfter = Timestamp.from(Instant.now());
        return jdbc.query(sql, (row, index) -> {
            var agent = new Agent();
            agent.setId(row.getString("id"));
            agent.setHostname(row.getString("hostname"));
            agent.setIp(row.getString("ip"));
            agent.setReportedIp(row.getString("reported_ip"));
            agent.setConnectionIp(row.getString("connection_ip"));
            agent.setIpSource(row.getString("ip_source"));
            agent.setOs(row.getString("os"));
            agent.setArch(row.getString("arch"));
            agent.setKernel(row.getString("kernel"));
            agent.setCpuModel(row.getString("cpu_model"));
            agent.setCpuCores(row.getObject("cpu_cores", Integer.class));
            agent.setMemTotal(row.getObject("mem_total", Long.class));
            agent.setAgentVersion(row.getString("agent_version"));
            agent.setStatus(row.getInt("status"));
            agent.setLastHeartbeat(row.getObject("last_heartbeat", LocalDateTime.class));
            agent.setLastHeartbeatEpochMs(row.getObject("last_heartbeat_epoch_ms", Long.class));
            agent.setRegisteredAt(row.getObject("registered_at", LocalDateTime.class));
            agent.setRegisteredEpochMs(row.getObject("registered_epoch_ms", Long.class));
            agent.setLifecycleState(row.getString("lifecycle_state"));
            agent.setCreatedAt(row.getObject("created_at", LocalDateTime.class));
            agent.setUpdatedAt(row.getObject("updated_at", LocalDateTime.class));
            long generation = row.getLong("generation");
            if (row.getLong("runtime_generation") == generation) {
                agent.setRuntimeGeneration(generation);
                agent.setRuntimeJson(row.getString("runtime_json"));
                agent.setRuntimeUpdatedAt(row.getObject("runtime_updated_at", LocalDateTime.class));
            }
            if (CurrentHostMetrics.fresh(row, now)) {
                agent.setCpuUsage(CurrentHostMetrics.percent(row, "cpu_usage"));
                agent.setMemUsage(CurrentHostMetrics.percent(row, "mem_usage"));
                agent.setDiskUsage(CurrentHostMetrics.percent(row, "disk_usage"));
            }
            apply(agent, new Identity(row.getBoolean("bound") ? "bound" : "legacy", generation), row.getString("pending"));
            return agent;
        }, id == null ? new Object[]{expiresAfter, actor} : new Object[]{expiresAfter, actor, id});
    }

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
        enrich(List.of(agent));
    }

    private void apply(Agent agent, Identity identity, String pending) {
        String mode = identity.mode();
        agent.setLifecyclePending(pending != null);
        // A never-registered allocation has no active mode to show yet.
        if (pending != null && !Agent.hasRegistrationEvidence(agent.getRegisteredAt() != null,
                agent.getLastHeartbeat() != null, agent.getAgentVersion())) mode = pending;
        agent.setAuthMode(mode);
        agent.setGeneration(identity.generation());
        if (identity.generation() == null || !identity.generation().equals(agent.getRuntimeGeneration())
                || agent.getRuntimeJson() == null || agent.getRuntimeJson().isBlank()) {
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
                               EXISTS(SELECT 1 FROM agent_bound_key k WHERE k.agent_id=i.agent_id
                                    AND OCTET_LENGTH(k.agent_id)=OCTET_LENGTH(i.agent_id)
                                    AND CAST(k.agent_id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))) AS bound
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
                                PARTITION BY OCTET_LENGTH(agent_id),CAST(agent_id AS BINARY(256))
                                ORDER BY created_at DESC,id DESC) AS rn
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

    private record Identity(String mode, Long generation) { }
}
