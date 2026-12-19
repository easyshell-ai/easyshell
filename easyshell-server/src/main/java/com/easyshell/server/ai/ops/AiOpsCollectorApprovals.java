package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.vo.TaskDetailVO.Collector;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorCustomReadOnlyScript;
import com.easyshell.server.monitor.service.MonitorProbeEvidenceVerifier;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.DispatchConfirmationService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.easyshell.server.ai.ops.AiOpsModels.CollectorTrial;
import static com.easyshell.server.ai.ops.AiOpsModels.CollectorTrialStatus.SCOPE_CHANGED;
import static com.easyshell.server.ai.ops.AiOpsModels.CollectorTrialStatus.UNKNOWN;
import static com.easyshell.server.ai.ops.AiOpsModels.Instance;
import static com.easyshell.server.ai.ops.AiOpsModels.RuleInput;
import static com.easyshell.server.ai.ops.AiOpsStore.InstanceState;
import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.AiOpsStore.RuleRow;

/** Plan owner approval for one collector definition and its current probe instances. */
@Service
@RequiredArgsConstructor
public class AiOpsCollectorApprovals {
    public static final String SOURCE = "ai_ops_collector";
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final CommandRiskEngine risks;
    private final DispatchConfirmationHmac signatures;
    private final DispatchConfirmationRepository confirmations;
    private final ObjectProvider<DispatchConfirmationService> approvalService;
    private final ObjectProvider<AiOpsRules> rules;

    record ProbeGrant(long probeId, String agentId, long generation) {
        TaskTargetSnapshot.Target target() { return new TaskTargetSnapshot.Target(agentId, generation); }
    }

    /** Signed in targets_json. A host generation alone does not identify a recurring grant. */
    public record Scope(long planId, long planVersion, long ruleId, String fingerprint, List<ProbeGrant> probes) {
        public Scope {
            if (planId <= 0 || planVersion <= 0 || ruleId <= 0 || fingerprint == null || fingerprint.length() != 64
                    || probes == null || probes.isEmpty()) throw new IllegalArgumentException("Invalid collector scope");
            probes = List.copyOf(probes);
            var agents = new HashSet<String>();
            var ids = new HashSet<Long>();
            for (var probe : probes) {
                if (probe.probeId() <= 0 || !ids.add(probe.probeId()) || !agents.add(probe.target().agentId())) {
                    throw new IllegalArgumentException("Invalid collector probe");
                }
            }
        }

        public List<TaskTargetSnapshot.Target> targets() {
            return probes.stream().map(ProbeGrant::target).toList();
        }
    }

    record Consent(long ruleId, long planId, long planVersion, String taskId, String fingerprint,
                   List<ProbeGrant> probes, boolean completed) {}

    record CollectorAuthorization(String status, LocalDateTime approvedAt, boolean completed, CollectorTrial blocked,
                                  List<ProbeGrant> approvedProbes) {
        static CollectorAuthorization notRequired() {
            return new CollectorAuthorization(null, null, false, null, null);
        }

        boolean permitsTrial() {
            return blocked == null && (status == null || approvedAt != null);
        }

        boolean permitsInstance(Instance instance) {
            return approvedProbes == null || approvedProbes.contains(
                    new ProbeGrant(instance.probeId(), instance.agentId(), instance.generation()));
        }
    }

    boolean needsApproval(RuleInput definition) {
        if (!AiOpsCollectors.custom(definition)) return false;
        String script = AiOpsCollectors.script(definition);
        RiskLevel risk = risks.assessScript(script).getOverallRisk();
        if (risk == RiskLevel.BANNED) throw new BusinessException(449, "AI_OPS_COLLECTOR_SCRIPT_BLOCKED");
        return !automaticallyAdmitted(risk, script);
    }

    private static boolean automaticallyAdmitted(RiskLevel risk, String script) {
        return risk == RiskLevel.LOW && MonitorCustomReadOnlyScript.accepts(script);
    }

