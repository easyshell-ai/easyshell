package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.ops.repair.AiOpsRepairEvidence.Condition;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Binding;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Scope;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.utils.ScriptParameterUtils;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import com.easyshell.server.service.DispatchProvenanceService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.TaskService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import static com.easyshell.server.ai.ops.repair.AiOpsRepairEvidence.unavailable;
import static com.easyshell.server.ai.ops.repair.AiOpsRepairStore.*;

@Service
public class AiOpsRepairService {
    public static final String SOURCE = "ai_ops";
    private static final Set<String> REUSABLE_RISKS = Set.of(RiskLevel.LOW.name(), RiskLevel.MEDIUM.name());
    private final AiOpsRepairStore store;
    private final AiOpsRepairEvidence evidence;
    private final ObjectProvider<AiOpsRepairScope> scopes;
    private final TaskService tasks;
    private final DispatchProvenanceService provenance;
    private final ScriptAccess scripts;
    private final HostAclService hosts;
    private final CommandRiskEngine risks;
    private final SensitiveDataFilter filter;

    AiOpsRepairService(AiOpsRepairStore store, AiOpsRepairEvidence evidence, ObjectProvider<AiOpsRepairScope> scopes,
                       @Lazy TaskService tasks, DispatchProvenanceService provenance,
                       ScriptAccess scripts, HostAclService hosts, CommandRiskEngine risks, SensitiveDataFilter filter) {
        this.store = store;
        this.evidence = evidence;
        this.scopes = scopes;
        this.tasks = tasks;
        this.provenance = provenance;
        this.scripts = scripts;
        this.hosts = hosts;
        this.risks = risks;
        this.filter = filter;
    }

    public enum Decision { ONCE, ALWAYS }
    public enum RepairReuseBlock {
        RISK_NOT_REUSABLE, INDEPENDENT_CAUSE_REQUIRED, SCOPE_CHANGED;

