package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Scope;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntSupplier;

import static com.easyshell.server.ai.ops.AiOpsModels.Evidence;
import static com.easyshell.server.ai.ops.AiOpsStore.IncidentRow;
import static com.easyshell.server.ai.ops.AiOpsStore.NetworkRow;
import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;

/** Trusted server-owned evidence. Execution admission must still apply its own action and approval checks. */
@Service
@RequiredArgsConstructor
public class AiOpsIncidentContext {
    private static final Set<String> ADMITTED = Set.of("RUNNING", "WAITING", "COMPLETED");
    private final AiOpsStore store;
    private final AiOpsTargets targets;

    public record Context(long incidentId, long planId, long actorId, String agentId, Long generation,
                          boolean active, String sessionId, Evidence trigger, Evidence latest) {}

    public Optional<Context> findBySession(String sessionId) {
        if (sessionId == null || !sessionId.startsWith("ops_incident_")) return Optional.empty();
        return store.start(sessionId).filter(s -> s.incidentId() != null).flatMap(start ->
                store.incident(start.incidentId()).filter(row -> sessionId.equals(row.sessionId())).map(row -> {
                    PlanRow plan = store.plan(row.planId(), false);
                    return new Context(row.id(), row.planId(), row.actorId(), row.agentId(), row.generation(),
                            admitted(start) && current(plan, row, true), sessionId, row.trigger(),
                            store.latest(row).orElse(row.latest()));
                }));
    }

    public boolean permitsChatOperation(String sessionId, Long actor, List<ResourceScope> proofs) {
        if (proofs == null || proofs.size() != 1) return false;
        var proof = proofs.get(0);
        if (proof.resourceType() != ResourceType.HOST || !Objects.equals(proof.userId(), actor)) return false;
        return findBySession(sessionId).filter(incident -> incident.active() && Objects.equals(actor, incident.actorId())
                && Objects.equals(incident.agentId(), proof.resourceId())
                && Objects.equals(incident.generation(), proof.resourceGeneration())).isPresent();
    }

    public Optional<Scope> resolveRepairScope(AiOpsRepairScope.Binding binding, boolean requireFiring) {
        return resolve(binding, requireFiring, false);
    }

    Optional<Scope> resolveRepairScopeAtSend(AiOpsRepairScope.Binding binding) {
        return resolve(binding, true, true);
    }

    private Optional<Scope> resolve(AiOpsRepairScope.Binding binding, boolean requireFiring, boolean sending) {
        if (binding == null || binding.agentId() == null) return Optional.empty();
        var start = store.start(binding.sessionId()).filter(s -> Objects.equals(s.incidentId(), binding.incidentId())
                && s.actorId() == binding.actorId() && s.runId() != null && (!requireFiring || admitted(s))).orElse(null);
        if (start == null) return Optional.empty();
        PlanRow plan = sending ? store.lockPlanForSend(binding.planId()).orElse(null) : store.plan(binding.planId(), false);
        if (plan == null || (sending && (!targets.lockSendTarget(plan.definition(), binding.actorId(), binding.agentId())
                || store.jdbc.queryForList("""
                        SELECT id FROM ai_ops_incident WHERE id=? AND plan_id=? FOR UPDATE SKIP LOCKED
                        """, Long.class, binding.incidentId(), binding.planId()).isEmpty()))) return Optional.empty();
        IncidentRow row = store.incident(binding.incidentId()).filter(i -> i.planId() == binding.planId()
                && i.actorId() == binding.actorId() && i.sessionId().equals(binding.sessionId())
                && binding.agentId().equals(i.agentId()) && Objects.equals(i.generation(), binding.generation()))
                .orElse(null);
        if (row == null) return Optional.empty();
        if (!current(plan, row, requireFiring)) return Optional.empty();
        var versions = new TreeMap<Long, Long>();
        store.jdbc.query("""
                SELECT p.id,p.version,p.kind,p.script_content
                FROM ai_ops_rule_instance i JOIN ai_ops_rule r ON r.id=i.rule_id JOIN monitor_probe p ON p.id=i.probe_id
                WHERE i.plan_id=? AND i.agent_id=? AND i.generation=? AND i.status='ACTIVE' AND r.deleted=FALSE
                    AND r.enabled=TRUE AND r.probe_revision=i.rule_version AND p.enabled=TRUE AND p.retired_at IS NULL
                    AND p.managed=TRUE AND p.target_agent_id=i.agent_id AND p.target_generation=i.generation
                UNION ALL
                SELECT p.id,p.version,p.kind,p.script_content FROM ai_ops_network_probe n JOIN monitor_probe p ON p.id=n.probe_id
                WHERE n.plan_id=? AND n.agent_id=? AND n.generation=? AND n.linked=TRUE AND p.enabled=TRUE
                    AND p.retired_at IS NULL AND p.kind IN ('HTTP','TCP','PING','BANDWIDTH')
                """, rs -> {
            if (!"SHELL".equals(rs.getString(3)) || MonitorReadOnlyProbeScripts.contains(rs.getString(4))) {
                versions.put(rs.getLong(1), rs.getLong(2));
            }
        }, row.planId(), row.agentId(), row.generation(), row.planId(), row.agentId(), row.generation());
        if (!Objects.equals(versions.get(row.probeId()), row.trigger().probeVersion())) return Optional.empty();
        String revision = plan.version() + ":" + row.bindingVersion() + ":" + row.trigger().probeVersion();
        return Optional.of(new Scope(revision, row.startedAt(), row.probeId(), row.trigger().metric(),
                versions, targets.currentClusters(plan.definition(), row.agentId())));
    }