    void request(PlanRow plan, RuleRow rule, long actor, AiToolContext context) {
        if (!needsApproval(rule.definition())) {
            clear(rule.id());
            return;
        }
        if (actor != plan.actorId() || rule.planId() != plan.id()) throw unavailable();
        List<ProbeGrant> probes = grants(plan, rule);
        if (probes.isEmpty()) throw new BusinessException(409, "AI_OPS_COLLECTOR_NO_TARGETS");
        var request = new TaskCreateRequest();
        request.setScriptType("shell");
        request.setScriptContent(AiOpsCollectors.script(rule.definition()));
        request.setAgentIds(probes.stream().map(ProbeGrant::agentId).toList());
        request.setTimeoutSeconds(Math.max(5, rule.definition().timeoutSeconds()));
        String name = rule.definition().name();
        int end = name.offsetByCodePoints(0, Math.min(80, name.codePointCount(0, name.length())));
        request.setName("[AI Ops recurring collection / Every " + rule.definition().intervalSeconds() + "s] " + name.substring(0, end));
        var scope = new Scope(plan.id(), plan.version(), rule.id(), fingerprint(rule.definition()), probes);
        var task = approvalService.getObject().submitCollector(request, actor, context, scope);
        clear(rule.id());
        store.jdbc.update("""
                INSERT INTO ai_ops_collector_consent(rule_id,plan_id,plan_version,pending_task_id,rule_fingerprint,probes_json)
                VALUES (?,?,?,?,?,?)
                """, rule.id(), plan.id(), plan.version(), task.getId(), scope.fingerprint(), store.json(probes));
    }

    void clear(long ruleId) {
        store.jdbc.update("DELETE FROM ai_ops_collector_consent WHERE rule_id=?", ruleId);
    }

    Consent consent(long ruleId) {
        return store.optional("SELECT * FROM ai_ops_collector_consent WHERE rule_id=?", this::readConsent, ruleId).orElse(null);
    }

    private Consent readConsent(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        var probes = store.read(rs.getString("probes_json"), ProbeGrant[].class);
        if (probes == null || Arrays.stream(probes).anyMatch(Objects::isNull)) throw new IllegalStateException("Invalid collector grants");
        return new Consent(rs.getLong("rule_id"), rs.getLong("plan_id"), rs.getLong("plan_version"),
                rs.getString("pending_task_id"), rs.getString("rule_fingerprint"),
                List.of(probes), rs.getBoolean("completed"));
    }

    /** One read for the collector subset of a confirmation batch. Admission rechecks live grants under lock. */
    public Map<String, Collector> reviews(Map<String, DispatchConfirmation> pending) {
        if (pending.isEmpty()) return Map.of();
        var reviews = new HashMap<String, Collector>();
        store.jdbc.query("""
                SELECT a.*,p.actor_id,p.definition_json AS plan_definition,r.definition_json,
                       t.id AS task_id,t.source,t.created_by,t.risk_level,t.script_type,t.script_content,
                       t.timeout_seconds,t.provenance_json,t.approval_status
                FROM ai_ops_collector_consent a
                JOIN ai_ops_plan p ON p.id=a.plan_id AND p.version=a.plan_version AND p.enabled=TRUE AND p.deleted=FALSE
                JOIN ai_ops_rule r ON r.id=a.rule_id AND r.plan_id=a.plan_id AND r.deleted=FALSE AND r.enabled=FALSE
                JOIN task t ON t.id=a.pending_task_id AND t.status=6 AND t.started_at IS NULL AND t.finished_at IS NULL
                WHERE a.completed=FALSE AND a.pending_task_id IN (
                """ + AiOpsStore.placeholders(pending.size()) + ")", rs -> {
            String id = rs.getString("pending_task_id");
            var approval = pending.get(id);
            if (approval == null || !id.equals(rs.getString("task_id")) || !SOURCE.equals(rs.getString("source"))
                    || !"pending".equals(rs.getString("approval_status")) || !"pending".equals(approval.getStatus())
                    || approval.getDispatchedTaskId() != null || approval.getConsumedAt() != null
                    || approval.getDecidedBy() != null || approval.getDecidedAt() != null || approval.getApprovedCollectorRuleId() != null
                    || !Objects.equals(approval.getSubmittedBy(), rs.getObject("created_by", Long.class))
                    || !Objects.equals(approval.getRiskLevel(), rs.getString("risk_level"))
                    || !Objects.equals(approval.getScriptType(), rs.getString("script_type"))
                    || !Objects.equals(approval.getFinalScript(), rs.getString("script_content"))
                    || !Objects.equals(approval.getTimeoutSeconds(), rs.getObject("timeout_seconds", Integer.class))
                    || !Objects.equals(approval.getProvenanceJson(), rs.getString("provenance_json"))) return;
            try {
                var consent = readConsent(rs, 0);
                var plan = store.read(rs.getString("plan_definition"), AiOpsModels.PlanInput.class);
                var rule = store.read(rs.getString("definition_json"), RuleInput.class);
                if (plan != null && Boolean.TRUE.equals(plan.enabled()) && rule != null && Boolean.FALSE.equals(rule.enabled())
                        && matches(consent, rule, approval, rs.getLong("actor_id"))) {
                    reviews.put(id, new Collector(rule.name(), rule.intervalSeconds()));
                }
            } catch (IllegalStateException | IllegalArgumentException malformed) {
                // A corrupt definition or grant list makes only this review unavailable.
            }
        }, pending.keySet().toArray());
        return reviews;
    }

