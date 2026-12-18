package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.HostBatchOperation.Action;
import com.easyshell.server.model.entity.Agent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Short-lived read projection, bounded by the validated request (at most 100 targets). */
final class HostBatchFacts {
    private final NamedParameterJdbcTemplate jdbc;
    final Map<String, Agent> agents = new HashMap<>();
    final Map<Long, Map<String, Object>> credentials = new HashMap<>();
    final Map<String, List<String>> waiting = new HashMap<>();
    final Set<String> busy = new HashSet<>();
    final Map<String, List<Map<String, Object>>> installs = new HashMap<>();
    final Map<String, List<Map<String, Object>>> removals = new HashMap<>();
    final Map<String, List<Map<String, Object>>> restarts = new HashMap<>();
    final Map<String, String> overrides = new HashMap<>();
    final Set<String> automatic = new HashSet<>();

    HostBatchFacts(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    void loadAgents(long actor, Collection<String> ids, Action action) {
        if (ids.isEmpty() || actor <= 0) return;
        // Mirror the Lite ACL for the preview only. Admission still calls HostAclService for each target.
        jdbc.query("""
                SELECT a.id,a.hostname,a.ip,a.lifecycle_state,a.registered_at,a.last_heartbeat,a.agent_version,
                       CASE WHEN :runtime=1 THEN a.runtime_json END AS runtime_json,
                       a.runtime_updated_at,a.runtime_generation,i.generation,
                       EXISTS(SELECT 1 FROM agent_bound_key k WHERE k.agent_id=a.id) AS bound
                FROM agent a JOIN host_identity i ON i.agent_id=a.id
                WHERE a.id IN (:ids) AND i.active=1 AND i.generation>0
                  AND OCTET_LENGTH(i.agent_id)=OCTET_LENGTH(a.id)
                  AND CAST(i.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
                  AND EXISTS(SELECT 1 FROM sys_user u WHERE u.id=:actor AND u.status=1)
                """, Map.of("ids", ids, "actor", actor, "runtime",
                action == Action.RESTART_AGENT || action == Action.MIGRATE_CONNECTION ? 1 : 0), rs -> {
            var agent = new Agent();
            agent.setId(rs.getString("id"));
            agent.setHostname(rs.getString("hostname"));
            agent.setIp(rs.getString("ip"));
            agent.setLifecycleState(rs.getString("lifecycle_state"));
            agent.setRegisteredAt(rs.getObject("registered_at", LocalDateTime.class));
            agent.setLastHeartbeat(rs.getObject("last_heartbeat", LocalDateTime.class));
            agent.setAgentVersion(rs.getString("agent_version"));
            agent.setRuntimeJson(rs.getString("runtime_json"));
            agent.setRuntimeUpdatedAt(rs.getObject("runtime_updated_at", LocalDateTime.class));
            agent.setRuntimeGeneration(rs.getObject("runtime_generation", Long.class));
            agent.setGeneration(rs.getLong("generation"));
            agent.setAuthMode(rs.getBoolean("bound") ? "bound" : "legacy");
            agents.put(agent.getId(), agent);
        });
    }

    void loadCredentials(List<Long> ids) {
        if (ids.isEmpty()) return;
        var rows = jdbc.queryForList("""
                SELECT c.id,c.host_name,c.ip,c.target_revision,(c.archived_at IS NOT NULL) AS archived,
                       c.active_attempt_id,c.lifecycle_session_id,
                       (EXISTS(SELECT 1 FROM host_managed_install i JOIN agent a ON a.id=i.agent_id
                         WHERE i.credential_id=c.id AND i.target_revision=c.target_revision
                         AND i.lifecycle IN ('INSTALLED','PREPARED','OPERATING','UNKNOWN','UNINSTALLED_RESIDUALS'))
                       OR EXISTS(SELECT 1 FROM agent a WHERE a.id=c.agent_id)) AS registered
                FROM host_credential c WHERE c.id IN (:ids)
                """, Map.of("ids", ids));
        // Routing columns are not part of the persisted fingerprint. Keep JDBC column order and types.
        for (var row : rows) credentials.put(((Number) row.remove("id")).longValue(), row);
    }

    void loadEvidence(Action action, Map<String, Long> generations, boolean preview) {
        if (generations.isEmpty()) return;
        var ids = generations.keySet();
        jdbc.query("""
                SELECT a.id,s.id FROM agent a JOIN agent_bootstrap_session s ON s.agent_id=a.id
                WHERE a.id IN (:ids) AND s.status='WAITING' AND s.expires_at>:now ORDER BY a.id,s.id
                """, Map.of("ids", ids, "now", Timestamp.from(Instant.now())), rs -> {
            waiting.computeIfAbsent(rs.getString(1), ignored -> new ArrayList<>()).add(rs.getString(2));
        });
        if (preview && action != Action.UPDATE_CONFIG) {
            busy.addAll(jdbc.queryForList("""
                    SELECT a.id FROM agent a WHERE a.id IN (:ids)
                      AND EXISTS(SELECT 1 FROM job j WHERE j.agent_id=a.id AND j.status IN (0,1))
                    """,
                    Map.of("ids", ids), String.class));
        }
        loadInstallations(ids);
        if (action == Action.REMOVE_RECORD) loadRemovals(ids);
        if (action == Action.RESTART_AGENT) {
            var pairs = generations.entrySet().stream().map(e -> new Object[]{e.getKey(), e.getValue()}).toList();
            var rows = jdbc.queryForList("""
                    SELECT a.id AS agent_id,r.id,r.status FROM (
                        SELECT agent_id,id,status,ROW_NUMBER() OVER (
                            PARTITION BY agent_id ORDER BY created_at DESC,id DESC) AS rn
                        FROM host_action WHERE (agent_id,generation) IN (:pairs) AND action='RESTART_AGENT'
                    ) r JOIN agent a ON a.id=r.agent_id WHERE r.rn=1
                    """, Map.of("pairs", pairs));
            for (var row : rows) restarts.put((String) row.remove("agent_id"), List.of(row));
        }
        if (preview && action == Action.UPDATE_CONFIG) {
            jdbc.query("SELECT agent_id,config_json FROM agent_config_override WHERE agent_id IN (:ids)",
                    Map.of("ids", ids), rs -> {
                overrides.put(rs.getString(1), rs.getString(2));
            });
        }
        if (preview && action == Action.MIGRATE_CONNECTION) {
            // Only the presence of an SSH credential is needed. Do not load the ciphertext into the preview.
            automatic.addAll(jdbc.queryForList("""
                    SELECT a.id FROM agent a JOIN host_managed_install i ON i.agent_id=a.id
                    JOIN host_credential c ON c.id=i.credential_id
                    WHERE a.id IN (:ids) AND i.lifecycle='INSTALLED' AND c.archived_at IS NULL
                      AND i.target_revision=c.target_revision AND LENGTH(TRIM(i.host_key_sha256))>0
                      AND LENGTH(TRIM(CASE WHEN c.auth_type='key' THEN c.ssh_private_key_encrypted
                                          ELSE c.ssh_password_encrypted END))>0
                    """, Map.of("ids", ids), String.class));
        }
    }

    void loadInstallations(Collection<String> ids) {
        var rows = jdbc.queryForList("""
                SELECT a.id AS agent_id,i.id,i.credential_id,i.lifecycle,i.revision,i.target_revision AS install_target_revision,
                       i.host_key_sha256 AS install_host_key_sha256, i.arch,
                       c.target_revision,(c.archived_at IS NOT NULL) AS archived,c.active_attempt_id,
                       c.lifecycle_session_id,c.host_key_sha256
                FROM agent a JOIN host_managed_install i ON i.agent_id=a.id JOIN host_credential c ON c.id=i.credential_id
                WHERE a.id IN (:ids) AND (i.lifecycle IN ('INSTALLED','PREPARED','OPERATING','UNKNOWN')
                  OR c.active_attempt_id IS NOT NULL OR c.lifecycle_session_id IS NOT NULL)
                ORDER BY i.agent_id,i.id
                """, Map.of("ids", ids));
        for (var row : rows) {
            String agentId = (String) row.remove("agent_id");
            installs.computeIfAbsent(agentId, ignored -> new ArrayList<>()).add(row);
        }
    }

    private void loadRemovals(Collection<String> ids) {
        // Same links and numeric order as HostLifecycleService.associatedCredentials(..., true).
        var rows = jdbc.queryForList("""
                SELECT host.id AS agent_id,c.id,c.target_revision,(c.archived_at IS NOT NULL) AS archived,
                       c.active_attempt_id,c.lifecycle_session_id
                FROM (
                    SELECT agent_id,credential_id FROM host_managed_install WHERE agent_id IN (:ids)
                    UNION SELECT s.agent_id,c.id FROM host_credential c
                        JOIN agent_bootstrap_session s ON s.id=c.bootstrap_session_id WHERE s.agent_id IN (:ids)
                    UNION SELECT s.agent_id,c.id FROM host_credential c
                        JOIN host_provision_attempt a ON a.id=c.active_attempt_id
                        JOIN agent_bootstrap_session s ON s.id=a.bootstrap_session_id WHERE s.agent_id IN (:ids)
                ) links JOIN agent host ON host.id=links.agent_id LEFT JOIN host_credential c ON c.id=links.credential_id
                ORDER BY links.agent_id,links.credential_id
                """, Map.of("ids", ids));
        for (var row : rows) {
            var agentId = (String) row.remove("agent_id");
            removals.computeIfAbsent(agentId, ignored -> new ArrayList<>()).add(row);
        }
    }

    /** Preview counterpart of HostProvisionAttempts.reinstallCredentialForAgent. */
    Long managedCredential(String id) {
        var active = installs.getOrDefault(id, List.of()).stream()
                .filter(row -> Set.of("PREPARED", "INSTALLED", "OPERATING", "UNKNOWN").contains(row.get("lifecycle")))
                .toList();
        if (active.isEmpty()) return null;
        var row = active.get(0);
        if (active.size() != 1 || !"INSTALLED".equals(row.get("lifecycle")) || HostBatchTargets.truth(row.get("archived"))
                || !row.get("install_target_revision").equals(row.get("target_revision"))) {
            throw BusinessException.coded(409, "PROVEN_MANAGED_INSTALL_REQUIRED");
        }
        if (row.get("active_attempt_id") != null) throw BusinessException.coded(409, "PROVISION_ALREADY_ACTIVE");
        return ((Number) row.get("credential_id")).longValue();
    }
}
