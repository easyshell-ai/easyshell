package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentRuntimeReport;
import com.easyshell.server.model.dto.HostBatchOperation.Action;
import com.easyshell.server.model.dto.HostBatchOperation.Applicability;
import com.easyshell.server.model.dto.HostBatchOperation.Target;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.easyshell.server.model.dto.HostBatchOperation.Applicability.*;

/** Read-only eligibility and its immutable comparison token, used again at domain admission. */
@Component
@RequiredArgsConstructor
class HostBatchTargets {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AgentRepository agents;
    private final HostAclService acl;
    private final HostActionService actions;
    private final HostLifecycleService lifecycle;
    private final HostProvisionAttempts attempts;
    private final ManagedHostLifecycleService managed;
    private final AgentBootstrapService bootstrap;
    private final AgentServerUrlService urls;
    private final AgentConfigService config;
    private final AgentWebSocketHandler socket;

    record Assessment(String label, String ip, Long generation, Long managedCredential,
                      Applicability applicability, String reason, String currentUrl,
                      Map<String, Object> currentValues, String fingerprint) { }

    Assessment assess(Action action, Target target, Map<String, Object> values, long actor) {
        if (target.agentId() == null) {
            return credential(action, target);
        }
        var generation = acl.activeGeneration(actor, target.agentId());
        var agent = generation.isEmpty() ? null : agents.findById(target.agentId()).orElse(null);
        if (agent == null || !target.agentId().equals(agent.getId())) {
            return assessment(target.key(), null, null, null, BLOCKED, "TARGET_NOT_FOUND", null, null);
        }
        return agent(action, values, agent, generation.getAsLong());
    }

    private Assessment credential(Action action, Target target) {
        var rows = jdbc.queryForList("""
                SELECT c.host_name,c.ip,c.target_revision,(c.archived_at IS NOT NULL) AS archived,
                       c.active_attempt_id,c.lifecycle_session_id,
                       (EXISTS(SELECT 1 FROM host_managed_install i JOIN agent a ON a.id=i.agent_id
                         WHERE i.credential_id=c.id AND i.target_revision=c.target_revision
                         AND i.lifecycle IN ('INSTALLED','PREPARED','OPERATING','UNKNOWN','UNINSTALLED_RESIDUALS'))
                       OR EXISTS(SELECT 1 FROM agent a WHERE a.id=c.agent_id)) AS registered
                FROM host_credential c WHERE c.id=?
                """, target.credentialId());
        if (rows.isEmpty()) {
            return assessment(target.key(), null, null, null, BLOCKED, "TARGET_NOT_FOUND", null, null);
        }
        var row = rows.get(0);
        String reason = switch (action) {
            case ARCHIVE -> truth(row.get("archived")) ? "TARGET_ARCHIVED"
                    : truth(row.get("registered")) ? "REGISTERED_AGENT_REQUIRED"
                    : reservation(row);
            default -> "TARGET_TYPE_MISMATCH";
        };
        String ip = (String) row.get("ip");
        String name = (String) row.get("host_name");
        return assessment(name == null || name.isBlank() ? ip : name, ip, null, null,
                reason == null ? EXECUTABLE : BLOCKED, reason, null, null, row);
    }

