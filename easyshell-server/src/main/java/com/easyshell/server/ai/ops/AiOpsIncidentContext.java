package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Scope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Objects;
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
                          boolean active, String sessionId, Evidence trigger, Evidence latest, Long subscriptionId) {
        public Context(long incidentId, long planId, long actorId, String agentId, Long generation,
                       boolean active, String sessionId, Evidence trigger, Evidence latest) {
            this(incidentId, planId, actorId, agentId, generation, active, sessionId, trigger, latest, null);
        }
    }

    public Optional<Context> findBySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return Optional.empty();
        return store.start(sessionId).filter(s -> sessionId.equals(s.sessionId()) && s.incidentId() != null).flatMap(start ->
                store.incident(start.incidentId()).filter(row -> sessionId.equals(row.sessionId())
                        && start.planId() == row.planId() && start.actorId() == row.actorId()).map(row -> {
                    PlanRow plan = store.plan(row.planId(), false);
                    boolean live = current(plan, row, true);
                    return new Context(row.id(), row.planId(), row.actorId(), row.agentId(), row.generation(),
                            admitted(start) && live, sessionId, row.trigger(),
                            live ? store.latest(row).orElse(row.latest()) : row.latest(), row.subscriptionId());
                }));
    }

    /** A detached review has no operations start. Resolve the incident from its own persisted reference. */
    public Long reviewSubscription(AiToolContext context) {
        var ref = context.links().reviewRef();
        if (ref == null || !ref.matches("ops:[1-9][0-9]{0,18}")) throw unavailable();
        return store.optional("""
                SELECT i.subscription_id FROM ai_chat_session s JOIN ai_ops_incident i ON i.id=?
                WHERE s.id=? AND s.user_id=? AND s.archived_at IS NULL AND s.parent_session_id IS NULL
                  AND s.review_incident_ref=? AND s.resource_agent_id IS NULL AND s.workspace_cluster_id IS NULL
                """, (rs, n) -> Optional.ofNullable(rs.getObject(1, Long.class)), Long.parseLong(ref.substring(4)),
                context.sessionId(), context.userId(), ref).orElseThrow(AiOpsIncidentContext::unavailable).orElse(null);
    }

    private static BusinessException unavailable() {
        return new BusinessException(403, "AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }

    public boolean permitsChatOperation(DispatchSource.Selection selection, Long actor) {
        if (actor == null || selection.incident() == null || selection.proofs().size() != 1
                || selection.source().type() != DispatchSource.Type.CHAT_SESSION) return false;
        var proof = selection.proofs().get(0);
        if (proof.resourceType() != ResourceType.HOST || !actor.equals(proof.userId())
                || !Objects.equals(selection.source().sourceIp(), proof.sourceIp())) return false;
        return hostAdmission(selection.source().id(), actor, selection.incident(), proof.resourceId(),
                proof.resourceGeneration(), false);
    }

    /** Called in the job claim while the outer connection fence holds the exact host identity. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean permitsTaskSend(DispatchProvenance frozen, String host, long generation) {
        if (frozen.incident() == null) return false;
        var proof = frozen.hostProofs().get(0);
        if (!host.equals(proof.resourceId()) || generation != proof.resourceGeneration()
                || !hostAdmission(frozen.sessionId(), frozen.actorUserId(), frozen.incident(), host, generation, true)) {
            return false;
        }
        return store.optional("""
                SELECT id,resource_id FROM resource_ai_agent
                WHERE id=? AND resource_type='HOST' AND resource_generation=? AND archived=FALSE
                FOR UPDATE SKIP LOCKED
                """, (rs, n) -> proof.resourceAgentId().equals(rs.getString(1)) && host.equals(rs.getString(2)),
                proof.resourceAgentId(), generation).orElse(false);
    }

    private boolean hostAdmission(String session, long actor, DispatchProvenance.Incident expected,
                                  String host, long generation, boolean sending) {
        var binding = new AiOpsRepairScope.Binding(actor, session, expected.planId(), expected.incidentId(), host, generation);
        return qualify(binding, true, sending).filter(scope -> expected.equals(scope.start().incidentProof())).isPresent();
    }

    public Optional<Scope> resolveRepairScope(AiOpsRepairScope.Binding binding, boolean requireFiring) {
        return resolve(binding, requireFiring, false);
    }

    Optional<Scope> resolveRepairScopeAtSend(AiOpsRepairScope.Binding binding) {
        return resolve(binding, true, true);
    }

    private record Admission(AiOpsStore.StartRow start, PlanRow plan, IncidentRow incident) {}

    private Optional<Admission> qualify(AiOpsRepairScope.Binding binding, boolean requireFiring, boolean sending) {
        if (binding == null || binding.agentId() == null) return Optional.empty();
        var plan = (sending ? store.lockPlanForSend(binding.planId()) : store.findPlan(binding.planId(), false)).orElse(null);
        if (plan == null || plan.actorId() != binding.actorId()) return Optional.empty();
        var start = store.admittedStart(binding.sessionId(), binding.actorId(), sending)
                .filter(s -> Objects.equals(s.incidentId(), binding.incidentId())
                        && s.planId() == binding.planId() && (!requireFiring || admitted(s))).orElse(null);
        if (start == null) return Optional.empty();
        var row = (sending ? store.lockIncidentForSend(binding.incidentId()) : store.incident(binding.incidentId()))
                .filter(i -> i.planId() == binding.planId() && i.actorId() == binding.actorId()
                && binding.sessionId().equals(i.sessionId())
                && binding.agentId().equals(i.agentId()) && Objects.equals(i.generation(), binding.generation()))
                .orElse(null);
        // A metric subscription is never an execution grant, even if a legacy link also exists.
        if (row == null || row.subscriptionId() != null) return Optional.empty();
        if (!current(plan, row, requireFiring, sending)) return Optional.empty();
        return Optional.of(new Admission(start, plan, row));
    }

    private Optional<Scope> resolve(AiOpsRepairScope.Binding binding, boolean requireFiring, boolean sending) {
        var admission = qualify(binding, requireFiring, sending).orElse(null);
        if (admission == null) return Optional.empty();
        var start = admission.start();
        var row = admission.incident();
        var plan = admission.plan();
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
        String revision = repairRevision(plan, row, start);
        return Optional.of(new Scope(start.incidentProof(), revision, row.startedAt(), row.probeId(), row.trigger().metric(),
                versions, targets.currentClusters(plan.definition(), row.agentId())));
    }

    static String repairRevision(PlanRow plan, IncidentRow row, AiOpsStore.StartRow start) {
        return plan.version() + ":" + row.bindingVersion() + ":" + row.trigger().probeVersion()
                + ":" + start.planVersion() + ":" + start.runId();
    }

    boolean current(PlanRow plan, IncidentRow row, boolean requireFiring) {
        return current(plan, row, requireFiring, false);
    }

    private boolean current(PlanRow plan, IncidentRow row, boolean requireFiring, boolean sending) {
        if (!plan.enabled() || plan.id() != row.planId() || row.actorId() != plan.actorId()
                || !("FIRING".equals(row.status()) || !requireFiring && "RECOVERED".equals(row.status()))) return false;
        if (row.subscriptionId() != null) {
            return "FIRING".equals(row.status()) && MonitorDeliveryScope.find(store, row.subscriptionId())
                    .filter(scope -> scope.current(store, targets, plan, row)).isPresent();
        }
        if (!targets.actorActive(row.actorId()) || requireFiring && (!plan.wakeEnabled()
                || plan.wakeVersion() != Objects.requireNonNullElse(row.wakeVersion(), 1L))) return false;
        var created = probeCreated(row.probeId(), row.trigger().probeVersion(), sending);
        if (created == null) return false;
        if (row.agentId() != null) {
            if (!targets.current(plan.definition(), row.actorId(), row.agentId(), row.generation())) return false;
            // A network source can predate its link. Only a managed host collector carries a probe grant.
            var since = row.ruleId() != null && created.isBefore(row.startedAt()) ? created : row.startedAt();
            boolean covered = sending ? targets.lockSendTarget(plan.definition(), row.actorId(), row.agentId(), since)
                    : new AiOpsMembership(store.jdbc, plan.definition()).covers(row.agentId(), since);
            if (!covered) return false;
        }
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

    LocalDateTime probeCreated(long probeId, long version) {
        return probeCreated(probeId, version, false);
    }

    private LocalDateTime probeCreated(long probeId, long version, boolean sending) {
        return store.optional("""
                SELECT created_at FROM monitor_probe
                WHERE id=? AND version=? AND enabled=TRUE AND retired_at IS NULL AND trigger_mode<>'ACTIVE'
                """ + (sending ? " FOR UPDATE SKIP LOCKED" : ""),
                (rs, n) -> AiOpsStore.time(rs, "created_at"), probeId, version).orElse(null);
    }

    boolean canStart(PlanRow plan, IncidentRow row) {
        if (!current(plan, row, true)) return false;
        if (row.subscriptionId() != null) return true;
        return store.optional("""
                SELECT after_run_id FROM ai_ops_signal_state
                WHERE plan_id=? AND plan_version=? AND probe_id=? AND incident_id=? AND binding_version=? AND probe_version=?
                """, (rs, n) -> row.latest().runId() > rs.getLong(1), plan.id(), plan.version(), row.probeId(),
                row.id(), row.bindingVersion(), row.trigger().probeVersion()).orElse(false);
    }

    boolean eligiblePlan(PlanRow plan) {
        return plan.enabled() && plan.wakeEnabled() && targets.actorActive(plan.actorId());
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