    /** Called with the signed confirmation row locked. No dispatch occurs here. */
    public long confirm(DispatchConfirmation confirmation, long actor) {
        Consent consent = store.optional("SELECT * FROM ai_ops_collector_consent WHERE pending_task_id=?",
                this::readConsent, confirmation.getPendingTaskId()).orElseThrow(AiOpsCollectorApprovals::unavailable);
        var plan = store.plan(consent.planId(), true);
        var rule = store.rule(plan.id(), consent.ruleId(), true);
        if (consent.completed() || !plan.enabled() || plan.version() != consent.planVersion() || rule.enabled() || rule.deleted()
                || plan.actorId() != actor || !Objects.equals(consent, consent(rule.id()))
                || !matches(consent, rule, confirmation, plan.actorId())
                || !consent.probes().equals(grants(plan, rule))) throw unavailable();
        RiskLevel currentRisk = risks.assessScript(confirmation.getFinalScript()).getOverallRisk();
        if (currentRisk == RiskLevel.BANNED || currentRisk.getLevel() > RiskLevel.valueOf(confirmation.getRiskLevel()).getLevel()) {
            throw new BusinessException(449, "AI_OPS_COLLECTOR_RISK_CHANGED");
        }
        return rule.id();
    }

    /** Called at monitor admission and send, with the current probe identity already verified. */
    public boolean permits(MonitorProbe probe, RiskLevel currentRisk) {
        if (currentRisk == RiskLevel.BANNED) return false;
        record InstanceOwner(long ruleId, long planId, LocalDateTime createdAt) {}
        var owner = store.optional("""
                SELECT i.rule_id,i.plan_id,p.created_at FROM ai_ops_rule_instance i JOIN monitor_probe p ON p.id=i.probe_id
                WHERE i.probe_id=? AND i.status IN ('ACTIVE','PAUSED') AND i.generation=? AND i.agent_id=?
                """, (rs, n) -> new InstanceOwner(rs.getLong(1), rs.getLong(2), AiOpsStore.time(rs, "created_at")),
                probe.getId(), probe.getTargetGeneration(), probe.getTargetAgentId()).orElse(null);
        if (owner == null) return false;
        var plan = store.plan(owner.planId(), false);
        if (!plan.enabled() || !Objects.equals(plan.actorId(), probe.getCreatedBy())
                || !targets.current(plan.definition(), plan.actorId(), probe.getTargetAgentId(), probe.getTargetGeneration())) {
            return false;
        }
        // Admission/send already pinned the membership. Do not wait for other overlapping paths here.
        if ("cluster".equals(plan.definition().targetType())) {
            var joined = new AiOpsMembership(store.jdbc, plan.definition())
                    .membershipSince(List.of(probe.getTargetAgentId())).get(probe.getTargetAgentId());
            if (joined == null || joined.isAfter(owner.createdAt())) return false;
        }
        RuleRow row = store.rule(owner.planId(), owner.ruleId());
        if (!AiOpsCollectors.custom(row.definition())
                || !Objects.equals(row.definition().intervalSeconds(), probe.getIntervalSeconds())
                || !Objects.equals(row.definition().timeoutSeconds(), probe.getTimeoutSeconds())
                || !Objects.equals(AiOpsCollectors.script(row.definition()), probe.getScriptContent())) return false;
        Consent consent = consent(row.id());
        if (consent == null || !consent.probes().contains(new ProbeGrant(probe.getId(),
                probe.getTargetAgentId(), probe.getTargetGeneration()))) return false;
        var approval = approved(consent, row, probe.getCreatedBy());
        return approval != null && currentRisk.getLevel() <= RiskLevel.valueOf(approval.getRiskLevel()).getLevel();
    }

