package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.service.HostAclService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static com.easyshell.server.ai.ops.AiOpsStore.*;

@Service
@RequiredArgsConstructor
class AiOpsPlans {
    private static final Set<String> CONFIG_IN_PROGRESS = Set.of("PENDING", "STARTING", "RUNNING", "WAITING");
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final ClusterRepository clusters;
    private final HostAclService acl;
    private final AiOpsRuleReconciler reconciler;
    private final AiOpsChatSessions chatSessions;

    List<Plan> list() {
        Map<Long, Long> firing = new java.util.HashMap<>();
        store.jdbc.query("SELECT plan_id,COUNT(*) FROM ai_ops_incident WHERE status='FIRING' GROUP BY plan_id",
                rs -> { firing.put(rs.getLong(1), rs.getLong(2)); });
        return store.plans().stream().map(plan -> view(plan, firing.getOrDefault(plan.id(), 0L))).toList();
    }

    Plan detail(long id) {
        return view(requirePlan(id, false));
    }

    List<String> hosts(long id, long viewer) {
        var plan = requirePlan(id, false);
        var visible = acl.requireActiveAgentIds(viewer);
        return targets.generations(plan.definition(), plan.actorId()).keySet().stream().filter(visible::contains).toList();
    }

    ConfigurationSession configurationSession(String sessionId, long actor) {
        StartRow start = store.start(sessionId)
                .filter(row -> row.incidentId() == null && row.actorId() == actor)
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_CONFIGURATION_NOT_FOUND"));
        PlanRow plan = store.plan(start.planId(), false);
        String objective = plan.version() == start.planVersion() ? plan.definition().objective() : null;
        boolean current = plan.enabled() && plan.version() == start.planVersion() && plan.actorId() == actor
                && store.latestConfiguration(plan.id()).filter(row -> row.sessionId().equals(sessionId)).isPresent();
        return new ConfigurationSession(plan.id(), plan.definition().name(), plan.deleted(), objective, configurationView(start),
                current ? new ApprovalSettings(plan.version(), plan.definition().approvalLevels()) : null);
    }

    @Transactional
    public Plan create(long actor, PlanInput input) {
        PlanInput definition = normalize(input, actor, actor, List.of(), List.of(), true, null)
                .withApprovals(levels(input.autoApproveLevels()));
        long id = store.insert("""
                INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled)
                VALUES(?,1,?,?,?)
                """, actor, definition.name(), store.json(definition), definition.enabled());
        PlanRow plan = store.plan(id, true);
        syncNetwork(plan, input.networkProbes() != null);
        if (plan.enabled() && definition.usesAutomaticSetup()) queueConfiguration(plan);
        return view(plan);
    }

    @Transactional
    public Plan update(long actor, long id, PlanInput input) {
        PlanRow current = requirePlan(id, true);
        // A different editor must not redirect an owner's automatic decisions to another scope.
        if (actor != current.actorId() && (!current.definition().approvalLevels().isEmpty()
                || input != null && input.autoApproveLevels() != null)) {
            throw new BusinessException(403, "ACCESS_DENIED");
        }
        PlanInput definition = normalize(input, actor, current.actorId(), current.definition().networkProbes(),
                current.networkTargets(), current.definition().usesAutomaticSetup(), current.definition().reasoningEffort())
                .withApprovals(input.autoApproveLevels() == null ? current.definition().approvalLevels()
                        : levels(input.autoApproveLevels()));
        if (input.networkProbes() == null && sameMonitoringScope(current, definition)) {
            // A title or notification edit does not supersede the open configuration or its approvals.
            store.jdbc.update("""
                    UPDATE ai_ops_plan SET name=?,definition_json=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                    """, definition.name(), store.json(definition), id);
            return view(store.plan(id, false));
        }
        store.jdbc.update("""
                UPDATE ai_ops_plan SET version=version+1,name=?,definition_json=?,enabled=?,
                    updated_at=CURRENT_TIMESTAMP(6),reconciled_at=NULL,reconciliation_error=NULL WHERE id=?
                """, definition.name(), store.json(definition), definition.enabled(), id);
        invalidateConfigurations(id);
        PlanRow plan = store.plan(id, true);
        reconciler.reconcile(plan);
        syncNetwork(plan, input.networkProbes() != null);
        store.jdbc.update("UPDATE ai_ops_signal_state SET plan_version=? WHERE plan_id=?", plan.version(), id);
        if (!plan.enabled()) retireIncidents(id);
        if (plan.enabled() && definition.usesAutomaticSetup() && (!current.enabled()
                || !current.definition().usesAutomaticSetup() || !plan.networkTargets().equals(current.networkTargets())
                || store.latestConfiguration(id)
                .filter(s -> "AI_OPS_PLAN_CHANGED".equals(s.error())).isPresent())) {
            queueConfiguration(plan);
        }
        return view(store.plan(id, false));
    }

