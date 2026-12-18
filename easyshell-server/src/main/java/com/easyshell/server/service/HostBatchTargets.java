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

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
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

    List<Assessment> preview(Action action, List<Target> targets, Map<String, Object> values, long actor,
                             String suggested) {
        var facts = new HostBatchFacts(jdbc);
        facts.loadCredentials(targets.stream().map(Target::credentialId).filter(Objects::nonNull).toList());
        facts.loadAgents(actor, targets.stream().map(Target::agentId).filter(Objects::nonNull).toList(), action);
        var generations = new HashMap<String, Long>();
        for (var target : targets) {
            var agent = facts.agents.get(target.agentId());
            if (agent != null && initialReason(action, agent) == null) {
                generations.put(agent.getId(), agent.getGeneration());
            }
        }
        facts.loadEvidence(action, generations, true);
        var configs = action == Action.UPDATE_CONFIG && !generations.isEmpty() ? new HostBatchConfig(json, config) : null;
        return targets.stream().map(target -> {
            if (target.agentId() == null) return credential(action, target, facts.credentials.get(target.credentialId()));
            var agent = facts.agents.get(target.agentId());
            if (agent == null) return missing(target);
            return agent(action, values, agent, agent.getGeneration(), facts, true, suggested, configs);
        }).toList();
    }

    Assessment assess(Action action, Target target, Map<String, Object> values, long actor) {
        // Admission and each dispatch get independent, fresh evidence under the caller's locks.
        var facts = new HostBatchFacts(jdbc);
        if (target.agentId() == null) {
            facts.loadCredentials(List.of(target.credentialId()));
            return credential(action, target, facts.credentials.get(target.credentialId()));
        }
        var generation = acl.activeGeneration(actor, target.agentId());
        var agent = generation.isEmpty() ? null : agents.findById(target.agentId()).orElse(null);
        if (agent == null || !target.agentId().equals(agent.getId())) return missing(target);
        if (initialReason(action, agent) == null) {
            facts.loadEvidence(action, Map.of(agent.getId(), generation.getAsLong()), false);
        }
        return agent(action, values, agent, generation.getAsLong(), facts, false, null, null);
    }

    private Assessment missing(Target target) {
        return assessment(target.key(), null, null, null, BLOCKED, "TARGET_NOT_FOUND", null, null);
    }

    private Assessment credential(Action action, Target target, Map<String, Object> row) {
        if (row == null) return missing(target);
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

    private static String initialReason(Action action, Agent agent) {
        if (action == Action.ARCHIVE) return "TARGET_TYPE_MISMATCH";
        if ("DELETING".equals(agent.getLifecycleState())) return "UNINSTALL_IN_PROGRESS";
        if (action != Action.REMOVE_RECORD && !Agent.hasRegistrationEvidence(agent.getRegisteredAt() != null,
                agent.getLastHeartbeat() != null, agent.getAgentVersion())) return "AGENT_NOT_REGISTERED";
        return null;
    }

    private Assessment agent(Action action, Map<String, Object> values, Agent agent, long generation,
                             HostBatchFacts facts, boolean preview, String suggested, HostBatchConfig configs) {
        String id = agent.getId();
        var evidence = new ArrayList<>();
        String reason = initialReason(action, agent);
        Long credential = null;
        boolean manual = false;
        String currentUrl = null;
        Map<String, Object> currentValues = null;
        if (reason == null) {
            var waiting = facts.waiting.getOrDefault(id, List.of());
            evidence.add(waiting);
            boolean activeJobs = action != Action.UPDATE_CONFIG && (preview ? facts.busy.contains(id) : lifecycle.activeJobs(id) > 0);
            evidence.add(activeJobs);
            if (!waiting.isEmpty()) reason = "LIFECYCLE_SESSION_ACTIVE";
            else if (activeJobs) reason = "ACTIVE_TASKS";

            var installs = facts.installs.getOrDefault(id, List.of());
            evidence.add(installs);
            if (action == Action.REMOVE_RECORD) {
                for (var row : facts.removals.getOrDefault(id, List.of())) {
                    // Preserve the old per-credential result shape, including a missing credential.
                    evidence.add(row.get("id") == null ? List.of() : List.of(row));
                    if (reason == null && row.get("id") != null) reason = reservation(row);
                }
            }
            if (Set.of(Action.REINSTALL, Action.UNINSTALL, Action.MIGRATE_CONNECTION).contains(action)) {
                if (reason == null) {
                    try {
                        credential = preview ? facts.managedCredential(id) : attempts.reinstallCredentialForAgent(id);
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
                var recent = facts.restarts.getOrDefault(id, List.of());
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
                currentValues = preview ? configs.view(facts.overrides.get(id)) : config.hostConfig(id).desired();
            }
            if (action == Action.MIGRATE_CONNECTION) {
                currentUrl = currentUrl(agent, generation);
                String target = (String) values.get("targetUrl");
                if (!preview) suggested = suggestedUrl();
                boolean bound = preview ? "bound".equals(agent.getAuthMode()) : bootstrap.isBoundAgent(id);
                evidence.add(suggested);
                evidence.add(bound);
                if (reason == null || manual) {
                    if (suggested == null) reason = "SERVER_URL_NOT_CONFIGURED";
                    else if (bound && !bootstrap.allowInsecureHttp() && AgentServerUrlService.isPlainHttp(target)) {
                        reason = "BOUND_HTTP_DISABLED";
                    } else if (target.equals(currentUrl)) reason = "CONNECTION_ALREADY_AT_TARGET";
                    else if (!manual && !(preview ? facts.automatic.contains(id) : managed.canMigrateAutomatically(id))) {
                        reason = "MANAGED_SSH_UNAVAILABLE";
                    }
                    manual = "MANUAL_MIGRATE_CONNECTION_REQUIRED".equals(reason);
                }
            }
        }
        return assessment(agent.getHostname(), agent.getIp(), generation, credential,
                reason == null ? EXECUTABLE : manual ? MANUAL : BLOCKED, reason,
                currentUrl, currentValues, evidence);
    }

    List<Map<String, Object>> installations(String agentId) {
        var facts = new HostBatchFacts(jdbc);
        facts.loadInstallations(List.of(agentId));
        return facts.installs.getOrDefault(agentId, List.of());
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

    static boolean truth(Object value) {
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() != 0;
    }
}
