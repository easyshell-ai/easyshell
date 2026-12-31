package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.action.BusinessDrafts;
import com.easyshell.server.ai.service.ChatModelAvailability;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.service.HostAclService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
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
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.digest;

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
    private final BusinessDrafts drafts;
    private final AiOpsCollectorApprovals approvals;
    private final AiOpsNativeMonitors nativeMonitors;

    List<Plan> list(long actor) {
        return store.plans(actor).stream().map(this::view).toList();
    }

    Plan detail(long id) {
        return store.planSummary(id).map(this::view)
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND"));
    }

    List<String> hosts(long id, long viewer) {
        var plan = requirePlan(id, false);
        if (plan.actorId() != viewer) throw new BusinessException(403, "ACCESS_DENIED");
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
                && start.configurationAllowed(plan)
                && store.latestConfiguration(plan.id()).filter(row -> row.sessionId().equals(sessionId)).isPresent();
        return new ConfigurationSession(plan.id(), plan.definition().name(), plan.deleted(), objective,
                configurationState(configurationView(start), current),
                current ? settings(plan) : null);
    }

    private static ApprovalSettings settings(PlanRow plan) {
        return new ApprovalSettings(plan.version(), plan.definition().approvalLevels(), plan.approvalRevision(),
                plan.definition().scriptLevels());
    }

    @Transactional(readOnly = true)
    public IncidentPolicy incidentPolicy(String sessionId, long actor) {
        var review = store.followUpIncident(sessionId, actor).flatMap(store::incident).orElse(null);
        if (review != null) {
            var plan = store.plan(review.planId(), false);
            if (plan.actorId() != actor) throw new BusinessException(404, "AI_OPS_INCIDENT_NOT_FOUND");
            return new IncidentPolicy(sessionId, plan.id(), null,
                    store.incidentSummary(actor, plan.id(), review.id()), plan.deleted());
        }
        var start = store.start(sessionId).filter(s -> s.sessionId().equals(sessionId) && s.actorId() == actor
                && s.incidentId() != null && s.origin().validFor(actor, s.incidentId()))
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_INCIDENT_NOT_FOUND"));
        var incident = store.incident(start.incidentId()).filter(i -> i.actorId() == actor
                && i.planId() == start.planId() && sessionId.equals(i.sessionId()))
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_INCIDENT_NOT_FOUND"));
        var plan = store.plan(start.planId(), false);
        boolean current = plan.actorId() == actor && plan.enabled() && plan.wakeEnabled()
                && plan.version() == start.planVersion() && incident.subscriptionId() == null
                && plan.wakeVersion() == Objects.requireNonNullElse(incident.wakeVersion(), 1L)
                && "FIRING".equals(incident.status()) && start.runId() != null
                && Set.of("RUNNING", "WAITING", "COMPLETED").contains(start.status());
        return new IncidentPolicy(sessionId, plan.id(), current ? settings(plan) : null,
                store.incidentSummary(actor, plan.id(), incident.id()), plan.deleted());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Plan create(long actor, PlanInput input) {
        return create(actor, input, null, null, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Plan create(long actor, PlanInput input, String key, String draftId, Long draftVersion) {
        requireActive(actor);
        if (draftId != null || draftVersion != null) {
            if (draftId == null || !draftId.equals(key) || draftVersion == null || draftVersion < 1) {
                throw invalid("CHAT_DRAFT_INVALID");
            }
            if (input == null || !Boolean.TRUE.equals(input.autoConfigure())) throw invalid("CHAT_AI_SETUP_REQUIRED");
        }
        var normalized = normalize(input, List.of(), List.of(), true, null);
        var approved = levels(input.autoApproveLevels());
        var definition = normalized.withApprovals(approved, scriptLevels(approved, input.incidentScriptLevels(), List.of()));
        String keyDigest = key == null ? null : keyDigest(key);
        String requestDigest = null;
        if (keyDigest != null) {
            requestDigest = digest(store.json(List.of("OPS_PLAN", draftVersion == null ? "PAGE" : draftVersion, definition)));
            Long previous = store.claimPlanSubmission(actor, keyDigest, requestDigest);
            if (previous != null) return view(receipt(actor, keyDigest));
        }
        // A replay reads the existing business result even if its targets or model have since changed.
        validateModel(definition);
        validateTargets(definition, actor, input.networkProbes() != null);
        if (draftId != null) verifyDraftTargets(actor, draftId, draftVersion, definition);
        long id = store.insert("""
                INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled)
                VALUES(?,1,?,?,?)
                """, actor, definition.name(), store.json(definition), definition.enabled());
        if (draftId != null) {
            var generations = targets.generations(definition, actor);
            if ("agent".equals(definition.targetType()) && !generations.keySet().equals(Set.copyOf(definition.targetIds()))) {
                throw invalid("HOST_UNAVAILABLE");
            }
            drafts.accept(actor, "OPS_PLAN", draftId, draftVersion, key, requestDigest, id, generations);
        }
        PlanRow plan = store.plan(id, true);
        var bindings = new MonitorPlanBindings(store, targets);
        bindings.lockSources(id, definition.probeIds());
        bindings.checkLegacySelection(plan);
        syncNetwork(plan, input.networkProbes() != null);
        bindings.fenceLegacy(id);
        Start initial = automaticSetupAllowed(plan) ? queueConfiguration(plan, OpsStartOrigin.automatic(plan)) : null;
        if (keyDigest != null) store.completePlanSubmission(plan, keyDigest, initial);
        if (draftId != null) {
            drafts.recordPlan(actor, draftId, draftVersion, requestDigest, id, plan.version(), definition,
                    initial == null ? null : initial.sessionId());
        }
        return detail(id);
    }

    private void verifyDraftTargets(long actor, String draftId, long version, PlanInput definition) {
        // Different clusters may have identical members today. Bind the selection as well as the
        // generations; accept locks and rechecks this exact draft version before the transaction commits.
        var draft = drafts.get(actor, draftId);
        var fields = draft.fields();
        if (!"OPS_PLAN".equals(draft.type()) || draft.version() != version || draft.staleTargets() || draft.cancelled()
                || draft.businessId() != null || !Objects.equals(fields.targetType(), definition.targetType())
                || !sameSelection(fields.targetIds(), definition.targetIds())
                || !sameSelection(fields.probeIds(), definition.probeIds())
                || !sameSelection(endpoints(fields.networkTargets()), definition.networkTargets())
                || !definition.networkProbes().isEmpty()) {
            throw new BusinessException(409, "CHAT_DRAFT_CHANGED");
        }
    }

    private static boolean sameSelection(List<?> reviewed, List<?> submitted) {
        return reviewed == null ? submitted.isEmpty() : Set.copyOf(reviewed).equals(Set.copyOf(submitted));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PlanSubmission submitted(long actor, String key) {
        requireActive(actor);
        var summary = receipt(actor, keyDigest(key));
        return new PlanSubmission(view(summary), monitoring(summary.plan()));
    }

    private Monitoring monitoring(PlanRow plan) {
        if (!plan.enabled()) return new Monitoring(0, 0);
        if (plan.reconciliationError() != null) return null;
        try {
            var hosts = plan.definition().targetType() == null ? Map.<String, Long>of()
                    : targets.generations(plan.definition(), plan.actorId());
            var host = hosts.isEmpty() ? new Monitoring(0, 0) : AiOpsRuleActivity.monitoring(store, approvals, plan, hosts);
            var selected = plan.definition().probeIds();
            if (host == null || plan.networkTargets().isEmpty() && (selected == null || selected.isEmpty())) return host;
            var network = nativeMonitors.monitoring(plan);
            return network == null ? null : new Monitoring(host.activeRules() + network.activeRules(),
                    host.sampledRules() + network.sampledRules());
        } catch (BusinessException unavailable) {
            if (unavailable.getCode() == 503 || "AI_OPS_TARGET_LIMIT".equals(unavailable.getErrorCode())) return null;
            throw unavailable;
        }
    }

    private static String keyDigest(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{16,128}")) throw invalid("IDEMPOTENCY_KEY_INVALID");
        return digest(key);
    }

    private PlanSummary receipt(long actor, String keyDigest) {
        return store.receipt(actor, keyDigest)
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND"));
    }

    /** Internal lifecycle commands operate on the locked plan, without a client form. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Plan update(long actor, long id, PlanInput input) {
        return updateLocked(lockOwnedPlan(actor, id), input, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Plan update(long actor, long id, PlanInput input, Long planVersion, Long approvalRevision) {
        PlanRow current = lockOwnedPlan(actor, id);
        requireVersion(current, planVersion);
        return updateLocked(current, input, approvalRevision);
    }

    /** Lock the complete selection before any lifecycle effects, in a consistent order across batches. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Plan> setEnabled(long actor, PlanSwitch change) {
        if (change == null || change.enabled() == null) throw invalid("PLANS_INVALID");
        return lockSelection(actor, change.plans()).stream().map(row -> {
            if (row.enabled() == change.enabled()) return detail(row.id());
            var definition = row.definition().withEnabled(change.enabled());
            if (change.enabled()) {
                validateModel(definition);
                validateTargets(definition, actor, false);
            }
            var result = changeScope(row, definition, row.approvalRevision(), false);
            MonitorPlanBindings.audit(store, row, change.enabled() ? "PLAN_ENABLE" : "PLAN_PAUSE",
                    Map.of("version", result.version()));
            return result;
        }).toList();
    }

    List<PlanRow> lockSelection(long actor, List<PlanRevision> selection) {
        if (selection == null || selection.isEmpty() || selection.size() > 50
                || selection.stream().anyMatch(p -> p == null || p.id() <= 0)
                || selection.stream().map(PlanRevision::id).distinct().count() != selection.size()) {
            throw invalid("PLANS_INVALID");
        }
        requireActive(actor);
        return selection.stream().sorted(java.util.Comparator.comparingLong(PlanRevision::id)).map(item -> {
            var row = requirePlan(item.id(), true);
            if (row.actorId() != actor) throw new BusinessException(403, "ACCESS_DENIED");
            requireVersion(row, item.version());
            if (row.wakeVersion() != item.wakeVersion() || row.approvalRevision() != item.approvalRevision()) {
                throw new BusinessException(409, "AI_OPS_PLAN_CHANGED");
            }
            return row;
        }).toList();
    }

    private PlanRow lockOwnedPlan(long actor, long id) {
        requireActive(actor);
        PlanRow current = requirePlan(id, true);
        if (actor != current.actorId()) throw new BusinessException(403, "ACCESS_DENIED");
        return current;
    }

    private static void requireVersion(PlanRow current, Long expected) {
        if (expected == null || current.version() != expected) throw new BusinessException(409, "AI_OPS_PLAN_CHANGED");
    }

    private Plan updateLocked(PlanRow current, PlanInput input, Long approvalRevision) {
        long id = current.id();
        var normalized = normalize(input, current.definition().networkProbes(),
                current.networkTargets(), current.definition().usesAutomaticSetup(), current.definition().reasoningEffort());
        if (input.autoApproveLevels() == null && input.incidentScriptLevels() != null) throw invalid("APPROVAL_LEVELS_INVALID");
        var approved = input.autoApproveLevels() == null ? current.definition().approvalLevels() : levels(input.autoApproveLevels());
        var definition = normalized.withApprovals(approved, input.autoApproveLevels() == null ? current.definition().scriptLevels()
                : scriptLevels(approved, input.incidentScriptLevels(), current.definition().scriptLevels()));
        long revision = input.autoApproveLevels() == null ? current.approvalRevision()
                : nextApprovalRevision(current, approvalRevision);
        validateModel(definition);
        validateTargets(definition, current.actorId(), input.networkProbes() != null);
        if (input.networkProbes() == null && sameMonitoringScope(current, definition)) {
            // A title or notification edit does not supersede the open configuration or its approvals.
            store.jdbc.update("""
                    UPDATE ai_ops_plan SET name=?,definition_json=?,approval_revision=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                    """, definition.name(), store.json(definition), revision, id);
            return detail(id);
        }
        // A scope edit must not transfer a concurrent grant to a target the approver never saw.
        if (input.autoApproveLevels() == null && (approvalRevision != null
                ? approvalRevision != current.approvalRevision() : !approved.isEmpty())) {
            throw new BusinessException(409, "AI_OPS_PLAN_CHANGED");
        }
        return changeScope(current, definition, revision, input.networkProbes() != null);
    }

    private Plan changeScope(PlanRow current, PlanInput definition, long revision, boolean rebind) {
        long id = current.id();
        var bindings = new MonitorPlanBindings(store, targets);
        var sources = bindings.lockSources(id, definition.probeIds());
        store.jdbc.update("""
                UPDATE ai_ops_plan SET version=version+1,name=?,definition_json=?,enabled=?,approval_revision=?,
                    updated_at=CURRENT_TIMESTAMP(6),reconciled_at=NULL,reconciliation_error=NULL WHERE id=?
                """, definition.name(), store.json(definition), definition.enabled(), revision, id);
        invalidateConfigurations(id);
        PlanRow plan = store.plan(id, true);
        bindings.checkLegacySelection(plan);
        if (current.enabled() && !plan.enabled()) bindings.fenceStarts(id, sources);
        bindings.changed(plan);
        reconciler.reconcile(plan);
        syncNetwork(plan, rebind);
        bindings.fenceLegacy(id);
        store.jdbc.update("UPDATE ai_ops_signal_state SET plan_version=? WHERE plan_id=?", plan.version(), id);
        if (!plan.enabled()) retireIncidents(id);
        if (automaticSetupAllowed(plan) && (!current.enabled()
                || !current.definition().usesAutomaticSetup() || !plan.networkTargets().equals(current.networkTargets())
                || store.latestConfiguration(id)
                .filter(s -> "AI_OPS_PLAN_CHANGED".equals(s.error())).isPresent())) {
            queueConfiguration(plan, OpsStartOrigin.automatic(plan));
        }
        return detail(id);
    }

    private void requireActive(long actor) {
        if (!targets.actorActive(actor)) throw new BusinessException(403, "ACCESS_DENIED");
    }

    private static List<String> levels(List<String> input) {
        var result = distinct(input, 3, "APPROVAL_LEVELS_INVALID");
        if (!Set.of("LOW", "MEDIUM", "HIGH").containsAll(result)) throw invalid("APPROVAL_LEVELS_INVALID");
        return result;
    }

    // Legacy clients only consented to collectors and repairs. They can revoke but never extend script access.
    private static List<String> scriptLevels(List<String> approved, List<String> requested, List<String> previous) {
        if (requested == null) return previous.stream().filter(approved::contains).toList();
        var scripts = levels(requested);
        if (!approved.containsAll(scripts)) throw invalid("APPROVAL_LEVELS_INVALID");
        return scripts;
    }

    // Both writers hold the same plan row lock. Missing revisions (including pre-upgrade forms) never grant access.
    private static long nextApprovalRevision(PlanRow current, Long expected) {
        if (expected == null || current.approvalRevision() != expected) throw new BusinessException(409, "AI_OPS_PLAN_CHANGED");
        return Math.incrementExact(current.approvalRevision());
    }

    @Transactional
    public ApprovalSettings setApprovals(long actor, long id, ApprovalSettings input) {
        PlanRow current = lockOwnedPlan(actor, id);
        if (input == null || input.levels() == null) throw invalid("APPROVAL_LEVELS_INVALID");
        requireVersion(current, input.version());
        long revision = nextApprovalRevision(current, input.approvalRevision());
        var approved = levels(input.levels());
        var definition = current.definition().withApprovals(approved,
                scriptLevels(approved, input.incidentScriptLevels(), current.definition().scriptLevels()));
        store.jdbc.update("UPDATE ai_ops_plan SET definition_json=?,approval_revision=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                store.json(definition), revision, id);
        return new ApprovalSettings(current.version(), definition.approvalLevels(), revision, definition.scriptLevels());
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

    @PreAuthorize("@monitorProbeAccess.ownsPlan(authentication.principal, #p0)")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(long id) {
        PlanRow current = requirePlan(id, true);
        requireActive(current.actorId());
        deleteLocked(current, new MonitorPlanImpact(store, targets).lock(current), false, false);
    }

    /** Both the compatibility delete and the confirmed cascade enter with the same locked reference graph. */
    void deleteLocked(PlanRow current, MonitorPlanImpact.Snapshot snapshot, boolean retireRules, boolean retireProbes) {
        long id = current.id();
        var bindings = new MonitorPlanBindings(store, targets);
        if (!current.wakeEnabled() && !retireRules) new MonitorWakeLink(store, targets).unlink(current, null);
        store.jdbc.update("""
                UPDATE ai_ops_plan SET deleted=TRUE,enabled=FALSE,version=version+1,
                    updated_at=CURRENT_TIMESTAMP(6),reconciled_at=NULL WHERE id=?
                """, id);
        invalidateConfigurations(id);
        PlanRow plan = store.plan(id, true);
        bindings.deleted(plan, retireRules ? snapshot.rules() : Set.of());
        bindings.fenceStarts(id, snapshot.sources());
        if (retireRules && !snapshot.hostRules().isEmpty()) retireHostRules(plan);
        reconciler.reconcile(plan);
        bindings.stopManaged(plan, snapshot.managed());
        store.jdbc.update("""
                UPDATE ai_ops_network_probe SET linked=FALSE,link_version=link_version+1
                WHERE plan_id=? AND linked=TRUE
                """, id);
        store.jdbc.update("UPDATE ai_ops_signal_state SET plan_version=? WHERE plan_id=?", plan.version(), id);
        retireIncidents(id);
        MonitorPlanBindings.audit(store, plan, "MONITOR_PLAN_RETIRE", Map.of(
                "token", snapshot.impact().token(), "version", plan.version(), "retireRules", retireRules,
                "retireProbes", retireProbes, "subscriptions", snapshot.impact().subscriptions(),
                "rules", retireRules ? snapshot.rules() : Set.of(), "hostRules", retireRules ? snapshot.hostRules() : Set.of(),
                "probes", retireProbes ? snapshot.probes() : Set.of(), "managedStopped", snapshot.managed(),
                "retainedSharedOrIndependent", snapshot.shared()));
    }

    private void retireHostRules(PlanRow plan) {
        store.jdbc.update("""
                INSERT INTO ai_ops_rule_change(rule_id,version,action,actor_id,reason,definition_json)
                SELECT id,version+1,'DELETE',?,'PLAN_DELETED',definition_json
                FROM ai_ops_rule WHERE plan_id=? AND deleted=FALSE
                """, plan.actorId(), plan.id());
        store.jdbc.update("""
                UPDATE ai_ops_rule SET deleted=TRUE,enabled=FALSE,version=version+1,probe_revision=probe_revision+1
                WHERE plan_id=? AND deleted=FALSE
                """, plan.id());
    }

    @PreAuthorize("@monitorProbeAccess.ownsPlan(authentication.principal, #p0)")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Start run(long id, long actor, Long planVersion) {
        PlanRow plan = lockOwnedPlan(actor, id);
        if (planVersion != null) requireVersion(plan, planVersion);
        if (!plan.enabled()) throw new BusinessException(409, "AI_OPS_PLAN_DISABLED");
        var active = store.latestConfiguration(id)
                .flatMap(s -> store.start(s.sessionId(), true))
                .filter(s -> s.planId() == id && s.actorId() == actor && s.incidentId() == null
                        && s.planVersion() == plan.version())
                .filter(s -> "UNKNOWN".equals(s.status())
                        || CONFIG_IN_PROGRESS.contains(s.status()) && s.configurationAllowed(plan));
        if (active.isPresent()) {
            var start = active.get();
            if (!"RUNNING".equals(start.status()) || !AiOpsSessionWorker.recoverOrphans(store, start.sessionId())) {
                return configurationView(start);
            }
        }
        return queueConfiguration(plan, OpsStartOrigin.manual(actor));
    }

    PlanRow requirePlan(long id, boolean lock) {
        PlanRow plan = store.plan(id, lock);
        if (plan.deleted()) throw new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND");
        return plan;
    }

    private static boolean automaticSetupAllowed(PlanRow plan) {
        return plan.enabled() && plan.wakeEnabled() && plan.definition().usesAutomaticSetup();
    }

    private Start queueConfiguration(PlanRow plan, OpsStartOrigin origin) {
        String session = store.queue(plan, null, newSession(false), origin);
        store.configurationChanged(plan.id());
        // The create response already links to a readable conversation; admission still belongs to the worker.
        chatSessions.reserveConfiguration(session, plan, origin,
                !targets.generations(plan.definition(), plan.actorId()).isEmpty(),
                !store.linkedNetwork(plan, plan.definition().probeIds()).isEmpty());
        return new Start(session, null, "PENDING", null);
    }

    private void invalidateConfigurations(long planId) {
        store.jdbc.update("""
                UPDATE ai_ops_start SET status='CANCELLED',error='AI_OPS_PLAN_CHANGED',claim_token=NULL,lease_until=NULL
                WHERE plan_id=? AND incident_id IS NULL AND status IN ('PENDING','STARTING','RUNNING','WAITING')
                """, planId);
        store.configurationChanged(planId);
    }

    private void retireIncidents(long id) {
        // Lock signal state before incidents, as the observation listener does.
        store.jdbc.queryForList("SELECT probe_id FROM ai_ops_signal_state WHERE plan_id=? ORDER BY probe_id FOR UPDATE",
                Long.class, id);
        store.jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=? AND subscription_id IS NULL AND status='FIRING'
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

    private static PlanInput normalize(PlanInput input, List<NetworkBinding> previousBindings,
                                       List<String> previousEndpoints, boolean previousAutoConfigure, String previousReasoningEffort) {
        if (input == null) throw invalid("PLAN_REQUIRED");
        String name = required(input.name(), 128, "NAME_INVALID");
        String objective = required(input.objective(), 4000, "OBJECTIVE_INVALID");
        String targetType = optional(input.targetType(), 16, "TARGET_TYPE_INVALID");
        List<String> targetIds = distinct(input.targetIds(), AiOpsTargets.MAX_HOSTS, "TARGETS_INVALID").stream()
                .map(id -> required(id, 64, "TARGET_ID_INVALID")).distinct().toList();
        List<Long> probeIds = distinct(input.probeIds(), 50, "PROBES_INVALID");
        List<String> endpoints = input.networkTargets() == null ? previousEndpoints : endpoints(input.networkTargets());
        if (targetType == null && !targetIds.isEmpty()
                || targetType != null && (!Set.of("agent", "cluster").contains(targetType) || targetIds.isEmpty())) {
            throw invalid("TARGETS_INVALID");
        }
        if (targetIds.isEmpty() && probeIds.isEmpty() && endpoints.isEmpty()) throw invalid("TARGET_REQUIRED");
        if ("cluster".equals(targetType)) {
            targetIds = targetIds.stream().map(id -> {
                try {
                    long cluster = Long.parseLong(id);
                    if (cluster <= 0) throw invalid("CLUSTER_NOT_FOUND");
                    return Long.toString(cluster);
                } catch (NumberFormatException error) {
                    throw invalid("CLUSTER_NOT_FOUND");
                }
            }).distinct().toList();
        }
        List<String> channels = distinct(input.notifyChannels(), 20, "NOTIFY_CHANNELS_INVALID").stream()
                .map(channel -> required(channel, 128, "NOTIFY_CHANNELS_INVALID")).distinct().toList();
        boolean autoConfigure = input.autoConfigure() == null ? previousAutoConfigure : input.autoConfigure();
        String effort = input.reasoningEffort() == null ? previousReasoningEffort
                : optional(input.reasoningEffort(), 16, "REASONING_EFFORT_INVALID");
        if (effort != null && !Set.of("low", "medium", "high").contains(effort)) {
            throw invalid("REASONING_EFFORT_INVALID");
        }
        var explicit = input.networkProbes() == null
                ? previousBindings.stream().filter(binding -> probeIds.contains(binding.probeId())).toList()
                : distinct(input.networkProbes(), 50, "NETWORK_BINDING_INVALID");
        if (explicit.stream().map(NetworkBinding::probeId).distinct().count() != explicit.size()) {
            throw invalid("NETWORK_BINDING_INVALID");
        }
        return new PlanInput(name, objective, targetType, targetIds, probeIds, !Boolean.FALSE.equals(input.enabled()),
                Boolean.TRUE.equals(input.notifyCompleted()), channels, optional(input.provider(), 128, "PROVIDER_INVALID"),
                optional(input.model(), 256, "MODEL_INVALID"), explicit, endpoints, autoConfigure, null, effort);
    }

    private static List<String> endpoints(List<String> values) {
        return distinct(values, 50, "NETWORK_TARGETS_INVALID").stream()
                .map(target -> AiOpsNetworkEndpoint.parse(target).value()).distinct().toList();
    }

    private void validateModel(PlanInput definition) {
        String provider = definition.provider();
        String model = definition.model();
        // Inherited defaults are resolved by the worker, never pinned at form submission.
        if (model == null && (provider == null || "default".equals(provider))) return;
        if (!ChatModelAvailability.available(store.jdbc, provider, model, true)) {
            throw invalid("MODEL_UNAVAILABLE");
        }
    }

    private void validateTargets(PlanInput definition, long actor, boolean explicitBindings) {
        if ("cluster".equals(definition.targetType())) {
            var requested = definition.targetIds().stream().map(Long::valueOf).toList();
            var found = clusters.findAllById(requested).stream().map(Cluster::getId).collect(Collectors.toSet());
            if (!found.equals(Set.copyOf(requested))) throw invalid("CLUSTER_NOT_FOUND");
        }
        if ("agent".equals(definition.targetType()) && !acl.requireActiveAgentIds(actor).containsAll(definition.targetIds())) {
            throw invalid("HOST_UNAVAILABLE");
        }
        if (explicitBindings && !definition.networkProbes().isEmpty()) {
            var available = targets.generations(definition, actor);
            if (definition.networkProbes().stream().anyMatch(binding -> binding.probeId() == null
                    || !definition.probeIds().contains(binding.probeId())
                    || binding.agentId() == null || !available.containsKey(binding.agentId()))) {
                throw invalid("NETWORK_BINDING_INVALID");
            }
        }
    }

    private Plan view(PlanSummary summary) {
        PlanRow row = summary.plan();
        Start start = summary.configuration();
        PlanInput d = row.definition();
        if (start != null) start = configurationState(start, summary.configurationCurrent());
        String status = !row.enabled() ? "DISABLED" : start == null ? "READY" : start.status();
        String error = row.reconciliationError() == null && start != null ? start.error() : row.reconciliationError();
        return new Plan(row.id(), row.actorId(), row.version(), d.name(), d.objective(), d.targetType(), d.targetIds(),
                d.probeIds(), row.enabled(), d.notifyCompleted(), d.notifyChannels(), d.provider(), d.model(),
                d.networkProbes(), row.networkTargets(), row.deleted(), start == null ? null : start.sessionId(), status, error, start,
                row.createdAt(), row.updatedAt(), d.usesAutomaticSetup(), d.approvalLevels(), summary.firing(), d.reasoningEffort(),
                row.wakeEnabled(), row.wakeVersion(), row.approvalRevision(), summary.submittedVersion(), d.scriptLevels(),
                summary.latestIncident());
    }

    private static Start configurationState(Start start, boolean current) {
        // A historical chat turn may still be waiting even though setup can no longer resume in its scope.
        if (!current && CONFIG_IN_PROGRESS.contains(start.status())) {
            return new Start(start.sessionId(), start.runId(), "CANCELLED", "AI_OPS_PLAN_CHANGED");
        }
        return start;
    }

    private Start configurationView(StartRow start) {
        if (start.runId() == null) return start.view();
        return store.startView(start.sessionId()).orElseGet(start::view);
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