    DispatchConfirmation approved(Consent consent, RuleRow rule, long actor) {
        var approval = confirmations.findByPendingTaskId(consent.taskId()).orElse(null);
        return ownerApproved(approval, actor) && matches(consent, rule, approval, actor) ? approval : null;
    }

    private static boolean ownerApproved(DispatchConfirmation approval, long actor) {
        return approval != null && "approved".equals(approval.getStatus()) && approval.getDecidedAt() != null
                && Objects.equals(approval.getDecidedBy(), actor);
    }

    boolean needsNewRequest(PlanRow plan, RuleRow rule) {
        if (!needsApproval(rule.definition())) return false;
        Consent consent = consent(rule.id());
        if (consent == null || !consent.probes().equals(grants(plan, rule))) return true;
        var decision = confirmations.findByPendingTaskId(consent.taskId()).orElse(null);
        if (decision == null || !matches(consent, rule, decision, plan.actorId())) return true;
        if (ownerApproved(decision, plan.actorId())) return false;
        return consent.planVersion() != plan.version() || !"pending".equals(decision.getStatus())
                || !decision.getExpiresAt().isAfter(LocalDateTime.now());
    }

    boolean needsApprovalBeforeTrial(PlanRow plan, RuleRow rule) {
        if (!needsApproval(rule.definition())) {
            return "cluster".equals(plan.definition().targetType()) && grants(plan, rule).isEmpty();
        }
        Consent consent = consent(rule.id());
        return consent == null || approved(consent, rule, plan.actorId()) == null
                || !consent.probes().equals(grants(plan, rule));
    }

    /** Read-only facts for one list response. Never reused for admission, trial or dispatch. */
    record ListProjection(Map<Long, String> scripts, Map<String, RiskLevel> levels, Map<Long, Consent> consents,
                          Map<String, DispatchConfirmation> confirmations, Set<ProbeGrant> continuous) {}