        /** Only the signed submission risk can explain a historical receipt. */
        public static RepairReuseBlock forHistory(String source, String risk) {
            return SOURCE.equals(source) && RiskLevel.HIGH.name().equals(risk) ? RISK_NOT_REUSABLE : null;
        }
    }
    public record Proposal(String title, String cause, String scriptContent, Long scriptId, Long scriptVersionId,
                           Map<String, String> parameters, Integer timeoutSeconds,
                           List<Condition> before, List<Condition> after) {}
    public record Admission(String status, Long attemptId, String confirmationTaskId, String taskId) {}
    public record ApprovalCondition(long probeId, long probeVersion, long runId, String kind, String target,
                                    String metric, String operator, double threshold, double measured, String unit,
                                    LocalDateTime observedAt) {}
    public record ApprovalEvidence(String cause, List<ApprovalCondition> prerequisites, List<ApprovalCondition> postconditions) {}
    public record ApprovalReview(boolean canConfirm, RepairReuseBlock repairReuseBlock, ApprovalEvidence repairEvidence) {
        public boolean eligible() {
            return canConfirm && repairReuseBlock == null;
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Admission propose(AiToolContext context, Binding binding, String invocation, Proposal proposal) {
        var scope = requireToolScope(context, binding, true);
        var existing = store.byInvocation(invocation).orElse(null);
        if (existing != null) return replay(existing, binding, scope);
        if (proposal == null) throw unavailable("Repair proposal required");
        String title = text(proposal.title(), 108, "Repair title");
        String cause = text(proposal.cause(), 512, "Repair cause");
        int timeout = proposal.timeoutSeconds() == null ? 300 : proposal.timeoutSeconds();
        if (timeout < 1 || timeout > 3600) throw unavailable("Invalid repair timeout");
        var intent = new Intent(title, cause, execution(binding.actorId(), proposal), timeout,
                evidence.freeze(binding, scope, proposal.before(), proposal.after()));
        long attemptId = create(binding, invocation, scope, intent);
        var source = DispatchSource.chatSession(context.sessionId(), context.sourceIp());
        var request = request(binding, intent);
        var pending = context.scope() instanceof AiToolContext.Hosts
                ? tasks.submitForConfirmationSelected(request, context.userId(), SOURCE, context.sourceIp(),
                    ResourceScopes.selection(context))
                : tasks.submitForConfirmation(request, context.userId(), SOURCE, context.sourceIp(), source,
                    ResourceScopes.isBound(context.scope()) ? ResourceScopes.parentProof(context.scope()) : null);
        store.jdbc.update("UPDATE ai_ops_repair_attempt SET state='PENDING',pending_task_id=? WHERE id=?",
                pending.getId(), attemptId);
        return new Admission("WAITING_CONFIRMATION", attemptId, pending.getId(), null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Admission reuseExperience(AiToolContext context, Binding binding, String invocation, long experienceId) {
        var scope = requireToolScope(context, binding, true);
        var grant = store.grantForExperience(binding, experienceId);
        if (grant.isEmpty()) {
            // Only a fresh, unadmitted call can prove that no dispatch occurred.
            if (store.byInvocation(invocation).isEmpty()) {
                ServerToolInvocation.report(ToolOutcome.Status.REJECTED, "REPAIR_REUSE_NOT_GRANTED");
            }
            throw unavailable("Host experience is not eligible for reuse");
        }
        return reuse(context, binding, invocation, grant.get(), scope);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Admission reuse(AiToolContext context, Binding binding, String invocation, long authorizationId) {
        return reuse(context, binding, invocation, authorizationId, requireToolScope(context, binding, true));
    }

    private Admission reuse(AiToolContext context, Binding binding, String invocation, long authorizationId, Scope scope) {
        var old = store.byInvocation(invocation).orElse(null);
        if (old != null) return replay(old, binding, scope);
        var grant = requireActiveGrant(binding, authorizationId, false);
        var origin = store.attempt(grant.originId(), false).orElseThrow(() -> unavailable("Repair origin unavailable"));
        var asset = store.asset(grant.assetId()).orElseThrow(() -> unavailable("Repair asset unavailable"));
        var frozen = origin.intent().evidence();
        var baseline = evidence.checkPreconditions(binding, scope, frozen);
        var intent = new Intent(origin.intent().title(), origin.intent().cause(), asset.execution(),
                origin.intent().timeout(), new AiOpsRepairEvidence.Frozen(frozen.triggerProbeId(), frozen.triggerMetric(),
                        frozen.before(), frozen.after(), baseline));
        long attemptId = create(binding, invocation, scope, intent);
        store.jdbc.update("UPDATE ai_ops_repair_attempt SET authorization_id=?,asset_id=? WHERE id=?",
                grant.id(), asset.id(), attemptId);
        var source = DispatchSource.chatSession(context.sessionId(), context.sourceIp());
        var proof = context.scope() instanceof AiToolContext.Hosts
                ? provenance.captureSelected(ResourceScopes.selection(context), context.userId())
                : provenance.capture(source, context.userId(), ResourceScopes.isBound(context.scope())
                    ? ResourceScopes.parentProof(context.scope()) : null);
        var task = tasks.createAndDispatch(request(binding, intent), binding.actorId(),
                DispatchAuthority.AI_OPS_REUSE, AiOpsRepairReuseVerifier.PREFIX + attemptId, proof);
        return new Admission("DISPATCHED", attemptId, null, task.getId());
    }

    private long create(Binding binding, String invocation, Scope scope, Intent intent) {
        try {
            return store.create(binding, invocation, scope.revision(), intent);
        } catch (DuplicateKeyException duplicate) {
            throw unavailable("An existing repair already owns this incident; inspect its status");
        }
    }

    Scope requireToolScope(AiToolContext context, Binding binding, boolean requireFiring) {
        if (context.executionMode() != ChatExecutionMode.BUILD) throw unavailable("Repair context mismatch");
        return requireCatalogScope(context, binding, requireFiring);
    }

    Scope requireCatalogScope(AiToolContext context, Binding binding, boolean requireFiring) {
        var expected = ResourceScopes.incident(context);
        if (!Objects.equals(context.userId(), binding.actorId()) || !context.sessionId().equals(binding.sessionId())
                || expected == null || expected.incidentId() != binding.incidentId() || expected.planId() != binding.planId()) {
            throw unavailable("Repair context mismatch");
        }
        var scope = requireScope(binding, requireFiring);
        if (!expected.equals(scope.incident())) throw unavailable("Repair admission changed");
        return scope;
    }

    private Admission replay(Attempt attempt, Binding binding, Scope scope) {
        if (!attempt.binding().equals(binding) || !attempt.revision().equals(scope.revision())) {
            throw unavailable("Repair invocation mismatch");
        }
        String state = "PENDING".equals(attempt.state()) ? "WAITING_CONFIRMATION" : attempt.state();
        return new Admission(state, attempt.id(), attempt.pendingTask(), attempt.dispatchedTask());
    }

    /** Invoked before the signed intent is consumed. Plan auto-approval only permits ONCE. */
    public void decide(String pendingTaskId, long actor, Decision decision, String initialRisk) {
        var attempt = pending(pendingTaskId, actor);
        if (decision == Decision.ALWAYS) {
            var block = reuseBlock(attempt, initialRisk);
            if (block != null) throw BusinessException.coded(409, block.name());
            long grant = store.insert("""
                    INSERT INTO ai_ops_repair_authorization(originating_attempt_id,actor_id,agent_id,generation,state)
                    VALUES (?,?,?,?,'PENDING')
                    """, attempt.id(), actor, attempt.binding().agentId(), attempt.binding().generation());
            store.jdbc.update("UPDATE ai_ops_repair_attempt SET authorization_id=? WHERE id=?", grant, attempt.id());
        }
    }

    public void consumeManual(String pendingTaskId, DispatchEvidenceVerifier.DispatchContext context) {
        var attempt = pending(pendingTaskId, context.userId());
        checkCurrent(attempt);
        requireExactDispatch(attempt, context);
        bindDispatch(attempt, context.taskId());
    }

    public void closePending(String pendingTaskId, String state) {
        store.jdbc.update("""
                UPDATE ai_ops_repair_attempt SET state=?,active_incident_id=NULL
                 WHERE pending_task_id=? AND state='PENDING'
                """, state, pendingTaskId);
    }

    private Attempt pending(String task, long actor) {
        var attempt = store.lockPending(task).orElseThrow(() -> unavailable("Repair confirmation missing"));
        if (attempt.binding().actorId() != actor) throw unavailable("Repair confirmation unavailable");
        if (!attempt.pending()) throw BusinessException.coded(409, RepairReuseBlock.SCOPE_CHANGED.name());
        return attempt;
    }

    public record ReviewRequest(String session, long actor, String initialRisk, TaskTargetSnapshot.Target target,
                                boolean confirmable) {}

    /** A tree has one root and each incident has at most one active repair. History never runs live checks. */
    @Transactional(readOnly = true)
    public Map<String, ApprovalReview> reviews(Map<String, ReviewRequest> requests) {
        if (requests.isEmpty()) return Map.of();
        var result = new java.util.HashMap<String, ApprovalReview>();
        store.reviewRows(List.copyOf(requests.keySet())).forEach((task, attempt) -> {
            var request = requests.get(task);
            var binding = attempt.binding();
            if (request == null || request.actor() != binding.actorId() || !request.session().equals(binding.sessionId())
                    || !request.target().agentId().equals(binding.agentId()) || request.target().generation() != binding.generation()) return;
            ApprovalEvidence evidence;
            try {
                evidence = reviewEvidence(attempt);
            } catch (IllegalArgumentException | java.util.NoSuchElementException | NullPointerException malformed) {
                return;
            }
            var block = request.confirmable() ? reuseBlock(attempt, request.initialRisk()) : null;
            result.put(task, new ApprovalReview(request.confirmable() && block != RepairReuseBlock.SCOPE_CHANGED, block, evidence));
        });
        return Map.copyOf(result);
    }

    private ApprovalEvidence reviewEvidence(Attempt attempt) {
        var frozen = attempt.intent().evidence();
        return new ApprovalEvidence(filter.filter(attempt.intent().cause()), reviewConditions(frozen.before(), frozen),
                reviewConditions(frozen.after(), frozen));
    }

    private List<ApprovalCondition> reviewConditions(List<AiOpsRepairEvidence.Predicate> predicates,
                                                      AiOpsRepairEvidence.Frozen frozen) {
        return predicates.stream().map(predicate -> {
            var condition = predicate.condition();
            var baseline = frozen.baseline().stream().filter(sample -> sample.probeId() == condition.probeId()
                    && sample.metric().equals(condition.metric())).findFirst().orElseThrow();
            return new ApprovalCondition(condition.probeId(), predicate.version(), baseline.runId(), baseline.kind(),
                    filter.filter(baseline.target()), condition.metric(), condition.operator().name(),
                    condition.threshold(), baseline.value(), baseline.unit(), baseline.observedAt());
        }).toList();
    }

    private RepairReuseBlock reuseBlock(Attempt attempt, String initialRisk) {
        if (!attempt.pending()) return RepairReuseBlock.SCOPE_CHANGED;
        try {
            // Both decisions require a current scope. Dispatch rechecks at consumption and send.
            checkCurrent(attempt);
        } catch (BusinessException changed) {
            return RepairReuseBlock.SCOPE_CHANGED;
        }
        if (initialRisk == null || !REUSABLE_RISKS.contains(initialRisk)
                || !reusableRisk(risks.assessScript(attempt.intent().execution().script()).getOverallRisk())) {
            return RepairReuseBlock.RISK_NOT_REUSABLE;
        }
        return attempt.intent().evidence().hasIndependentCause() ? null : RepairReuseBlock.INDEPENDENT_CAUSE_REQUIRED;
    }

    private boolean reusableRisk(RiskLevel risk) {
        return risk != null && REUSABLE_RISKS.contains(risk.name());
    }

    boolean canActivate(Attempt attempt, Asset asset) {
        return store.authorization(attempt.authorizationId(), true).filter(Authorization::currentConsent).isPresent()
                && attempt.reuseEligibleAtSend() && attempt.intent().evidence().hasIndependentCause()
                && reusableRisk(risks.assessScript(asset.execution().script()).getOverallRisk())
                && assetCurrent(attempt.binding().actorId(), asset);
    }

    Attempt prepareReuse(long attemptId, long actor) {
        var attempt = store.attempt(attemptId, true).orElseThrow(() -> unavailable("Repair attempt unavailable"));
        if (attempt.binding().actorId() != actor || !"PROPOSED".equals(attempt.state()) || attempt.pendingTask() != null
                || attempt.dispatchedTask() != null) throw unavailable("Repair reuse unavailable");
        return attempt;
    }

    String consumeReuse(Attempt attempt, DispatchEvidenceVerifier.DispatchContext context) {
        requireExactDispatch(attempt, context);
        var grant = requireExactGrant(attempt);
        checkCurrent(attempt);
        bindDispatch(attempt, context.taskId());
        return "ai_ops_authorization:" + grant.id() + ", origin_attempt=" + grant.originId()
                + ", script_version=" + grant.assetId();
    }

    private void bindDispatch(Attempt attempt, String taskId) {
        try {
            store.jdbc.update("""
                    UPDATE ai_ops_repair_attempt SET state='DISPATCHED',dispatched_task_id=?,
                        active_agent_id=agent_id,active_generation=generation WHERE id=?
                    """, taskId, attempt.id());
        } catch (DuplicateKeyException active) {
            throw unavailable("A repair on this host is still executing or has an unresolved result");
        }
    }

    /** Called inside the durable job send claim (READ COMMITTED), before the socket is touched. */
    public boolean allowRepairSend(String taskId, String agentId, long generation) {
        var attempt = store.byDispatched(taskId).orElse(null);
        if (attempt == null || !"DISPATCHED".equals(attempt.state())
                || !agentId.equals(attempt.binding().agentId()) || generation != attempt.binding().generation()) return false;
        try {
            RiskLevel risk = risks.assessScript(attempt.intent().execution().script()).getOverallRisk();
            if (risk == RiskLevel.BANNED) return false;
            if (attempt.pendingTask() == null) {
                if (!reusableRisk(risk)) return false;
                var grant = requireExactGrant(attempt);
                var asset = store.asset(grant.assetId()).orElseThrow(() -> unavailable("Repair asset unavailable"));
                lockScriptForSend(asset.scriptId(), asset.libraryVersion());
            } else {
                if (attempt.authorizationId() != null && store.authorization(attempt.authorizationId(), true)
                        .filter(grant -> grant.originId() == attempt.id() && "PENDING".equals(grant.state())).isEmpty()) return false;
                if (store.jdbc.queryForList("""
                        SELECT id FROM dispatch_confirmation
                        WHERE pending_task_id=? AND dispatched_task_id=? AND submitted_by=? AND source='ai_ops'
                          AND consumed_at IS NOT NULL AND expires_at > ?
                        """, attempt.pendingTask(), taskId, attempt.binding().actorId(), LocalDateTime.now()).size() != 1) return false;
                var execution = attempt.intent().execution();
                if (execution.scriptId() != null) lockScriptForSend(execution.scriptId(), execution.libraryVersion());
            }
            Scope scope = requireScope(attempt.binding(), true, true);
            evidence.lockProbesForSend(attempt.intent().evidence());
            store.recordSend(attempt, checkCurrent(attempt, scope), reusableRisk(risk));
            return true;
        } catch (BusinessException changed) {
            return false;
        }
    }

    private void lockScriptForSend(Long scriptId, Integer version) {
        if (store.jdbc.queryForList("SELECT id FROM script WHERE id=? AND version=? FOR UPDATE SKIP LOCKED",
                Long.class, scriptId, version).isEmpty()) throw unavailable("Repair script version changed");
    }

    Scope requireScope(Binding binding, boolean requireFiring) {
        return requireScope(binding, requireFiring, false);
    }

    private Scope requireScope(Binding binding, boolean requireFiring, boolean sending) {
        var provider = scopes.getIfUnique();
        if (provider == null || !hosts.isActiveGeneration(binding.actorId(), binding.agentId(), binding.generation())) {
            throw unavailable("Repair scope unavailable");
        }
        return (sending ? provider.resolveAtSend(binding) : provider.resolve(binding, requireFiring))
                .orElseThrow(() -> unavailable("Repair scope changed"));
    }

    Scope sameScope(Attempt attempt, boolean requireFiring) {
        Scope current = requireScope(attempt.binding(), requireFiring);
        if (!attempt.revision().equals(current.revision())) throw unavailable("Repair scope changed");
        return current;
    }

    boolean recovered(Attempt attempt) {
        var provider = scopes.getIfUnique();
        if (provider == null) throw unavailable("Repair scope unavailable");
        boolean firing = provider.resolve(attempt.binding(), true).isPresent();
        sameScope(attempt, false);
        return !firing;
    }

    private List<AiOpsRepairEvidence.Sample> checkCurrent(Attempt attempt) {
        return checkCurrent(attempt, requireScope(attempt.binding(), true));
    }

    private List<AiOpsRepairEvidence.Sample> checkCurrent(Attempt attempt, Scope current) {
        if (!attempt.revision().equals(current.revision())) throw unavailable("Repair scope changed");
        var execution = attempt.intent().execution();
        requireLibraryVersion(attempt.binding().actorId(), execution);
        if (attempt.createdAt().plusMinutes(15).isBefore(LocalDateTime.now())) throw unavailable("Repair intent expired");
        return evidence.checkPreconditions(attempt.binding(), current, attempt.intent().evidence());
    }

    private void requireExactDispatch(Attempt attempt, DispatchEvidenceVerifier.DispatchContext context) {
        var binding = attempt.binding();
        var intent = attempt.intent();
        if (!binding.sessionId().equals(context.provenance().sessionId()) || binding.actorId() != context.userId()
                || !context.targets().equals(List.of(new TaskTargetSnapshot.Target(binding.agentId(), binding.generation())))
                || !intent.execution().script().equals(context.scriptContent())
                || !intent.execution().type().equals(context.scriptType()) || intent.timeout() != context.timeoutSeconds()) {
            throw unavailable("Repair dispatch does not match frozen intent");
        }
    }

    private Authorization requireExactGrant(Attempt attempt) {
        var grant = requireActiveGrant(attempt.binding(), attempt.authorizationId(), true);
        var asset = store.asset(grant.assetId()).orElseThrow(() -> unavailable("Repair asset unavailable"));
        var origin = store.attempt(grant.originId(), false).orElseThrow(() -> unavailable("Repair origin unavailable"));
        var left = attempt.intent();
        var right = origin.intent();
        if (!"VERIFIED".equals(origin.state()) || origin.pendingTask() == null || !origin.reuseEligibleAtSend()
                || !right.evidence().hasIndependentCause()
                || !Objects.equals(origin.authorizationId(), grant.id())
                || origin.binding().actorId() != grant.actorId() || !origin.binding().agentId().equals(grant.agentId())
                || origin.binding().generation() != grant.generation()
                || origin.binding().incidentId() == attempt.binding().incidentId()
                || !Objects.equals(asset.id(), attempt.assetId()) || !Objects.equals(asset.id(), origin.assetId())
                || !asset.execution().equals(left.execution()) || !asset.execution().equals(right.execution())
                || !left.cause().equals(right.cause()) || left.timeout() != right.timeout()
                || !left.evidence().before().equals(right.evidence().before())
                || !left.evidence().after().equals(right.evidence().after())
                || !assetCurrent(attempt.binding().actorId(), asset)) {
            throw unavailable("Repair authorization no longer matches the verified version");
        }
        return grant;
    }

    private Authorization requireActiveGrant(Binding binding, Long id, boolean lock) {
        if (id == null) throw unavailable("Repair authorization required");
        var grant = store.authorization(id, lock).orElseThrow(() -> unavailable("Repair authorization unavailable"));
        if (!grant.currentConsent() || !"ACTIVE".equals(grant.state()) || grant.assetId() == null || grant.actorId() != binding.actorId()
                || !binding.agentId().equals(grant.agentId()) || binding.generation() != grant.generation()) {
            throw unavailable("Repair authorization is inactive or does not apply to this host");
        }
        return grant;
    }

    boolean assetCurrent(long actor, Asset asset) {
        try {
            requireLibraryVersion(actor, asset.execution());
            var library = scripts.requireRead(actor, asset.scriptId());
            return Objects.equals(library.getVersion(), asset.libraryVersion())
                    && (asset.execution().scriptId() != null || Objects.equals(library.getContent(), asset.execution().script()));
        } catch (BusinessException unavailable) {
            return false;
        }
    }

    private void requireLibraryVersion(long actor, Execution execution) {
        if (execution.scriptId() == null) return;
        var library = scripts.requireRead(actor, execution.scriptId());
        if (!Objects.equals(library.getVersion(), execution.libraryVersion()) || !shellLibrary(library.getScriptType())
                || !Objects.equals(ScriptParameterUtils.substituteParameters(library.getContent(), execution.parameters()), execution.script())) {
            throw unavailable("Script library version changed");
        }
    }

    private Execution execution(long actor, Proposal proposal) {
        if (proposal.scriptVersionId() != null) {
            if (proposal.scriptContent() != null || proposal.scriptId() != null
                    || (proposal.parameters() != null && !proposal.parameters().isEmpty())) {
                throw unavailable("A repair version reference already contains its exact execution parameters");
            }
            var snapshot = store.experienceAsset(proposal.scriptVersionId())
                    .orElseThrow(() -> unavailable("Verified repair version unavailable"));
            var copied = snapshot.execution();
            return new Execution(copied.script(), copied.type(), copied.parameters(), null, null);
        }
        boolean inline = proposal.scriptId() == null;
        if (inline == (proposal.scriptContent() == null)) throw unavailable("Specify exactly one script or script library ID");
        var library = inline ? null : scripts.requireRead(actor, proposal.scriptId());
        if (!inline && !shellLibrary(library.getScriptType())) throw unavailable("Repair requires a shell script");
        String script = inline ? proposal.scriptContent() : library.getContent();
        var parameters = new TreeMap<String, String>();
        if (proposal.parameters() != null) parameters.putAll(proposal.parameters());
        if (!parameters.keySet().equals(ScriptParameterUtils.extractParameters(script))
                || parameters.values().stream().anyMatch(value -> value == null || value.length() > 8192)) {
            throw unavailable("Provide exactly the script's required parameters");
        }
        script = ScriptParameterUtils.substituteParameters(script, parameters);
        if (script == null || script.isBlank() || script.length() > 65_536) throw unavailable("Invalid repair script content");
        // The Agent executes this wire protocol with /bin/sh regardless of a library label.
        return new Execution(script, "shell", parameters, proposal.scriptId(),
                inline ? null : library.getVersion());
    }

    private boolean shellLibrary(String type) {
        return "shell".equals(type) || "sh".equals(type) || "bash".equals(type);
    }

    private TaskCreateRequest request(Binding binding, Intent intent) {
        var request = new TaskCreateRequest();
        request.setName("[AI Ops] " + intent.title());
        request.setAgentIds(List.of(binding.agentId()));
        request.setScriptContent(intent.execution().script());
        request.setScriptType(intent.execution().type());
        request.setTimeoutSeconds(intent.timeout());
        return request;
    }

    static String text(String value, int max, String name) {
        if (value == null || value.isBlank() || value.length() > max) throw unavailable(name + " is invalid");
        return value.strip();
    }
}
