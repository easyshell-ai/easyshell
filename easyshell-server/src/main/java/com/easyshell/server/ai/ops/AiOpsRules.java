package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.easyshell.server.ai.ops.AiOpsCollectorApprovals.CollectorAuthorization;
import static com.easyshell.server.ai.ops.AiOpsCollectorApprovals.ProbeGrant;
import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static com.easyshell.server.ai.ops.AiOpsModels.CollectorTrialStatus.*;
import static com.easyshell.server.ai.ops.AiOpsPlans.*;
import static com.easyshell.server.ai.ops.AiOpsStore.*;

@Service
@RequiredArgsConstructor
class AiOpsRules {
    static final Set<String> COMPARATORS = Set.of("GT", "GTE", "LT", "LTE", "EQ");
    private static final int MAX_RULES = 20;
    private static final Set<String> TRIAL_SCOPE_ERRORS = Set.of(
            "PLAN_SCOPE_CHANGED", "PROBE_CHANGED", "TARGET_GENERATION_CHANGED", "JOB_TARGET_CHANGED");
    private final AiOpsStore store;
    private final AiOpsPlans plans;
    private final AiOpsTargets targets;
    private final AiOpsRuleReconciler reconciler;
    private final AiOpsSessionAccess sessions;
    private final ObjectProvider<MonitorProbeService> monitors;
    private final AiOpsCollectorApprovals approvals;
    private final MonitorSourceDecisions sources;

    record Sample(long probeId, long probeVersion, long runId, String status, boolean trusted,
                  LocalDateTime observedAt, String errorCode, JsonNode metrics) {}

    List<Rule> list(long planId, AiToolContext context) {
        var scope = context == null ? null : sessions.require(context, false);
        var plan = scope == null ? plans.requirePlan(planId, false) : scope.plan();
        var rows = store.rules(plan.id()).stream()
                .filter(r -> (scope == null || !r.deleted()) && readable(r, scope)).toList();
        if (rows.isEmpty()) return List.of();
        var hosts = currentHosts(plan, scope);
        var states = store.ruleInstanceStates(plan, null).stream().collect(Collectors.groupingBy(InstanceState::ruleId));
        var changes = store.ruleChanges(rows);
        var scripts = new LinkedHashMap<Long, String>();
        for (var row : rows) {
            if (AiOpsCollectors.custom(row.definition())) scripts.put(row.id(), AiOpsCollectors.script(row.definition()));
        }
        var projection = scripts.isEmpty() ? null : approvals.project(plan, scripts, hosts.keySet(), states);
        var now = LocalDateTime.now();
        return rows.stream().map(r -> view(plan, r, scope, hosts, states.getOrDefault(r.id(), List.of()),
                changes.getOrDefault(r.id(), List.of()), now, projection)).toList();
    }