    boolean current(PlanRow plan, IncidentRow row, boolean requireFiring) {
        if (!plan.enabled() || row.actorId() != plan.actorId() || !targets.actorActive(row.actorId())
                || !("FIRING".equals(row.status()) || !requireFiring && "RECOVERED".equals(row.status()))) return false;
        if (row.agentId() != null && !targets.current(plan.definition(), row.actorId(), row.agentId(), row.generation())) {
            return false;
        }
        if (!probeCurrent(row.probeId(), row.trigger().probeVersion())) return false;
        if (row.ruleId() == null) {
            if (!store.permitsNetworkReuse(plan, row.probeId(), row.trigger().probeVersion())) return false;
            return store.network(plan.id(), row.probeId()).filter(link -> link.linked()
                    && link.version() == row.bindingVersion() && Objects.equals(link.agentId(), row.agentId())
                    && Objects.equals(link.generation(), row.generation())).isPresent();
        }
        var rule = store.rule(plan.id(), row.ruleId());
        return rule.enabled() && rule.probeRevision() == row.bindingVersion()
                && store.instance(plan.id(), rule.id(), row.probeId()).filter(instance ->
                "ACTIVE".equals(instance.status()) && instance.ruleVersion() == rule.probeRevision()
                        && Objects.equals(instance.agentId(), row.agentId())
                        && Objects.equals(instance.generation(), row.generation())).isPresent();
    }

    boolean probeCurrent(long probeId, long version) {
        return store.optional("SELECT version FROM monitor_probe WHERE id=? AND enabled=TRUE AND retired_at IS NULL",
                (rs, n) -> rs.getLong(1), probeId).filter(v -> v == version).isPresent();
    }

    boolean eligiblePlan(PlanRow plan) {
        return plan.enabled() && targets.actorActive(plan.actorId());
    }

    boolean currentNetworkLink(PlanRow plan, NetworkRow link) {
        return link.linked() && (link.agentId() == null
                || targets.current(plan.definition(), plan.actorId(), link.agentId(), link.generation()));
    }

    Optional<NetworkRow> networkBinding(PlanRow plan, long probeId, long probeVersion) {
        if (!store.permitsNetworkReuse(plan, probeId, probeVersion)) return Optional.empty();
        return store.network(plan.id(), probeId).filter(link -> currentNetworkLink(plan, link));
    }

    record TriggerCondition(String metric, String comparator, double threshold) {}

    TriggerCondition triggerCondition(String kind, String alertJson, IntSupplier expectedHttpStatus) {
        if (alertJson == null || alertJson.isBlank()) {
            if (kind == null) return null;
            return switch (kind) {
                case "HTTP" -> {
                    int expected = expectedHttpStatus.getAsInt();
                    yield new TriggerCondition("status_code", expected > 0 ? "NE" : "GTE", expected > 0 ? expected : 400);
                }
                case "TCP", "BANDWIDTH" -> new TriggerCondition("success_percent", "LT", 100);
                case "PING" -> new TriggerCondition("packet_loss_percent", "GT", 0);
                default -> null;
            };
        }
        JsonNode alert;
        try {
            alert = store.read(alertJson, JsonNode.class);
        } catch (IllegalStateException invalidLegacyAlert) {
            return null;
        }
        if (alert == null || !alert.path("threshold").isNumber()) return null;
        String metric = alert.path("metric").asText("");
        String comparator = alert.path("comparator").asText("GT").toUpperCase(java.util.Locale.ROOT);
        double threshold = alert.path("threshold").asDouble();
        return Double.isFinite(threshold) && (AiOpsRules.COMPARATORS.contains(comparator) || "NE".equals(comparator))
                ? new TriggerCondition(metric, comparator, threshold) : null;
    }

    int expectedHttpStatus(String config) {
        if (config == null || config.isBlank()) return 0;
        try {
            return store.read(config, JsonNode.class).path("expectedStatus").asInt(0);
        } catch (IllegalStateException invalid) {
            return 0;
        }
    }

    private static boolean admitted(AiOpsStore.StartRow row) {
        return row.runId() != null && ADMITTED.contains(row.status());
    }
}