    ListProjection project(PlanRow plan, Map<Long, String> scripts, Collection<String> hosts,
                           Map<Long, List<InstanceState>> states) {
        var levels = risks.assessScriptLevels(scripts.values());
        var required = scripts.entrySet().stream().filter(entry -> {
            var risk = levels.get(entry.getValue());
            return risk != RiskLevel.BANNED && !automaticallyAdmitted(risk, entry.getValue());
        }).map(Map.Entry::getKey).toList();
        var consents = new HashMap<Long, Consent>();
        var decisions = new HashMap<String, DispatchConfirmation>();
        // Owners can also see deleted rules, so the active rule limit does not bound this query.
        for (int from = 0; from < required.size(); from += 500) {
            var batch = required.subList(from, Math.min(from + 500, required.size()));
            var rows = store.jdbc.query("SELECT * FROM ai_ops_collector_consent WHERE rule_id IN ("
                    + AiOpsStore.placeholders(batch.size()) + ")", this::readConsent, batch.toArray());
            rows.forEach(row -> consents.put(row.ruleId(), row));
            var tasks = rows.stream().filter(row -> plan.enabled() && row.planId() == plan.id()).map(Consent::taskId).toList();
            if (!tasks.isEmpty()) {
                for (var decision : confirmations.findByPendingTaskIdIn(tasks)) {
                    decisions.put(decision.getPendingTaskId(), decision);
                }
            }
        }
        var continuous = new HashSet<ProbeGrant>();
        if ("cluster".equals(plan.definition().targetType())) {
            var joined = new AiOpsMembership(store.jdbc, plan.definition()).membershipSince(hosts);
            for (long id : scripts.keySet()) {
                for (var state : states.getOrDefault(id, List.of())) {
                    var instance = state.instance();
                    if (continuous(instance.agentId(), state.probeAgent(), joined.get(instance.agentId()),
                            state.probeCreatedAt())) {
                        continuous.add(new ProbeGrant(instance.probeId(), instance.agentId(), instance.generation()));
                    }
                }
            }
        }
        return new ListProjection(scripts, levels, consents, decisions, continuous);
    }

    CollectorAuthorization currentAuthorization(PlanRow plan, RuleRow rule, String script, List<ProbeGrant> probes,
                                                boolean completeScope, LocalDateTime now) {
        return currentAuthorization(plan, rule, script, probes, completeScope, now, null);
    }

    CollectorAuthorization currentAuthorization(PlanRow plan, RuleRow rule, String script, List<ProbeGrant> probes,
                                                boolean completeScope, LocalDateTime now, ListProjection projection) {
        RiskLevel risk = projection == null ? risks.assessScript(script).getOverallRisk() : projection.levels().get(script);
        if (risk == RiskLevel.BANNED) return scopeChanged("AI_OPS_COLLECTOR_RISK_CHANGED");
        var current = probes;
        if ("cluster".equals(plan.definition().targetType())) {
            current = projection == null ? continuous(plan, rule, probes, false)
                    : probes.stream().filter(projection.continuous()::contains).toList();
        }
        if (automaticallyAdmitted(risk, script)) {
            return current.size() == probes.size() ? CollectorAuthorization.notRequired()
                    : new CollectorAuthorization(null, null, false,
                        new CollectorTrial(SCOPE_CHANGED, "AI_OPS_COLLECTOR_APPROVAL_SCOPE_CHANGED"), current);
        }
        var consent = projection == null ? consent(rule.id()) : projection.consents().get(rule.id());
        if (consent == null) return unknownAuthorization();
        if (!plan.enabled() || consent.planId() != plan.id()) {
            return scopeChanged("AI_OPS_COLLECTOR_APPROVAL_SCOPE_CHANGED");
        }
        var approval = projection == null ? confirmations.findByPendingTaskId(consent.taskId()).orElse(null)
                : projection.confirmations().get(consent.taskId());
        if (approval == null) return unknownAuthorization();
        try {
            if (!matches(consent, rule, approval, plan.actorId())) {
                return scopeChanged("AI_OPS_COLLECTOR_APPROVAL_SCOPE_CHANGED");
            }
        } catch (BusinessException unavailable) {
            // Without the deployment signing key there is no verified projection of this approval.
            if (unavailable.getCode() != 503) throw unavailable;
            return unknownAuthorization();
        }
        if (risk.getLevel() > RiskLevel.valueOf(approval.getRiskLevel()).getLevel()) {
            return scopeChanged("AI_OPS_COLLECTOR_RISK_CHANGED");
        }
        boolean wholeScope = completeScope && current.size() == probes.size() && consent.probes().equals(current);
        if (ownerApproved(approval, plan.actorId())) {
            // As in the send path, an existing grant still applies after unrelated plan edits
            // while its definition and all probe/host identities still match.
            var blocked = wholeScope ? null : new CollectorTrial(SCOPE_CHANGED, "AI_OPS_COLLECTOR_APPROVAL_SCOPE_CHANGED");
            return new CollectorAuthorization(wholeScope ? "approved" : null, approval.getDecidedAt(),
                    consent.completed(), blocked, current.stream().filter(consent.probes()::contains).toList());
        }
        if (!wholeScope) return scopeChanged("AI_OPS_COLLECTOR_APPROVAL_SCOPE_CHANGED");
        return switch (approval.getStatus()) {
            case "pending" -> consent.planVersion() != plan.version()
                    ? scopeChanged("AI_OPS_COLLECTOR_APPROVAL_SCOPE_CHANGED")
                    : new CollectorAuthorization(approval.getExpiresAt().isAfter(now) ? "pending" : "expired",
                            null, consent.completed(), null, List.of());
            case "rejected", "expired" -> new CollectorAuthorization(approval.getStatus(), null, consent.completed(), null, List.of());
            default -> unknownAuthorization();
        };
    }