    Rule detail(long planId, long ruleId, AiToolContext context) {
        var scope = context == null ? null : sessions.require(context, false);
        var plan = scope == null ? plans.requirePlan(planId, false) : scope.plan();
        RuleRow row = store.rule(plan.id(), ruleId);
        if (!readable(row, scope)) throw unavailable();
        return view(plan, row, scope);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Rule create(long planId, long actor, RuleInput input, AiToolContext context) {
        var scope = context == null ? null : sessions.require(context, true);
        PlanRow plan = scope == null ? plans.requirePlan(planId, true) : scope.plan();
        if (actor != plan.actorId() || !targets.actorActive(actor)
                || context != null && (context.userId() != actor || planId != 0 && planId != plan.id())) throw unavailable();
        if (plan.definition().targetType() == null) throw invalid("RULE_HOST_SCOPE_REQUIRED");
        RuleInput normalized = normalize(input, null, scope);
        if (AiOpsCollectors.custom(normalized)) normalized = withEnabled(normalized, false, normalized.reason());
        requireAgent(plan, scope, normalized.agentId());
        validateRelation(plan, null, normalized);
        var rules = store.rules(plan.id(), true).stream().filter(r -> !r.deleted()).toList();
        // A repeated request for a draft must find the original approval, trial and user lock.
        if (!normalized.enabled()) {
            for (var row : rules) {
                if (!row.enabled() && readable(row, scope) && sameMonitoring(row.definition(), normalized)) {
                    return view(plan, row, scope);
                }
            }
        }
        sources.guardRule(plan, scope, normalized);
        if (rules.size() >= MAX_RULES) throw new BusinessException(409, "AI_OPS_RULE_LIMIT");
        if (normalized.enabled() && (scope != null || AiOpsCollectors.custom(normalized))) throw trialRequired();
        long ruleId = store.insert("""
                INSERT INTO ai_ops_rule(plan_id,version,probe_revision,definition_json,enabled,related_rule_id)
                VALUES(?,1,1,?,?,?)
                """, plan.id(), store.json(normalized), normalized.enabled(), normalized.relatedRuleId());
        change(ruleId, 1, "CREATE", actor, context, normalized.reason(), normalized);
        reconciler.reconcile(plan);
        RuleRow created = store.rule(plan.id(), ruleId);
        if (AiOpsCollectors.custom(normalized)) approvals.request(plan, created, actor, context);
        return view(plan, created, scope);
    }

    @Transactional
    public Rule update(long planId, long ruleId, long actor, RuleInput input, AiToolContext context) {
        var scope = context == null ? null : sessions.require(context, true);
        PlanRow plan = scope == null ? plans.requirePlan(planId, true) : scope.plan();
        RuleRow rule = writable(plan, ruleId, scope);
        RuleInput normalized = normalize(input, rule.definition(), scope);
        requireAgent(plan, scope, normalized.agentId());
        boolean review = AiOpsCollectors.custom(normalized) && (!withEnabled(normalized, false, null)
                .equals(withEnabled(rule.definition(), false, null)) || approvals.needsNewRequest(plan, rule));
        if (review) normalized = withEnabled(normalized, false, normalized.reason());
        if (normalized.enabled() && (scope != null || AiOpsCollectors.custom(normalized))) {
            if (!Objects.equals(normalized.agentId(), rule.definition().agentId())
                    || !AiOpsCollectors.sameCollector(normalized, rule.definition())) throw trialRequired();
            if (!rule.enabled()) {
                if (AiOpsCollectors.custom(normalized) && approvals.needsApprovalBeforeTrial(plan, rule)) throw approvalRequired();
                requireTrial(rule, hostsForTrial(plan, scope));
            }
        }
        RuleRow updated = save(plan, rule, actor, context, normalized, rule.locked(), false, "UPDATE", normalized.reason());
        if (review) {
            approvals.request(plan, updated, actor, context);
        } else if (!AiOpsCollectors.custom(normalized) && AiOpsCollectors.custom(rule.definition())) {
            approvals.clear(ruleId);
        }
        return view(plan, updated, scope);
    }

    @Transactional
    public Rule enabled(long planId, long ruleId, long actor, EnableRule input, AiToolContext context) {
        if (input == null || input.enabled() == null) throw invalid("RULE_ENABLED_REQUIRED");
        var scope = context == null ? null : sessions.require(context, true);
        PlanRow plan = scope == null ? plans.requirePlan(planId, true) : scope.plan();
        RuleRow rule = writable(plan, ruleId, scope);
        RuleInput previous = rule.definition();
        if (input.enabled().equals(previous.enabled())) {
            if (!input.enabled() && AiOpsCollectors.custom(previous)) approvals.clear(ruleId);
            return view(plan, rule, scope);
        }
        if (input.enabled() && (scope != null || AiOpsCollectors.custom(previous))) {
            if (AiOpsCollectors.custom(previous) && approvals.needsApprovalBeforeTrial(plan, rule)) throw approvalRequired();
            requireTrial(rule, hostsForTrial(plan, scope));
        }
        String reason = optional(input.reason(), 1024, "RULE_REASON_INVALID");
        if (context != null && reason == null) throw invalid("RULE_REASON_REQUIRED");
        RuleInput definition = withEnabled(previous, input.enabled(), reason);
        if (AiOpsCollectors.custom(previous)) approvals.markCompleted(ruleId);
        var updated = save(plan, rule, actor, context, definition, rule.locked(), false,
                input.enabled() ? "ENABLE" : "DISABLE", reason);
        return view(plan, updated, scope);
    }

    @Transactional
    public void delete(long planId, long ruleId, long actor, String reason, AiToolContext context) {
        var scope = context == null ? null : sessions.require(context, true);
        PlanRow plan = scope == null ? plans.requirePlan(planId, true) : scope.plan();
        RuleRow rule = writable(plan, ruleId, scope);
        reason = context == null ? optional(reason, 1024, "RULE_REASON_INVALID")
                : required(reason, 1024, "RULE_REASON_REQUIRED");
        if (AiOpsCollectors.custom(rule.definition())) approvals.clear(ruleId);
        save(plan, rule, actor, context, rule.definition(), rule.locked(), true, "DELETE", reason);
    }

    @Transactional
    public Rule lock(long planId, long ruleId, long actor, LockRule input) {
        if (input == null || input.locked() == null) throw invalid("RULE_LOCK_REQUIRED");
        PlanRow plan = plans.requirePlan(planId, true);
        RuleRow rule = writable(plan, ruleId, null);
        if (rule.locked() == input.locked()) return view(plan, rule, null);
        return view(plan, save(plan, rule, actor, null, rule.definition(), input.locked(), false,
                input.locked() ? "LOCK" : "UNLOCK", null), null);
    }

    @Transactional
    public Rule rollback(long planId, long ruleId, long actor, RollbackRule input) {
        if (input == null || input.version() == null) throw invalid("RULE_VERSION_REQUIRED");
        PlanRow plan = plans.requirePlan(planId, true);
        RuleRow rule = store.rule(planId, ruleId, true);
        if (rule.deleted() && store.rules(planId, true).stream().filter(r -> !r.deleted()).count() >= MAX_RULES) {
            throw new BusinessException(409, "AI_OPS_RULE_LIMIT");
        }
        Change prior = store.change(ruleId, input.version())
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_RULE_VERSION_NOT_FOUND"));
        if ("DELETE".equals(prior.action())) throw invalid("RULE_VERSION_DELETED");
        requireAgent(plan, null, prior.definition().agentId());
        RuleInput restored = AiOpsCollectors.custom(prior.definition())
                ? withEnabled(prior.definition(), false, prior.definition().reason()) : prior.definition();
        RuleRow rolledBack = save(plan, rule, actor, null, restored, rule.locked(), false,
                "ROLLBACK", optional(input.reason(), 1024, "RULE_REASON_INVALID"));
        if (AiOpsCollectors.custom(restored)) {
            approvals.request(plan, rolledBack, actor, null);
        } else if (AiOpsCollectors.custom(rule.definition())) {
            approvals.clear(ruleId);
        }
        return view(plan, rolledBack, null);
    }

    Trial run(long planId, long ruleId, RunRule input, AiToolContext context) {
        var scope = context == null ? null : sessions.require(context, false);
        if (scope != null && !scope.mayWrite()) throw unavailable();
        long id = scope == null ? planId : scope.plan().id();
        String agent = input == null ? null : input.agentId();
        if (agent == null && scope != null) agent = scope.pinnedHost();
        reconciler.reconcile(id);
        scope = context == null ? null : sessions.require(context, false);
        if (scope != null && !scope.mayWrite()) throw unavailable();
        if (scope != null && store.rule(id, ruleId).locked()) throw new BusinessException(409, "AI_OPS_RULE_USER_LOCKED");
        Instance instance = probeInstance(id, ruleId, agent, scope);
        RuleRow rule = store.rule(id, ruleId);
        if (AiOpsCollectors.custom(rule.definition())) {
            Long version = store.optional("""
                    SELECT p.version FROM monitor_probe p JOIN ai_ops_rule_instance i ON i.probe_id=p.id
                    WHERE p.id=? AND i.rule_version=? AND i.generation=? AND p.retired_at IS NULL
                    """, (rs, row) -> rs.getLong(1), instance.probeId(), instance.ruleVersion(), instance.generation())
                    .orElseThrow(AiOpsRules::unavailable);
            if (approvals.needsApprovalBeforeTrial(plans.requirePlan(id, false), rule)) throw approvalRequired();
            if (context != null && approvals.needsApproval(rule.definition())) {
                monitors.getObject().runApprovedTrial(instance.probeId(), version);
            } else {
                monitors.getObject().runNow(instance.probeId(), version);
            }
        } else {
            monitors.getObject().runNow(instance.probeId());
        }
        return new Trial(instance.probeId(), instance.agentId(), instance.generation(), "QUEUED");
    }

    @Transactional
    public void advanceApprovedCollector(long planId, long ruleId, String approvalTaskId) {
        var plan = plans.requirePlan(planId, true);
        var rule = store.rule(planId, ruleId, true);
        var consent = approvals.consent(ruleId);
        if (!plan.enabled() || rule.deleted() || consent == null || consent.completed()
                || !consent.taskId().equals(approvalTaskId)) return;
        if (rule.enabled() || approvals.approved(consent, rule, plan.actorId()) == null
                || approvals.needsApprovalBeforeTrial(plan, rule)) {
            approvals.markCompleted(ruleId);
            return;
        }
        boolean valid = consent.probes().stream()
                .allMatch(probe -> store.validCollectorTrial(probe.probeId(), rule.definition()));
        if (valid) {
            RuleInput enabled = withEnabled(rule.definition(), true, "Approved collector passed its trial");
            approvals.markCompleted(ruleId);
            save(plan, rule, plan.actorId(), null, enabled, rule.locked(), false, "ENABLE", enabled.reason());
            return;
        }
        for (var probe : consent.probes()) {
            store.optional("""
                    SELECT p.version FROM monitor_probe p WHERE p.id=? AND p.enabled=FALSE AND p.retired_at IS NULL
                    AND NOT EXISTS (SELECT 1 FROM monitor_probe_run r WHERE r.probe_id=p.id AND r.probe_version=p.version)
                    """,
                    (rs, n) -> rs.getLong(1), probe.probeId()).ifPresent(version ->
                    monitors.getObject().runApprovedTrial(probe.probeId(), version));
        }
    }

    Sample sample(long planId, long ruleId, String agentId, AiToolContext context) {
        var scope = context == null ? null : sessions.require(context, false);
        long id = scope == null ? planId : scope.plan().id();
        String agent = agentId == null && scope != null ? scope.pinnedHost() : agentId;
        Instance instance = probeInstance(id, ruleId, agent, scope);
        return sample(instance.probeId());
    }

    Sample sample(long probeId) {
        return store.optional("""
                SELECT p.version,r.id,r.status,r.finished_at,r.error_code,r.result_json,r.trusted
                FROM monitor_probe p JOIN monitor_probe_run r ON r.probe_id=p.id AND r.probe_version=p.version
                WHERE p.id=? AND p.retired_at IS NULL ORDER BY r.id DESC LIMIT 1
                """, (rs, n) -> new Sample(probeId, rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getBoolean(7),
                time(rs, "finished_at"), rs.getString(5), store.read(rs.getString(6), JsonNode.class)), probeId).orElse(null);
    }

    private Instance probeInstance(long planId, long ruleId, String requested, AiOpsSessionAccess.Scope scope) {
        RuleRow rule = store.rule(planId, ruleId);
        PlanRow plan = plans.requirePlan(planId, false);
        if (!plan.enabled() || rule.deleted() || !readable(rule, scope)) throw unavailable();
        Map<String, Long> hosts = scope == null ? targets.generations(plan.definition(), plan.actorId()) : scope.hosts();
        var instances = store.instances(ruleId).stream()
                .filter(i -> hosts.containsKey(i.agentId()) && Objects.equals(hosts.get(i.agentId()), i.generation()))
                .filter(i -> (requested == null || requested.equals(i.agentId())) && !"RETIRED".equals(i.status())
                        && i.ruleVersion() == rule.probeRevision()).toList();
        if (instances.size() != 1) throw invalid("RULE_AGENT_REQUIRED_OR_UNAVAILABLE");
        var instance = instances.get(0);
        if (!store.optional("""
                SELECT target_agent_id FROM monitor_probe WHERE id=? AND created_by=? AND managed=TRUE
                    AND kind='SHELL' AND target_generation=? AND retired_at IS NULL
                """, (rs, n) -> instance.agentId().equals(rs.getString(1)), instance.probeId(),
                plan.actorId(), instance.generation()).orElse(false)) throw unavailable();
        return instance;
    }

    private Map<String, Long> hostsForTrial(PlanRow plan, AiOpsSessionAccess.Scope scope) {
        return scope == null ? targets.generations(plan.definition(), plan.actorId()) : scope.hosts();
    }

    private static RuleInput withEnabled(RuleInput rule, boolean enabled, String reason) {
        return new RuleInput(rule.name(), rule.collector(), rule.comparator(), rule.threshold(), rule.intervalSeconds(),
                rule.timeoutSeconds(), enabled, reason, rule.agentId(), rule.relatedRuleId(), rule.scriptContent(), rule.metricUnit());
    }

    private void requireTrial(RuleRow rule, Map<String, Long> hosts) {
        var paused = store.instances(rule.id()).stream()
                .filter(instance -> "PAUSED".equals(instance.status()) && instance.ruleVersion() == rule.probeRevision()
                        && Objects.equals(hosts.get(instance.agentId()), instance.generation())).toList();
        boolean successful;
        if (AiOpsCollectors.custom(rule.definition())) {
            long required = rule.definition().agentId() == null ? hosts.size() : 1;
            successful = required > 0 && paused.size() == required
                    && paused.stream().allMatch(instance -> store.validCollectorTrial(instance.probeId(), rule.definition()));
        } else {
            successful = paused.stream().anyMatch(instance -> store.validCollectorTrial(instance.probeId(), rule.definition()));
        }
        if (!successful) throw trialRequired();
    }

    private RuleRow save(PlanRow plan, RuleRow rule, long actor, AiToolContext context, RuleInput definition,
                         boolean locked, boolean deleted, String action, String reason) {
        validateRelation(plan, rule, definition);
        long revision = rule.probeRevision();
        boolean reconcile = deleted != rule.deleted() || !sameMonitoring(rule.definition(), definition);
        if (reconcile) revision++;
        store.jdbc.update("""
                UPDATE ai_ops_rule SET version=version+1,probe_revision=?,definition_json=?,enabled=?,locked=?,deleted=?,
                    related_rule_id=?
                WHERE id=?
                """, revision, store.json(definition), !deleted && definition.enabled(), locked, deleted,
                definition.relatedRuleId(), rule.id());
        change(rule.id(), rule.version() + 1, action, actor, context, reason, definition);
        if (reconcile) reconciler.reconcile(plan);
        return store.rule(plan.id(), rule.id());
    }

    private void change(long ruleId, long version, String action, long actor, AiToolContext context, String reason,
                        RuleInput definition) {
        store.jdbc.update("""
                INSERT INTO ai_ops_rule_change(rule_id,version,action,actor_id,source_session_id,reason,definition_json)
                VALUES(?,?,?,?,?,?,?)
                """, ruleId, version, action, actor, context == null ? null : context.sessionId(), reason,
                store.json(definition));
    }

    private RuleRow writable(PlanRow plan, long ruleId, AiOpsSessionAccess.Scope scope) {
        RuleRow rule = store.rule(plan.id(), ruleId, true);
        if (rule.deleted()) throw new BusinessException(404, "AI_OPS_RULE_NOT_FOUND");
        if (scope != null) {
            if (rule.locked()) throw new BusinessException(409, "AI_OPS_RULE_USER_LOCKED");
            if (!scope.configuration() && !Objects.equals(scope.pinnedHost(), rule.definition().agentId())) {
                throw unavailable();
            }
        }
        return rule;
    }

    private static boolean readable(RuleRow rule, AiOpsSessionAccess.Scope scope) {
        if (scope == null || scope.configuration() && !scope.bounded()) return true;
        if (scope.hosts().isEmpty()) return false;
        return rule.definition().agentId() == null || scope.hosts().containsKey(rule.definition().agentId());
    }

    private void requireAgent(PlanRow plan, AiOpsSessionAccess.Scope scope, String agent) {
        if (agent != null) {
            var allowed = scope == null ? targets.generations(plan.definition(), plan.actorId()) : scope.hosts();
            if (!allowed.containsKey(agent)) throw invalid("RULE_AGENT_UNAVAILABLE");
        }
    }

    private void validateRelation(PlanRow plan, RuleRow existing, RuleInput definition) {
        Long rootId = definition.relatedRuleId();
        Long before = existing == null ? null : existing.definition().relatedRuleId();
        // Custom wakeup readings cannot determine the recovery of another investigation.
        if (AiOpsCollectors.custom(definition) && (rootId != null || existing != null && store.optional("""
                SELECT id FROM ai_ops_rule WHERE plan_id=? AND related_rule_id=? AND deleted=FALSE LIMIT 1 FOR UPDATE
                """, (rs, n) -> rs.getLong(1), plan.id(), existing.id()).isPresent())) throw invalid("RELATED_RULE_INVALID");
        if (rootId != null && (existing == null || !Objects.equals(rootId, before)
                || !Objects.equals(definition.agentId(), existing.definition().agentId()))) {
            RuleRow root = store.rule(plan.id(), rootId, true);
            if (root.deleted() || AiOpsCollectors.custom(root.definition())
                    || root.definition().relatedRuleId() != null || existing != null && root.id() == existing.id()
                    || root.definition().agentId() != null && !root.definition().agentId().equals(definition.agentId())) {
                throw invalid("RELATED_RULE_INVALID");
            }
        }
        if (existing == null || Objects.equals(before, rootId)) return;
        if (rootId != null && store.optional("""
                SELECT id FROM ai_ops_rule WHERE plan_id=? AND related_rule_id=? AND deleted=FALSE LIMIT 1 FOR UPDATE
                """, (rs, n) -> rs.getLong(1), plan.id(), existing.id()).isPresent()) {
            throw invalid("RELATED_RULE_INVALID");
        }
        // Serialize reparenting with any in-flight sample for this rule. A previously opened
        // independent incident cannot be merged retroactively with another open session.
        store.jdbc.queryForList("""
                SELECT p.id FROM monitor_probe p JOIN ai_ops_rule_instance i ON i.probe_id=p.id
                WHERE i.plan_id=? AND i.rule_id=? ORDER BY p.id FOR UPDATE
                """, Long.class, plan.id(), existing.id());
        if (store.optional("""
                SELECT i.id FROM ai_ops_incident i WHERE i.plan_id=? AND i.status='FIRING' AND (
                    i.rule_id=?
                    OR EXISTS (SELECT 1 FROM ai_ops_fault_signal s WHERE s.incident_id=i.id AND s.rule_id=?)
                    OR EXISTS (SELECT 1 FROM ai_ops_fault_group g WHERE g.plan_id=i.plan_id
                        AND g.incident_id=i.id AND g.root_rule_id=?))
                LIMIT 1 FOR UPDATE
                """, (rs, n) -> rs.getLong(1), plan.id(), existing.id(), existing.id(), existing.id()).isPresent()) {
            throw new BusinessException(409, "AI_OPS_RELATED_RULE_ACTIVE");
        }
    }

    private Map<String, Long> currentHosts(PlanRow plan, AiOpsSessionAccess.Scope scope) {
        if (!plan.enabled() || plan.definition().targetType() == null) return Map.of();
        if (scope != null && scope.configuration() && !scope.bounded()) return scope.hosts();
        try {
            return targets.generations(plan.definition(), plan.actorId());
        } catch (BusinessException limit) {
            // The reconciler cannot maintain a plan beyond this limit.
            if (!"AI_OPS_TARGET_LIMIT".equals(limit.getErrorCode())) throw limit;
            return Map.of();
        }
    }

    private Rule view(PlanRow plan, RuleRow row, AiOpsSessionAccess.Scope scope) {
        return view(plan, row, scope, currentHosts(plan, scope), store.ruleInstanceStates(plan, row.id()),
                store.changes(row.id()), LocalDateTime.now(), null);
    }

    private Rule view(PlanRow plan, RuleRow row, AiOpsSessionAccess.Scope scope, Map<String, Long> hosts,
                      List<InstanceState> states, List<Change> history, LocalDateTime now,
                      AiOpsCollectorApprovals.ListProjection projection) {
        RuleInput d = row.definition();
        var instances = states.stream().map(InstanceState::instance)
                .filter(i -> scope == null || scope.hosts().containsKey(i.agentId())).toList();
        var changes = history.stream().filter(change -> scope == null
                || scope.configuration() && !scope.bounded() || change.definition().agentId() == null
                || scope.hosts().containsKey(change.definition().agentId())).toList();
        String script = projection != null && AiOpsCollectors.custom(d)
                ? projection.scripts().get(row.id()) : AiOpsCollectors.script(d);
        var current = states.stream().filter(state -> currentInstance(row, state, hosts, script)).toList();
        int expected = d.agentId() == null ? hosts.size() : hosts.containsKey(d.agentId()) ? 1 : 0;
        boolean completeScope = expected > 0 && current.size() == expected;
        CollectorAuthorization authorization;
        if (AiOpsCollectors.custom(d)) {
            var grants = current.stream().map(InstanceState::instance).sorted(Comparator.comparing(Instance::agentId))
                    .map(i -> new ProbeGrant(i.probeId(), i.agentId(), i.generation())).toList();
            authorization = approvals.currentAuthorization(plan, row, script, grants, completeScope, now, projection);
        } else {
            authorization = CollectorAuthorization.notRequired();
        }
        var visible = current.stream()
                .filter(state -> scope == null || scope.hosts().containsKey(state.instance().agentId())).toList();
        long active = plan.enabled() && row.enabled() ? visible.stream().filter(InstanceState::probeEnabled)
                .filter(state -> authorization.permitsInstance(state.instance())).count() : 0;
        var trial = trialProjection(plan, row, visible, authorization, completeScope && visible.size() == expected, now);
        return new Rule(row.id(), row.planId(), row.version(), d.name(), d.collector(),
                AiOpsCollectors.unit(d), d.comparator(), d.threshold(),
                d.intervalSeconds(), d.timeoutSeconds(), row.enabled(), row.locked(), row.deleted(), d.agentId(),
                d.relatedRuleId(), changes, instances, d.scriptContent(),
                authorization.status(), trial, active);
    }

    private boolean currentInstance(RuleRow rule, InstanceState state, Map<String, Long> hosts, String script) {
        var instance = state.instance();
        return !rule.deleted() && state.probeVersion() != null && instance.ruleVersion() == rule.probeRevision()
                && Objects.equals(hosts.get(instance.agentId()), instance.generation())
                && (rule.definition().agentId() == null || rule.definition().agentId().equals(instance.agentId()))
                && Objects.equals(script, state.script())
                && (state.probeEnabled() ? "ACTIVE" : "PAUSED").equals(instance.status());
    }

    private CollectorTrial trialProjection(PlanRow plan, RuleRow row, List<InstanceState> visible,
                                          CollectorAuthorization authorization,
                                          boolean completeScope, LocalDateTime now) {
        if (row.deleted()) return null;
        if (!authorization.permitsTrial()) return authorization.blocked();
        if (!plan.enabled()) return null;
        var paused = visible.stream().filter(state -> !state.probeEnabled()).toList();
        // Once enabled, the probe version changes and regular readings no longer describe the draft trial.
        if (paused.isEmpty() && row.enabled() && !visible.isEmpty()) return null;
        boolean custom = AiOpsCollectors.custom(row.definition());
        if (paused.isEmpty() || custom && (!completeScope || paused.size() != visible.size())) {
            return new CollectorTrial(UNKNOWN, null);
        }
        var results = paused.stream().map(state -> sampleResult(state.sample(), row.definition(), authorization, now)).toList();
        if (!custom && results.stream().anyMatch(result -> result.status() == PASSED)) {
            return new CollectorTrial(PASSED, null);
        }
        // Keep an unknown receipt visible even when a different host has a definite failure.
        for (var status : List.of(SCOPE_CHANGED, UNKNOWN, FAILED, RUNNING, PENDING)) {
            var result = results.stream().filter(item -> item.status() == status).findFirst();
            if (result.isPresent()) return result.get();
        }
        return new CollectorTrial(PASSED, null);
    }

    private CollectorTrial sampleResult(TrialSample sample, RuleInput definition,
                                        CollectorAuthorization authorization,
                                        LocalDateTime now) {
        if (sample == null) return new CollectorTrial(authorization.completed() ? UNKNOWN : PENDING, null);
        if (authorization.approvedAt() != null
                && (sample.startedAt() == null || sample.startedAt().isBefore(authorization.approvedAt()))) {
            return new CollectorTrial(UNKNOWN, null);
        }
        String error = sample.errorCode();
        if (error != null && TRIAL_SCOPE_ERRORS.contains(error)) return new CollectorTrial(SCOPE_CHANGED, error);
        if ("RUNNING".equals(sample.status())) {
            return sample.leaseUntil() != null && sample.leaseUntil().isAfter(now)
                    ? new CollectorTrial(RUNNING, null) : new CollectorTrial(UNKNOWN, "RUN_LEASE_EXPIRED");
        }
        if (sample.finishedAt() == null || "HEALTHY".equals(sample.status()) && sample.metrics() == null) {
            return new CollectorTrial(UNKNOWN, error);
        }
        return switch (sample.status()) {
            case "HEALTHY" -> store.validTrialReading(definition, sample.metrics())
                    ? new CollectorTrial(PASSED, null) : new CollectorTrial(FAILED, "INVALID_RESULT");
            case "FAILED", "UNHEALTHY" -> new CollectorTrial(FAILED, error);
            default -> new CollectorTrial(UNKNOWN, error);
        };
    }

    private RuleInput normalize(RuleInput input, RuleInput previous, AiOpsSessionAccess.Scope scope) {
        if (input == null) throw invalid("RULE_REQUIRED");
        String name = required(input.name(), 128, "RULE_NAME_INVALID");
        String collector = required(input.collector(), 64, "RULE_COLLECTOR_INVALID");
        String script = null;
        String unit = null;
        if (AiOpsCollectors.CUSTOM_SHELL.equals(collector)) {
            var prior = previous != null && AiOpsCollectors.custom(previous) ? previous : null;
            script = input.scriptContent() == null && prior != null ? prior.scriptContent() : input.scriptContent();
            if (script == null || script.isBlank() || script.length() > 16_384 || script.indexOf('\0') >= 0
                    || MonitorReadOnlyProbeScripts.contains(script)) throw invalid("CUSTOM_COLLECTOR_SCRIPT_INVALID");
            unit = optional(input.metricUnit() == null && prior != null ? prior.metricUnit() : input.metricUnit(),
                    32, "RULE_UNIT_INVALID");
        } else {
            try {
                MonitorReadOnlyProbeScripts.script(collector);
            } catch (IllegalArgumentException error) {
                throw invalid("RULE_COLLECTOR_INVALID");
            }
        }
        String comparator = required(input.comparator(), 8, "RULE_COMPARATOR_INVALID");
        if (!COMPARATORS.contains(comparator)) throw invalid("RULE_COMPARATOR_INVALID");
        if (input.threshold() == null || !Double.isFinite(input.threshold())) throw invalid("RULE_THRESHOLD_INVALID");
        int interval = input.intervalSeconds() == null ? previous == null ? 60 : previous.intervalSeconds()
                : input.intervalSeconds();
        int timeout = input.timeoutSeconds() == null ? previous == null ? 10 : previous.timeoutSeconds()
                : input.timeoutSeconds();
        if (interval < 5 || interval > 86400) throw invalid("RULE_INTERVAL_INVALID");
        if (timeout < 1 || timeout > 120) throw invalid("RULE_TIMEOUT_INVALID");
        String reason = scope == null ? optional(input.reason(), 1024, "RULE_REASON_INVALID")
                : required(input.reason(), 1024, "RULE_REASON_REQUIRED");
        String agent = input.agentId() == null && previous != null ? previous.agentId()
                : optional(input.agentId(), 64, "RULE_AGENT_INVALID");
        if (scope != null && !scope.configuration()) agent = scope.pinnedHost();
        boolean enabled = input.enabled() == null ? previous == null ? scope == null : previous.enabled() : input.enabled();
        Long related = input.relatedRuleId();
        if (related == null && previous != null) related = previous.relatedRuleId();
        if (related != null && related < 0) throw invalid("RELATED_RULE_INVALID");
        if (Long.valueOf(0).equals(related)) related = null;
        return new RuleInput(name, collector, comparator, input.threshold(), interval, timeout, enabled, reason, agent,
                related, script, unit);
    }

    private static boolean sameMonitoring(RuleInput a, RuleInput b) {
        return a.name().equals(b.name()) && AiOpsCollectors.sameCollector(a, b) && a.comparator().equals(b.comparator())
                && a.threshold().equals(b.threshold()) && a.intervalSeconds().equals(b.intervalSeconds())
                && a.timeoutSeconds().equals(b.timeoutSeconds()) && a.enabled().equals(b.enabled())
                && Objects.equals(a.agentId(), b.agentId())
                && Objects.equals(a.relatedRuleId(), b.relatedRuleId());
    }

    private static BusinessException unavailable() {
        return new BusinessException(403, "AI_OPS_RULE_SCOPE_UNAVAILABLE");
    }

    private static BusinessException trialRequired() {
        return new BusinessException(409, "AI_OPS_RULE_TRIAL_REQUIRED");
    }

    private static BusinessException approvalRequired() {
        return new BusinessException(409, "AI_OPS_COLLECTOR_APPROVAL_REQUIRED");
    }
}