    private static List<String> levels(List<String> input) {
        var result = distinct(input, 3, "APPROVAL_LEVELS_INVALID");
        if (!Set.of("LOW", "MEDIUM", "HIGH").containsAll(result)) throw invalid("APPROVAL_LEVELS_INVALID");
        return result;
    }

    @Transactional
    public ApprovalSettings setApprovals(long actor, long id, ApprovalSettings input) {
        PlanRow current = requirePlan(id, true);
        if (current.actorId() != actor) throw new BusinessException(403, "ACCESS_DENIED");
        if (input == null || input.levels() == null) throw invalid("APPROVAL_LEVELS_INVALID");
        if (current.version() != input.version()) throw new BusinessException(409, "AI_OPS_PLAN_CHANGED");
        var definition = current.definition().withApprovals(levels(input.levels()));
        store.jdbc.update("UPDATE ai_ops_plan SET definition_json=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                store.json(definition), id);
        return new ApprovalSettings(current.version(), definition.approvalLevels());
    }

    private static boolean sameMonitoringScope(PlanRow current, PlanInput next) {
        PlanInput previous = current.definition();
        return current.enabled() == next.enabled()
                && previous.usesAutomaticSetup() == next.usesAutomaticSetup()
                && Objects.equals(previous.objective(), next.objective())
                && Objects.equals(previous.targetType(), next.targetType())
                && Objects.equals(previous.targetIds(), next.targetIds())
                && Objects.equals(previous.probeIds(), next.probeIds())
                && Objects.equals(current.networkTargets(), next.networkTargets())
                && Objects.equals(previous.networkProbes(), next.networkProbes())
                && Objects.equals(previous.provider(), next.provider())
                && Objects.equals(previous.model(), next.model())
                && Objects.equals(previous.reasoningEffort(), next.reasoningEffort());
    }

    @Transactional
    public void delete(long id) {
        requirePlan(id, true);
        store.jdbc.update("""
                UPDATE ai_ops_plan SET deleted=TRUE,enabled=FALSE,version=version+1,
                    updated_at=CURRENT_TIMESTAMP(6),reconciled_at=NULL WHERE id=?
                """, id);
        invalidateConfigurations(id);
        PlanRow plan = store.plan(id, true);
        reconciler.reconcile(plan);
        store.jdbc.update("UPDATE ai_ops_signal_state SET plan_version=? WHERE plan_id=?", plan.version(), id);
        retireIncidents(id);
    }

    @Transactional
    public Start run(long id) {
        PlanRow plan = requirePlan(id, true);
        if (!plan.enabled()) throw new BusinessException(409, "AI_OPS_PLAN_DISABLED");
        var active = store.latestConfiguration(id).filter(s -> CONFIG_IN_PROGRESS.contains(s.status()));
        return active.map(this::configurationView).orElseGet(() -> queueConfiguration(plan));
    }

    PlanRow requirePlan(long id, boolean lock) {
        PlanRow plan = store.plan(id, lock);
        if (plan.deleted()) throw new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND");
        return plan;
    }

    private Start queueConfiguration(PlanRow plan) {
        String session = newSession(false);
        store.queue(plan.id(), plan.version(), plan.actorId(), null, session);
        // The create response already links to a readable conversation; admission still belongs to the worker.
        chatSessions.ensure(session, plan.actorId(), plan.definition().name(), false);
        return new Start(session, null, "PENDING", null);
    }

    private void invalidateConfigurations(long planId) {
        store.jdbc.update("""
                UPDATE ai_ops_start SET status='CANCELLED',error='AI_OPS_PLAN_CHANGED',claim_token=NULL,lease_until=NULL
                WHERE plan_id=? AND incident_id IS NULL AND status IN ('PENDING','STARTING','RUNNING','WAITING')
                """, planId);
    }

    private void retireIncidents(long id) {
        // Lock signal state before incidents, as the observation listener does.
        store.jdbc.queryForList("SELECT probe_id FROM ai_ops_signal_state WHERE plan_id=? ORDER BY probe_id FOR UPDATE",
                Long.class, id);
        store.jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=? AND status='FIRING'
                """, id);
        store.jdbc.update("""
                UPDATE ai_ops_signal_state SET probe_version=NULL,incident_id=NULL,last_run_id=NULL,
                    last_observed_at=NULL,latest_json=NULL WHERE plan_id=?
                """, id);
    }

    private void syncNetwork(PlanRow plan, boolean rebindRequested) {
        // A user explicitly selecting the same monitor takes over from the AI's endpoint-scoped link.
        for (long id : plan.definition().probeIds()) {
            if (store.jdbc.update("DELETE FROM ai_ops_network_reuse WHERE plan_id=? AND probe_id=?", plan.id(), id) > 0) {
                NetworkRow old = store.network(plan.id(), id).orElseThrow();
                updateNetworkLink(plan, old, false, null, null);
            }
        }
        Map<Long, NetworkRow> existing = store.legacyNetwork(plan.id()).stream()
                .collect(Collectors.toMap(NetworkRow::probeId, Function.identity()));
        Map<Long, String> bindings = plan.definition().networkProbes().stream()
                .collect(Collectors.toMap(NetworkBinding::probeId, NetworkBinding::agentId));
        for (Long probeId : plan.definition().probeIds().stream().sorted().toList()) {
            NetworkRow old = existing.remove(probeId);
            String agent = bindings.get(probeId);
            Long generation = null;
            if (agent != null) {
                generation = rebindRequested || old == null ? acl.activeGeneration(plan.actorId(), agent)
                        .orElseThrow(() -> new BusinessException(409, "AI_OPS_NETWORK_HOST_UNAVAILABLE"))
                        : old.generation();
            }
            if (old == null) {
                store.jdbc.update("""
                        INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked,agent_id,generation)
                        VALUES(?,?,1,TRUE,?,?)
                        """, plan.id(), probeId, agent, generation);
                store.initializeSignal(plan.id(), plan.version(), probeId);
            } else if (!old.linked() || !Objects.equals(agent, old.agentId())
                    || !Objects.equals(generation, old.generation())) {
                updateNetworkLink(plan, old, true, agent, generation);
            }
        }
        existing.values().stream().filter(NetworkRow::linked)
                .sorted(java.util.Comparator.comparingLong(NetworkRow::probeId))
                .forEach(old -> updateNetworkLink(plan, old, false, null, null));
    }

    private void updateNetworkLink(PlanRow plan, NetworkRow old, boolean linked, String agent, Long generation) {
        store.initializeSignal(old.planId(), plan.version(), old.probeId());
        store.jdbc.update("""
                UPDATE ai_ops_network_probe SET link_version=link_version+1,linked=?,agent_id=?,generation=?
                WHERE plan_id=? AND probe_id=?
                """, linked, agent, generation, old.planId(), old.probeId());
        store.retire(old.planId(), old.probeId());
    }

    private PlanInput normalize(PlanInput input, long editingActor, long owner, List<NetworkBinding> previousBindings,
                                List<String> previousEndpoints, boolean previousAutoConfigure, String previousReasoningEffort) {
        if (input == null) throw invalid("PLAN_REQUIRED");
        String name = required(input.name(), 128, "NAME_INVALID");
        String objective = required(input.objective(), 4000, "OBJECTIVE_INVALID");
        String targetType = optional(input.targetType(), 16, "TARGET_TYPE_INVALID");
        List<String> targetIds = distinct(input.targetIds(), AiOpsTargets.MAX_HOSTS, "TARGETS_INVALID").stream()
                .map(id -> required(id, 64, "TARGET_ID_INVALID")).distinct().toList();
        List<Long> probeIds = distinct(input.probeIds(), 50, "PROBES_INVALID");
        List<String> endpoints = input.networkTargets() == null ? previousEndpoints
                : distinct(input.networkTargets(), 50, "NETWORK_TARGETS_INVALID").stream()
                        .map(target -> AiOpsNetworkEndpoint.parse(target).value()).distinct().toList();
        if (targetType == null && !targetIds.isEmpty()
                || targetType != null && (!Set.of("agent", "cluster").contains(targetType) || targetIds.isEmpty())) {
            throw invalid("TARGETS_INVALID");
        }
        if (targetIds.isEmpty() && probeIds.isEmpty() && endpoints.isEmpty()) throw invalid("TARGET_REQUIRED");
        if ("cluster".equals(targetType)) {
            targetIds = targetIds.stream().map(id -> {
                try {
                    long cluster = Long.parseLong(id);
                    if (cluster <= 0 || !clusters.existsById(cluster)) throw invalid("CLUSTER_NOT_FOUND");
                    return Long.toString(cluster);
                } catch (NumberFormatException error) {
                    throw invalid("CLUSTER_NOT_FOUND");
                }
            }).distinct().toList();
        }
        if ("agent".equals(targetType) && !acl.requireActiveAgentIds(editingActor).containsAll(targetIds)) {
            throw invalid("HOST_UNAVAILABLE");
        }
        for (long probe : probeIds) {
            if (store.optional("""
                    SELECT kind FROM monitor_probe WHERE id=? AND managed=FALSE AND retired_at IS NULL
                    """, (rs, n) -> rs.getString(1), probe)
                    .filter(MonitorObservation.NETWORK_KINDS::contains).isEmpty()) throw invalid("NETWORK_PROBE_NOT_FOUND");
        }
        List<String> channels = distinct(input.notifyChannels(), 20, "NOTIFY_CHANNELS_INVALID").stream()
                .map(channel -> required(channel, 128, "NOTIFY_CHANNELS_INVALID")).distinct().toList();
        boolean autoConfigure = input.autoConfigure() == null ? previousAutoConfigure : input.autoConfigure();
        String effort = input.reasoningEffort() == null ? previousReasoningEffort
                : optional(input.reasoningEffort(), 16, "REASONING_EFFORT_INVALID");
        if (effort != null && !Set.of("low", "medium", "high").contains(effort)) {
            throw invalid("REASONING_EFFORT_INVALID");
        }
        var definition = new PlanInput(name, objective, targetType, targetIds, probeIds, !Boolean.FALSE.equals(input.enabled()),
                Boolean.TRUE.equals(input.notifyCompleted()), channels, optional(input.provider(), 128, "PROVIDER_INVALID"),
                optional(input.model(), 256, "MODEL_INVALID"), List.of(), endpoints, autoConfigure, null, effort);
        var explicit = input.networkProbes() == null
                ? previousBindings.stream().filter(binding -> probeIds.contains(binding.probeId())).toList()
                : distinct(input.networkProbes(), 50, "NETWORK_BINDING_INVALID");
        if (explicit.stream().map(NetworkBinding::probeId).distinct().count() != explicit.size()) {
            throw invalid("NETWORK_BINDING_INVALID");
        }
        if (input.networkProbes() != null && !explicit.isEmpty()) {
            var available = targets.generations(definition, owner);
            if (explicit.stream().anyMatch(binding -> !probeIds.contains(binding.probeId())
                    || binding.agentId() == null || !available.containsKey(binding.agentId()))) {
                throw invalid("NETWORK_BINDING_INVALID");
            }
        }
        return new PlanInput(name, objective, targetType, targetIds, probeIds, definition.enabled(),
                definition.notifyCompleted(), channels, definition.provider(), definition.model(), explicit, endpoints,
                autoConfigure, null, effort);
    }

    private Plan view(PlanRow row) {
        return view(row, store.jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_ops_incident WHERE plan_id=? AND status='FIRING'", Long.class, row.id()));
    }

    private Plan view(PlanRow row, long firing) {
        PlanInput d = row.definition();
        Start start = store.latestConfiguration(row.id()).map(this::configurationView).orElse(null);
        String status = !row.enabled() ? "DISABLED" : start == null ? "READY" : start.status();
        String error = row.reconciliationError() == null && start != null ? start.error() : row.reconciliationError();
        return new Plan(row.id(), row.actorId(), row.version(), d.name(), d.objective(), d.targetType(), d.targetIds(),
                d.probeIds(), row.enabled(), d.notifyCompleted(), d.notifyChannels(), d.provider(), d.model(),
                d.networkProbes(), row.networkTargets(), row.deleted(), start == null ? null : start.sessionId(), status, error, start,
                row.createdAt(), row.updatedAt(), d.usesAutomaticSetup(), d.approvalLevels(), firing, d.reasoningEffort());
    }

    private Start configurationView(StartRow start) {
        if (start.runId() == null) return start.view();
        // An approval or answer continues the original turn in a new run. Do not use an unrelated follow-up.
        String run = store.optional("""
                SELECT attempt.run_id FROM ai_chat_run_attempt origin
                JOIN ai_chat_run_attempt attempt ON attempt.turn_id=origin.turn_id AND attempt.session_id=origin.session_id
                WHERE origin.session_id=? AND origin.run_id=? ORDER BY attempt.attempt_no DESC LIMIT 1
                """, (rs, n) -> rs.getString(1), start.sessionId(), start.runId()).orElse(start.runId());
        return new Start(start.sessionId(), run, start.status(), start.error());
    }

    static <T> List<T> distinct(List<T> values, int max, String error) {
        if (values == null) return List.of();
        if (values.size() > max || values.stream().anyMatch(Objects::isNull)) throw invalid(error);
        return List.copyOf(new LinkedHashSet<>(values));
    }

    static String optional(String value, int max, String error) {
        if (value == null || value.isBlank()) return null;
        var trimmed = value.trim();
        if (trimmed.length() > max) throw invalid(error);
        return trimmed;
    }

    static String required(String value, int max, String error) {
        String normalized = optional(value, max, error);
        if (normalized == null) throw invalid(error);
        return normalized;
    }

    static BusinessException invalid(String reason) {
        return new BusinessException(400, "AI_OPS_" + reason);
    }
}