    private static CollectorAuthorization scopeChanged(String errorCode) {
        return new CollectorAuthorization(null, null, false, new CollectorTrial(SCOPE_CHANGED, errorCode), List.of());
    }

    private static CollectorAuthorization unknownAuthorization() {
        return new CollectorAuthorization(null, null, false, new CollectorTrial(UNKNOWN, null), List.of());
    }

    private boolean matches(Consent consent, RuleRow rule, DispatchConfirmation approval, long actor) {
        return consent.ruleId() == rule.id() && consent.planId() == rule.planId()
                && matches(consent, rule.definition(), approval, actor);
    }

    private boolean matches(Consent consent, RuleInput rule, DispatchConfirmation approval, long actor) {
        if (!SOURCE.equals(approval.getSource()) || !Objects.equals(approval.getSubmittedBy(), actor)
                || !consent.taskId().equals(approval.getPendingTaskId()) || !"shell".equals(approval.getScriptType())
                || rule.name() == null || rule.name().isBlank() || rule.name().length() > 128
                || rule.intervalSeconds() == null || rule.intervalSeconds() < 5 || rule.intervalSeconds() > 86400
                || rule.timeoutSeconds() == null || rule.timeoutSeconds() < 1 || rule.timeoutSeconds() > 120
                || !consent.fingerprint().equals(fingerprint(rule)) || !AiOpsCollectors.custom(rule)
                || rule.scriptContent() == null || rule.scriptContent().isBlank()
                || !Objects.equals(approval.getFinalScript(), AiOpsCollectors.script(rule))
                || !Objects.equals(approval.getTimeoutSeconds(), Math.max(5, rule.timeoutSeconds()))
                || !signatures.valid(approval)) return false;
        if ("approved".equals(approval.getStatus()) && !Objects.equals(approval.getApprovedCollectorRuleId(), consent.ruleId())) {
            return false;
        }
        // Legacy target arrays prove a script and hosts, but never a rule or recurrence.
        if (approval.getTargetsJson() == null || !approval.getTargetsJson().stripLeading().startsWith("{")) return false;
        try {
            var scope = store.read(approval.getTargetsJson(), Scope.class);
            return scope != null && scope.planId() == consent.planId() && scope.planVersion() == consent.planVersion()
                    && scope.ruleId() == consent.ruleId() && scope.fingerprint().equals(consent.fingerprint())
                    && scope.probes().equals(consent.probes());
        } catch (IllegalStateException malformed) {
            return false;
        }
    }

    List<ProbeGrant> grants(PlanRow plan, RuleRow rule) {
        var hosts = targets.generations(plan.definition(), plan.actorId());
        var probes = store.instances(rule.id()).stream().filter(i -> !"RETIRED".equals(i.status())
                        && i.ruleVersion() == rule.probeRevision() && Objects.equals(hosts.get(i.agentId()), i.generation()))
                .sorted(Comparator.comparing(Instance::agentId))
                .map(i -> new ProbeGrant(i.probeId(), i.agentId(), i.generation())).toList();
        if (!"cluster".equals(plan.definition().targetType())) return probes;
        // Never submit a smaller request by silently dropping the stale part of an existing rule.
        var current = continuous(plan, rule, probes, true);
        return current.size() == probes.size() ? current : List.of();
    }