    private Assessment agent(Action action, Map<String, Object> values, Agent agent, long generation) {
        String id = agent.getId();
        var evidence = new ArrayList<>();
        String reason = null;
        Long credential = null;
        boolean manual = false;
        String currentUrl = null;
        Map<String, Object> currentValues = null;
        if (action == Action.ARCHIVE) {
            reason = "TARGET_TYPE_MISMATCH";
        } else if ("DELETING".equals(agent.getLifecycleState())) {
            reason = "UNINSTALL_IN_PROGRESS";
        } else if (action != Action.REMOVE_RECORD && !Agent.hasRegistrationEvidence(agent.getRegisteredAt() != null,
                agent.getLastHeartbeat() != null, agent.getAgentVersion())) {
            reason = "AGENT_NOT_REGISTERED";
        } else {
            var waiting = jdbc.queryForList("SELECT id FROM agent_bootstrap_session WHERE agent_id=? "
                            + "AND status='WAITING' AND expires_at>? ORDER BY id", String.class,
                    id, Timestamp.from(Instant.now()));
            evidence.add(waiting);
            long activeJobs = switch (action) {
                case REMOVE_RECORD, UNINSTALL, REINSTALL, RESTART_AGENT, MIGRATE_CONNECTION -> lifecycle.activeJobs(id);
                default -> 0;
            };
            evidence.add(activeJobs > 0);
            if (!waiting.isEmpty()) reason = "LIFECYCLE_SESSION_ACTIVE";
            else if (activeJobs > 0) reason = "ACTIVE_TASKS";

            var installs = installations(id);
            evidence.add(installs);
            if (action == Action.REMOVE_RECORD) {
                for (long credentialId : lifecycle.associatedCredentials(id, true)) {
                    var rows = jdbc.queryForList("SELECT id,target_revision,(archived_at IS NOT NULL) AS archived,"
                            + "active_attempt_id,lifecycle_session_id "
                            + "FROM host_credential WHERE id=?", credentialId);
                    evidence.add(rows);
                    if (reason == null && !rows.isEmpty()) reason = reservation(rows.get(0));
                }
            }
            if (Set.of(Action.REINSTALL, Action.UNINSTALL, Action.MIGRATE_CONNECTION).contains(action)) {
                if (reason == null) {
                    try {
                        credential = attempts.reinstallCredentialForAgent(id);
                        if (credential == null) {
                            manual = true;
                            reason = "MANUAL_" + action.name() + "_REQUIRED";
                        } else if (installs.size() != 1) {
                            reason = "PROVEN_MANAGED_INSTALL_REQUIRED";
                        } else {
                            reason = reservation(installs.get(0));
                        }
                    } catch (BusinessException denied) {
                        reason = reason(denied);
                    }
                }
            }
            if (action == Action.RESTART_AGENT) {
                var recent = jdbc.queryForList("SELECT id,status FROM host_action WHERE agent_id=? AND generation=? "
                        + "AND action='RESTART_AGENT' ORDER BY created_at DESC,id DESC LIMIT 1", id, generation);
                evidence.add(recent);
                if (reason == null && !recent.isEmpty()) {
                    String status = (String) recent.get(0).get("status");
                    if ("UNKNOWN".equals(status)) reason = "RESTART_OUTCOME_UNKNOWN";
                    else if (Set.of("QUEUED", "SENT", "ACCEPTED").contains(status)) reason = "RESTART_IN_PROGRESS";
                }
                if (reason == null) {
                    try {
                        actions.requireAgentRestartAvailable(agent);
                    } catch (BusinessException denied) {
                        reason = reason(denied);
                    }
                }
            }
            if (action == Action.UPDATE_CONFIG) {
                currentValues = config.hostConfig(id).desired();
            }
            if (action == Action.MIGRATE_CONNECTION) {
                currentUrl = currentUrl(agent, generation);
                String target = (String) values.get("targetUrl");
                String suggested = suggestedUrl();
                boolean bound = bootstrap.isBoundAgent(id);
                evidence.add(suggested);
                evidence.add(bound);
                if (reason == null || manual) {
                    if (suggested == null) reason = "SERVER_URL_NOT_CONFIGURED";
                    else if (bound && !bootstrap.allowInsecureHttp() && AgentServerUrlService.isPlainHttp(target)) {
                        reason = "BOUND_HTTP_DISABLED";
                    } else if (target.equals(currentUrl)) reason = "CONNECTION_ALREADY_AT_TARGET";
                    else if (!manual && !managed.canMigrateAutomatically(id)) reason = "MANAGED_SSH_UNAVAILABLE";
                    manual = "MANUAL_MIGRATE_CONNECTION_REQUIRED".equals(reason);
                }
            }
        }
        return assessment(agent.getHostname(), agent.getIp(), generation, credential,
                reason == null ? EXECUTABLE : manual ? MANUAL : BLOCKED, reason,
                currentUrl, currentValues, evidence);
    }

    List<Map<String, Object>> installations(String agentId) {
        return jdbc.queryForList("""
                SELECT i.id,i.credential_id,i.lifecycle,i.revision,i.target_revision AS install_target_revision,
                       i.host_key_sha256 AS install_host_key_sha256, i.arch,
                       c.target_revision,(c.archived_at IS NOT NULL) AS archived,c.active_attempt_id,
                       c.lifecycle_session_id,c.host_key_sha256
                FROM host_managed_install i JOIN host_credential c ON c.id=i.credential_id
                WHERE i.agent_id=? AND (i.lifecycle IN ('INSTALLED','PREPARED','OPERATING','UNKNOWN')
                  OR c.active_attempt_id IS NOT NULL OR c.lifecycle_session_id IS NOT NULL)
                ORDER BY i.id
                """, agentId);
    }

    boolean connected(String agentId) {
        return socket.isAgentConnected(agentId);
    }

    String suggestedUrl() {
        try {
            return urls.resolve().filter(url -> url.length() <= 512).orElse(null);
        } catch (BusinessException invalid) {
            return null;
        }
    }

    static String reason(BusinessException failure) {
        String code = failure.getErrorCode();
        if (code == null && failure.getMessage() != null) code = failure.getMessage().split(":", 2)[0];
        return code != null && code.matches("[A-Z][A-Z0-9_]{2,63}") ? code : "DOMAIN_REJECTED";
    }

    private static String reservation(Map<String, Object> row) {
        if (row.get("active_attempt_id") != null) return "PROVISION_ALREADY_ACTIVE";
        if (row.get("lifecycle_session_id") != null) return "LIFECYCLE_SESSION_ACTIVE";
        return null;
    }

    private String currentUrl(Agent agent, long generation) {
        if (!Objects.equals(agent.getRuntimeGeneration(), generation)
                || agent.getRuntimeUpdatedAt() == null
                || agent.getRuntimeUpdatedAt().isBefore(LocalDateTime.now().minusMinutes(10))
                || agent.getRuntimeJson() == null) return null;
        try {
            var report = json.readValue(agent.getRuntimeJson(), AgentRuntimeReport.class);
            if (report == null) return null;
            String address = AgentServerUrlService.trimUrl(report.getServerUrl());
            if (address.length() > 512) return null;
            AgentServerUrlService.validateOrigin(address);
            return address;
        } catch (JsonProcessingException | BusinessException invalid) {
            return null;
        }
    }

    private Assessment assessment(String label, String ip, Long generation, Long credential,
                                  Applicability applicability, String reason, String url,
                                  Map<String, Object> currentValues, Object... evidence) {
        try {
            String serialized = json.writeValueAsString(Arrays.asList(label, ip, generation, credential, applicability,
                    reason, url, currentValues, Arrays.asList(evidence)));
            String fingerprint = AgentConfigService.hash(Collections.singletonMap("batchTarget", serialized));
            return new Assessment(label, ip, generation, credential, applicability, reason, url, currentValues, fingerprint);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Unable to fingerprint host batch target", invalid);
        }
    }

    private static boolean truth(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() != 0;
    }
}