    private List<ProbeGrant> continuous(PlanRow plan, RuleRow rule, List<ProbeGrant> probes, boolean lock) {
        if (probes.isEmpty()) return List.of();
        var membership = new AiOpsMembership(store.jdbc, plan.definition());
        var agents = probes.stream().map(ProbeGrant::agentId).toList();
        var joined = lock ? membership.authoritySince(agents) : membership.membershipSince(agents);
        var valid = new HashSet<ProbeGrant>();
        store.jdbc.query("""
                SELECT i.probe_id,i.agent_id,i.generation,p.target_agent_id,p.created_at
                FROM ai_ops_rule_instance i JOIN monitor_probe p ON p.id=i.probe_id
                WHERE i.plan_id=? AND i.rule_id=? AND i.rule_version=? AND i.status IN ('ACTIVE','PAUSED')
                    AND p.target_generation=i.generation AND p.created_by=? AND p.managed=TRUE
                    AND p.kind='SHELL' AND p.retired_at IS NULL
                """, rs -> {
            String agent = rs.getString("agent_id");
            if (continuous(agent, rs.getString("target_agent_id"), joined.get(agent), AiOpsStore.time(rs, "created_at"))) {
                valid.add(new ProbeGrant(rs.getLong("probe_id"), agent, rs.getLong("generation")));
            }
        }, plan.id(), rule.id(), rule.probeRevision(), plan.actorId());
        return probes.stream().filter(valid::contains).toList();
    }

    private static boolean continuous(String agent, String probeAgent, LocalDateTime since, LocalDateTime createdAt) {
        return agent.equals(probeAgent) && since != null && createdAt != null && !since.isAfter(createdAt);
    }

    private String fingerprint(RuleInput d) {
        var frozen = new RuleInput(d.name(), d.collector(), d.comparator(), d.threshold(), d.intervalSeconds(),
                d.timeoutSeconds(), false, null, d.agentId(), d.relatedRuleId(), d.scriptContent(), d.metricUnit());
        return MonitorProbeEvidenceVerifier.sha256(store.json(frozen));
    }

    void markCompleted(long ruleId) {
        store.jdbc.update("UPDATE ai_ops_collector_consent SET completed=TRUE WHERE rule_id=?", ruleId);
    }

    @Scheduled(fixedDelayString = "${easyshell.ai.ops.collector-approval-ms:5000}", initialDelay = 5000)
    public void advanceApproved() {
        record Ready(long planId, long ruleId, String taskId) {}
        var ready = store.jdbc.query("""
                SELECT a.plan_id,a.rule_id,a.pending_task_id FROM ai_ops_collector_consent a JOIN dispatch_confirmation c
                    ON c.pending_task_id=a.pending_task_id
                JOIN ai_ops_plan p ON p.id=a.plan_id JOIN ai_ops_rule r ON r.id=a.rule_id
                WHERE a.completed=FALSE AND p.enabled=TRUE AND p.deleted=FALSE AND r.deleted=FALSE AND c.status='approved'
                ORDER BY a.last_checked_at,a.rule_id LIMIT 20
                """, (rs, n) -> new Ready(rs.getLong(1), rs.getLong(2), rs.getString(3)));
        for (var item : ready) {
            try {
                store.jdbc.update("""
                        UPDATE ai_ops_collector_consent SET last_checked_at=CURRENT_TIMESTAMP(6)
                        WHERE rule_id=? AND pending_task_id=?
                        """, item.ruleId(), item.taskId());
                rules.getObject().advanceApprovedCollector(item.planId(), item.ruleId(), item.taskId());
            } catch (BusinessException error) {
                // Busy or changing instances are fenced again on the next sweep.
            }
        }
    }

    private static BusinessException unavailable() {
        return new BusinessException(409, "AI_OPS_COLLECTOR_APPROVAL_SCOPE_CHANGED");
    }
}
