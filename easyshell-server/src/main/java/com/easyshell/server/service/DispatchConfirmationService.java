package com.easyshell.server.service;

import com.easyshell.server.ai.service.AiChatContinuationService.RiskDecision;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService.Decision;
import com.easyshell.server.ai.ops.AiOpsCollectorApprovals;
import com.easyshell.server.ai.ops.AiOpsAutoApproval;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceScopes;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ScheduledExecutionBinding;
import com.easyshell.server.ai.service.ScopedApprovalPolicies;
import com.easyshell.server.ai.service.ShellInvocationService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.utils.ScriptParameterUtils;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.ScriptAccess;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** Personal intent persistence. Only the TaskService chokepoint may consume this evidence. */
@Service
public class DispatchConfirmationService implements DispatchEvidenceVerifier {
    private static final int SUMMARY_BATCH_SIZE = 500;
    private final DispatchConfirmationRepository confirmations;
    private final TaskRepository tasks;
    private final TaskTargetSnapshotRepository snapshots;
    private final ScriptAccess scripts;
    private final HostIdentityService identities;
    private final HostAclService hosts;
    private final ClusterService clusters;
    private final TagService tags;
    private final CommandRiskEngine risks;
    private final SensitiveDataFilter filter;
    private final LiteUserAccess users;
    private final AuditLogService audit;
    private final ObjectMapper mapper;
    private final TaskService dispatcher;
    private final DispatchConfirmationHmac signatures;
    private final jakarta.persistence.EntityManager entityManager;
    private final DispatchConfirmationFailureAudit failureAudit;
    private final DispatchProvenanceCodec provenanceCodec = new DispatchProvenanceCodec();
    private DispatchProvenanceService provenanceService;
    private com.easyshell.server.ai.service.ChatNotificationService notifications;
    private com.easyshell.server.ai.service.AiChatContinuationService continuations;
    private com.easyshell.server.ai.service.ContinuationResumer continuationResumer;
    private com.easyshell.server.ai.service.ChatApprovalOutcomeService approvalOutcomes;
    private ApplicationEventPublisher events;
    private ShellInvocationService shellInvocations;
    private AiOpsRepairService opsRepairs;
    private AiOpsCollectorApprovals collectorApprovals;
    private AiOpsAutoApproval opsAutoApproval;
    private ScopedApprovalPolicies scopedApprovals;
    private ScheduledExecutionBinding scheduled;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setScheduledExecution(ScheduledExecutionBinding scheduled) { this.scheduled = scheduled; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOpsAutoApproval(AiOpsAutoApproval opsAutoApproval) { this.opsAutoApproval = opsAutoApproval; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setScopedApprovals(ScopedApprovalPolicies policies) { this.scopedApprovals = policies; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCollectorApprovals(@Lazy AiOpsCollectorApprovals collectorApprovals) {
        this.collectorApprovals = collectorApprovals;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOpsRepairs(@Lazy AiOpsRepairService opsRepairs) { this.opsRepairs = opsRepairs; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setShellInvocations(ShellInvocationService shellInvocations) { this.shellInvocations = shellInvocations; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProvenanceService(DispatchProvenanceService provenanceService) { this.provenanceService = provenanceService; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNotifications(com.easyshell.server.ai.service.ChatNotificationService notifications) {
        this.notifications = notifications;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setContinuations(com.easyshell.server.ai.service.AiChatContinuationService continuations) {
        this.continuations = continuations;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    void setContinuationResumer(com.easyshell.server.ai.service.ContinuationResumer continuationResumer) {
        this.continuationResumer = continuationResumer;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setApprovalOutcomes(com.easyshell.server.ai.service.ChatApprovalOutcomeService approvalOutcomes) {
        this.approvalOutcomes = approvalOutcomes;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEventPublisher(ApplicationEventPublisher events) {
        this.events = events;
    }

    public DispatchConfirmationService(DispatchConfirmationRepository confirmations, TaskRepository tasks,
            TaskTargetSnapshotRepository snapshots, ScriptAccess scripts, HostIdentityService identities,
            HostAclService hosts, ClusterService clusters, TagService tags, CommandRiskEngine risks,
            SensitiveDataFilter filter, LiteUserAccess users, AuditLogService audit, ObjectMapper mapper,
            @Lazy TaskService dispatcher, DispatchConfirmationHmac signatures, jakarta.persistence.EntityManager entityManager,
            DispatchConfirmationFailureAudit failureAudit) {
        this.confirmations = confirmations; this.tasks = tasks; this.snapshots = snapshots;
        this.scripts = scripts; this.identities = identities; this.hosts = hosts; this.clusters = clusters;
        this.tags = tags; this.risks = risks; this.filter = filter; this.users = users;
        this.audit = audit; this.mapper = mapper; this.dispatcher = dispatcher;
        this.signatures = signatures;
        this.entityManager = entityManager;
        this.failureAudit = failureAudit;
    }

    @Transactional
    public Task submit(TaskCreateRequest request, Long actor, String source, String ip) {
        if (actor == null || actor <= 0) throw new BusinessException(403, "Dispatch identity is required");
        return submitIntent(request, actor, source, ip, DispatchProvenance.global(actor));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Task submitScheduled(ScheduledExecutionBinding.Locked locked) {
        var scope = locked.scope();
        if (locked.reportId() != null || !scope.matches(locked.schedule()))
            throw invalid("Scheduled occurrence evidence invalid");
        long actor = scope.intent().actor();
        return submitIntent(locked.request(), actor, ScheduledExecutionBinding.SOURCE, null,
                DispatchProvenance.global(actor), scope, null);
    }

    @Transactional
    public Task submitCollector(TaskCreateRequest request, long actor, AiToolContext context,
                                AiOpsCollectorApprovals.Scope collector) {
        if (collector == null || actor <= 0 || (context != null && context.userId() != actor)) {
            throw invalid("Collector scope required");
        }
        DispatchProvenance provenance;
        if (context == null) {
            provenance = DispatchProvenance.global(actor);
        } else {
            users.requireActive(actor);
            if (provenanceService == null) throw new BusinessException(409, "Dispatch source verifier unavailable");
            provenance = context.scope() instanceof AiToolContext.Hosts
                    ? provenanceService.captureSelected(ResourceScopes.selection(context), actor)
                    : provenanceService.capture(DispatchSource.chatSession(context.sessionId(), context.sourceIp()), actor,
                        ResourceScopes.isBound(context.scope()) ? ResourceScopes.parentProof(context.scope()) : null);
        }
        return submitIntent(request, actor, AiOpsCollectorApprovals.SOURCE, context == null ? null : context.sourceIp(),
                provenance, null, collector);
    }

    @Transactional
    public Task submit(TaskCreateRequest request, Long actor, String source, String ip,
                       DispatchSource dispatchSource, ResourceScope expectedScope) {
        if (dispatchSource == null || !Objects.equals(ip, dispatchSource.sourceIp()))
            throw new BusinessException(409, "Dispatch source mismatch");
        users.requireActive(actor);
        if (provenanceService == null) throw new BusinessException(409, "Dispatch source verifier unavailable");
        return submitIntent(request, actor, source, ip, provenanceService.capture(dispatchSource, actor, expectedScope));
    }

    @Transactional
    public Task submitSelected(TaskCreateRequest request, Long actor, String source, String ip,
            DispatchSource.Selection selection) {
        if (selection == null || !Objects.equals(ip, selection.source().sourceIp()))
            throw new BusinessException(409, "Dispatch source mismatch");
        users.requireActive(actor);
        if (provenanceService == null) throw new BusinessException(409, "Dispatch source verifier unavailable");
        return submitIntent(request, actor, source, ip, provenanceService.captureSelected(selection, actor));
    }

    private Task submitIntent(TaskCreateRequest request, Long actor, String source, String ip, DispatchProvenance provenance) {
        if (ScheduledExecutionBinding.SOURCE.equals(source)) throw invalid("Scheduled occurrence required");
        if (AiOpsCollectorApprovals.SOURCE.equals(source)) throw invalid("Collector scope required");
        return submitIntent(request, actor, source, ip, provenance, null, null);
    }

    private Task submitIntent(TaskCreateRequest request, Long actor, String source, String ip, DispatchProvenance provenance,
                              ScheduledExecutionBinding.Scope scope, AiOpsCollectorApprovals.Scope collector) {
        var user = users.requireActive(actor);
        String script = request.getScriptContent();
        String type = request.getScriptType() == null ? "shell" : request.getScriptType();
        if (request.getScriptId() != null) {
            if (script != null) throw new BusinessException(400, "Specify either scriptId or scriptContent");
            var stored = scripts.requireRead(actor, request.getScriptId());
            script = stored.getContent(); type = stored.getScriptType();
        }
        if (script == null || script.isBlank()) throw new BusinessException(400, "Script content is required");
        if (type == null || type.isBlank() || type.length() > 32) throw new BusinessException(400, "Invalid script type");
        if (request.getParameters() != null && !request.getParameters().isEmpty()) {
            if (!ScriptParameterUtils.findMissingParameters(script, request.getParameters()).isEmpty())
                throw new BusinessException(400, "Missing parameter values");
            script = ScriptParameterUtils.substituteParameters(script, request.getParameters());
        }
        var risk = risks.assessScript(script);
        if (risk.getOverallRisk() == RiskLevel.LOW && !AiOpsRepairService.SOURCE.equals(source)
                && !AiOpsCollectorApprovals.SOURCE.equals(source))
            throw new BusinessException(400, "Script does not require confirmation");
        if (risk.getOverallRisk() == RiskLevel.BANNED) throw new BusinessException(449, TaskService.SCRIPT_BLOCKED, "Script is blocked");
        var ids = new TreeSet<String>();
        List<TaskTargetSnapshot.Target> targets;
        if (provenance.source() != null) {
            if (provenanceService == null) throw new BusinessException(409, "Dispatch source verifier unavailable");
            // Source is locked before selectors/cluster parents and sorted host ledgers.
            targets = provenanceService.lockTargets(request, actor, provenance, clusters, tags, hosts);
            targets.forEach(t -> ids.add(t.agentId()));
        } else {
        if (request.getAgentIds() != null) ids.addAll(request.getAgentIds());
        if (request.getClusterIds() != null && !request.getClusterIds().isEmpty())
            ids.addAll(clusters.getAgentIdsByClusterIds(request.getClusterIds()));
        if (request.getTagIds() != null && !request.getTagIds().isEmpty())
            ids.addAll(tags.getAgentIdsByTagIds(request.getTagIds()));
        if (ids.isEmpty()) throw new BusinessException(400, "At least one agent must be specified");
        targets = new ArrayList<>();
        for (String id : ids) {
            var identity = identities.lock(id);
            if (!identity.active() || identity.generation() <= 0
                    || !hosts.isActiveGeneration(actor, id, identity.generation()))
                throw new BusinessException(403, "Host identity unavailable");
            targets.add(new TaskTargetSnapshot.Target(id, identity.generation()));
        }
        }
        int timeout = request.getTimeoutSeconds() == null ? 3600 : request.getTimeoutSeconds();
        if (timeout <= 0) throw new BusinessException(400, "Invalid timeout");
        if (scope != null && (!scope.snapshot().targets().equals(targets)
                || !scope.intent().interpreter().equals(type) || scope.intent().timeoutSeconds() != timeout))
            throw new BusinessException(409, "Scheduled confirmation scope changed");
        if (collector != null && !collector.targets().equals(targets)) throw invalid("Collector targets changed");
        Task pending = new Task();
        pending.setId("task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        pending.setName(request.getName()); pending.setScriptContent(script); pending.setScriptType(type);
        pending.setCreatedBy(actor); pending.setTimeoutSeconds(timeout); pending.setSource(source);
        pending.setStatus(6); pending.setApprovalStatus("pending"); pending.setRiskLevel(risk.getOverallRisk().name());
        pending.setSuccessCount(0); pending.setFailedCount(0);
        pending.setTotalCount(ids.size()); pending.setTargetAgentIds(json(ids));
        pending.setProvenanceJson(provenanceCodec.encode(provenance));
        tasks.save(pending);
        snapshots.create(new TaskTargetSnapshot(pending.getId(), targets));
        DispatchConfirmation c = new DispatchConfirmation();
        c.setId(UUID.randomUUID().toString()); c.setPendingTaskId(pending.getId());
        c.setSubmittedBy(actor); c.setSubmittedUsername(user.getUsername()); c.setSource(source);
        c.setScriptType(type); c.setFinalScript(script);
        // The existing HMAC covers this entire field. Equal scripts and hosts do not make slots interchangeable.
        c.setTargetsJson(json(collector != null ? collector : scope == null ? targets : scope));
        c.setScriptPreview(filter.filter(script)); c.setTimeoutSeconds(timeout);
        c.setRiskLevel(risk.getOverallRisk().name()); c.setStatus("pending");
        c.setCreatedAt(LocalDateTime.now().truncatedTo(ChronoUnit.MICROS));
        c.setExpiresAt(c.getCreatedAt().plusMinutes(15));
        c.setSignatureVersion(2); c.setProvenanceJson(provenanceCodec.encode(provenance));
        c.setIntentHmac(signatures.sign(c));
        confirmations.save(c);
        if (shellInvocations != null) shellInvocations.bindTask(provenance, actor, pending.getId(), true);
        audit.logSync(actor, user.getUsername(), "DISPATCH_CONFIRMATION_SUBMIT", "task", pending.getId(),
                "confirmation=" + c.getId() + ", risk=" + c.getRiskLevel(), ip, "pending");
        if (notifications != null && !AiOpsRepairService.SOURCE.equals(source))
            notifications.approvalPending(actor, null, pending.getId(), c.getId(), c.getRiskLevel(), ids.size());
        if (events != null) {
            // AFTER_COMMIT listener: backend auto-approve can act immediately without a poll.
            events.publishEvent(new DispatchConfirmationCreatedEvent(
                    pending.getId(), actor, c.getRiskLevel(), c.getSource()));
        }
        return pending;
    }

    private enum ApprovalMode {
        PERSONAL, FRONTEND, BACKEND, OPS_PLAN;

        RiskDecision input(Decision decision) {
            return switch (this) {
                case PERSONAL -> decision == Decision.ALWAYS ? RiskDecision.ALWAYS : RiskDecision.ONCE;
                case FRONTEND -> RiskDecision.AUTO_FRONTEND;
                case BACKEND -> RiskDecision.AUTO_BACKEND;
                case OPS_PLAN -> RiskDecision.AUTO_OPS_PLAN;
            };
        }
    }

    @Transactional
    public Task confirm(String pendingTaskId, Long actor) {
        return confirmDecision(pendingTaskId, actor, Decision.ONCE, ApprovalMode.PERSONAL);
    }

    @Transactional
    public Task confirm(String pendingTaskId, Long actor, Decision decision) {
        return confirmDecision(pendingTaskId, actor, decision == null ? Decision.ONCE : decision, ApprovalMode.PERSONAL);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Task confirmAutomatically(String pendingTaskId, Long actor, String sessionId, long version) {
        return confirmScoped(pendingTaskId, actor, sessionId, version, ApprovalMode.BACKEND);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Task confirmFromPage(String pendingTaskId, Long actor, String sessionId, long version) {
        return confirmScoped(pendingTaskId, actor, sessionId, version, ApprovalMode.FRONTEND);
    }

    private Task confirmScoped(String pendingTaskId, Long actor, String sessionId, long version, ApprovalMode mode) {
        return withPending(pendingTaskId, actor, "DISPATCH_CONFIRMATION_AUTO_APPROVE", (c, username) -> {
            if (scopedApprovals == null || continuations == null || !"ai_auto".equals(c.getSource())) {
                throw invalid("Confirmation requires a personal decision");
            }
            var signedTargets = requirePendingScript(c);
            scopedApprovals.requireDecision(c, provenance(c), signedTargets, continuations, mode.name(), sessionId, version);
            if (!risks.assessScript(c.getFinalScript()).getOverallRisk().name().equals(c.getRiskLevel())) {
                throw new BusinessException(409, "AUTO_APPROVE_RISK_CHANGED");
            }
            return confirmInTransaction(c, pendingTaskId, actor, username, Decision.ONCE, mode);
        });
    }

    private List<TaskTargetSnapshot.Target> requirePendingScript(DispatchConfirmation c) {
        if (c.getDecidedAt() != null || c.getDecidedBy() != null || c.getDispatchedTaskId() != null) {
            throw invalid("Confirmation requires a personal decision");
        }
        String id = c.getPendingTaskId();
        requireMatchingTask(c, tasks.findById(id).orElseThrow(() -> invalid("Pending task missing")));
        var signed = targets(c);
        var frozen = snapshots.findComplete(id).orElseThrow(() -> invalid("Pending targets missing"));
        if (signed.size() != frozen.targets().size() || !new HashSet<>(signed).equals(new HashSet<>(frozen.targets()))) {
            throw invalid("Pending targets changed");
        }
        return signed;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Task confirmForOpsPlan(String pendingTaskId, Long actor) {
        return confirmDecision(pendingTaskId, actor, Decision.ONCE, ApprovalMode.OPS_PLAN);
    }

    private Task confirmDecision(String pendingTaskId, Long actor, Decision decision, ApprovalMode mode) {
        return withPending(pendingTaskId, actor, "DISPATCH_CONFIRMATION_APPROVE",
                (c, username) -> confirmInTransaction(c, pendingTaskId, actor, username, decision, mode));
    }

    private <T> T withPending(String pendingTaskId, Long actor, String action, BiFunction<DispatchConfirmation, String, T> decide) {
        String username = users.requireActive(actor).getUsername();
        DispatchConfirmation c = null;
        try {
            c = confirmations.findByPendingTaskId(pendingTaskId)
                    .orElseThrow(() -> invalid("Confirmation evidence missing; resubmit the operation"));
            String scanTurn = null;
            if (ScheduledExecutionBinding.SOURCE.equals(c.getSource())) {
                // Reject replays without locking the consumed evidence needed by a concurrent send.
                // A second decision must not queue behind the winner and take its lock after commit.
                requirePending(c, actor);
                if (confirmations.tryLockScheduledDecision(c.getId(), pendingTaskId, c.getExpiresAt()).isEmpty())
                    throw new BusinessException(409, "Confirmation already decided or in progress");
            } else if (continuations != null) {
                requirePending(c, actor);
                scanTurn = continuations.lockTurnForWait(provenance(c).sessionId(), pendingTaskId, actor);
            }
            entityManager.refresh(c, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            if (!pendingTaskId.equals(c.getPendingTaskId())) throw invalid("Confirmation task changed");
            requirePending(c, actor);
            if (!c.getExpiresAt().isAfter(LocalDateTime.now()))
                throw new BusinessException(409, "Confirmation expired; resubmit the operation");
            if (!signatures.valid(c)) throw invalid("Confirmation intent invalid");
            if (scanTurn != null) {
                continuations.requireRiskDecision(scanTurn, provenance(c).sessionId(), pendingTaskId, actor);
            }
            return decide.apply(c, username);
        } catch (BusinessException e) {
            Runnable record = () -> failureAudit.record(actor, username, pendingTaskId, action, e.getCode());
            if (c != null && ScheduledExecutionBinding.SOURCE.equals(c.getSource())
                    && TransactionSynchronizationManager.isSynchronizationActive()) {
                // The failure audit uses REQUIRES_NEW. Release schedule and target locks first.
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) { record.run(); }
                });
            } else record.run();
            throw e;
        }
    }

    private static void requirePending(DispatchConfirmation c, Long actor) {
        if (!Objects.equals(c.getSubmittedBy(), actor)) throw new BusinessException(403, "Personal confirmation required");
        if (!"pending".equals(c.getStatus()) || c.getConsumedAt() != null)
            throw new BusinessException(409, "Confirmation already decided");
    }

    private Task confirmInTransaction(DispatchConfirmation c, String pendingTaskId, Long actor, String username,
                                      Decision decision, ApprovalMode mode) {
        ScheduledExecutionBinding.Locked occurrence = null;
        if (ScheduledExecutionBinding.SOURCE.equals(c.getSource())) {
            if (mode != ApprovalMode.PERSONAL || decision != Decision.ONCE || scheduled == null
                    || !pendingTaskId.equals(c.getPendingTaskId()) || !Integer.valueOf(2).equals(c.getSignatureVersion())
                    || !DispatchProvenance.global(actor).equals(provenance(c)))
                throw invalid("Scheduled confirmation requires a personal decision");
            occurrence = scheduled.waiting(c, scheduledScope(c));
        }
        boolean repair = AiOpsRepairService.SOURCE.equals(c.getSource());
        if (repair || (mode == ApprovalMode.PERSONAL && ("ai_auto".equals(c.getSource()) || "ai-chat".equals(c.getSource())))) {
            requirePendingScript(c);
        }
        if (mode == ApprovalMode.OPS_PLAN) {
            if ("ai_auto".equals(c.getSource())) {
                var proof = provenance(c);
                if (proof.incident() == null || !proof.allowedTargets().equals(requirePendingScript(c))) {
                    throw invalid("Pending incident targets changed");
                }
            }
            if (opsAutoApproval == null || !opsAutoApproval.allows(c, provenance(c).source())
                    || !risks.assessScript(c.getFinalScript()).getOverallRisk().name().equals(c.getRiskLevel())) {
                throw invalid("Confirmation requires a personal decision");
            }
            audit.logSync(actor, username, "DISPATCH_CONFIRMATION_AUTO_APPROVE", "task", pendingTaskId,
                    "risk=" + c.getRiskLevel() + ";mode=OPS_PLAN;source=" + c.getSource(), null, "success");
        }
        if (AiOpsCollectorApprovals.SOURCE.equals(c.getSource())) {
            if (collectorApprovals == null || decision != Decision.ONCE) throw invalid("Collector confirmation unavailable");
            return confirmCollector(c, actor, username, mode);
        }
        if (repair) {
            if (opsRepairs == null) throw invalid("Repair confirmation unavailable");
            opsRepairs.decide(pendingTaskId, actor, decision, c.getRiskLevel());
        } else if (decision == Decision.ALWAYS) {
            throw new BusinessException(400, "Always allow is only available for AI Ops repairs");
        }
        c.setStatus("approved"); c.setDecidedBy(actor); c.setDecidedAt(LocalDateTime.now());
        try {
            confirmations.saveAndFlush(c);
        } catch (ObjectOptimisticLockingFailureException conflict) {
            // The pessimistic read blocked on the winner, but this transaction's older
            // REPEATABLE READ snapshot can surface here as a stale @Version. Reject the
            // concurrent decision before any task/job is created; confirm() audits the 409.
            throw new BusinessException(409, "Confirmation already decided");
        }
        TaskCreateRequest request = new TaskCreateRequest();
        var pending = tasks.findById(pendingTaskId).orElseThrow(() -> invalid("Pending task missing"));
        if (occurrence != null) {
            requireMatchingTask(c, pending);
            TransactionSynchronizationManager.registerSynchronization(new ScheduledDecision(c.getId()));
        }
        request.setName(pending.getName()); request.setScriptContent(c.getFinalScript());
        request.setScriptType(c.getScriptType());
        request.setTimeoutSeconds(c.getTimeoutSeconds());
        request.setAgentIds(targets(c).stream().map(TaskTargetSnapshot.Target::agentId).toList());
        // Frozen content: never re-read a script, re-expand selectors, or substitute parameters here.
        DispatchProvenance provenance = provenance(c);
        // Legacy GLOBAL confirmations keep their original dispatch overload for compatibility.
        Supplier<Task> dispatch = () -> provenance.source() == null
                ? dispatcher.createAndDispatch(request, actor, DispatchAuthority.HUMAN_APPROVED, "dispatch_confirmation:" + c.getId())
                : dispatcher.createAndDispatch(request, actor, DispatchAuthority.HUMAN_APPROVED,
                    "dispatch_confirmation:" + c.getId(), provenance);
        Task executed = occurrence == null ? dispatch.get() : scheduled.dispatch(occurrence.scope(), dispatch);
        // Counter updates may use bulk SQL; return the persisted status, including all-offline failure.
        entityManager.flush();
        // save() merges assigned-ID tasks; the dispatcher may return its original detached
        // object. Counter bulk updates may also clear the persistence context.
        executed = tasks.findById(executed.getId()).orElseThrow(() -> invalid("Dispatched task missing"));
        entityManager.refresh(executed);
        executed.setSource(c.getSource()); executed.setRiskLevel(c.getRiskLevel());
        tasks.save(executed);
        if (occurrence != null) {
            var consumed = confirmations.lockById(c.getId()).orElseThrow(() -> invalid("Scheduled confirmation missing"));
            entityManager.refresh(consumed, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            if (consumed.getConsumedAt() == null || !executed.getId().equals(consumed.getDispatchedTaskId()))
                throw invalid("Scheduled confirmation was not consumed");
            scheduled.confirmed(occurrence, pendingTaskId, executed.getId());
        }
        pending.setApprovalStatus("approved"); pending.setStatus(0); pending.setFinishedAt(LocalDateTime.now());
        tasks.save(pending);
        audit.logSync(actor, username, "DISPATCH_CONFIRMATION_APPROVE", "task", pendingTaskId,
                "confirmation=" + c.getId() + ", dispatchedTask=" + executed.getId()
                        + (repair ? ", decision=" + decision : ""), null, "success");
        String answerJson = "{\"status\":\"DISPATCHED\",\"taskId\":\""
                + executed.getId() + "\",\"confirmationTaskId\":\"" + pendingTaskId + "\"}";
        resumeRiskAfterCommit(pendingTaskId, answerJson, actor, mode.input(decision));
        patchApprovalOutcome(pendingTaskId, answerJson);
        if (notifications != null) notifications.resolveRequest(c.getId());
        return executed;
    }

    private void requireMatchingTask(DispatchConfirmation c, Task pending) {
        entityManager.refresh(pending, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (!c.getPendingTaskId().equals(pending.getId()) || !Objects.equals(c.getSubmittedBy(), pending.getCreatedBy())
                || !Objects.equals(c.getSource(), pending.getSource())
                || !Integer.valueOf(6).equals(pending.getStatus()) || !"pending".equals(pending.getApprovalStatus())
                || pending.getStartedAt() != null || pending.getFinishedAt() != null
                || !Objects.equals(c.getRiskLevel(), pending.getRiskLevel())
                || !Objects.equals(c.getProvenanceJson(), pending.getProvenanceJson())
                || !Objects.equals(c.getFinalScript(), pending.getScriptContent())
                || !Objects.equals(c.getScriptType(), pending.getScriptType())
                || !Objects.equals(c.getTimeoutSeconds(), pending.getTimeoutSeconds())) {
            throw invalid("Pending task changed");
        }
    }

    private Task confirmCollector(DispatchConfirmation confirmation, long actor, String username, ApprovalMode mode) {
        long ruleId = collectorApprovals.confirm(confirmation, actor);
        String pendingTaskId = confirmation.getPendingTaskId();
        Task task = tasks.findById(pendingTaskId).orElseThrow(() -> invalid("Pending task missing"));
        requireMatchingTask(confirmation, task);
        confirmation.setApprovedCollectorRuleId(ruleId);
        confirmation.setStatus("approved");
        confirmation.setDecidedBy(actor);
        confirmation.setDecidedAt(LocalDateTime.now());
        confirmations.saveAndFlush(confirmation);
        task.setStatus(2);
        task.setApprovalStatus("approved");
        task.setFinishedAt(LocalDateTime.now());
        tasks.save(task);
        audit.logSync(actor, username, "DISPATCH_CONFIRMATION_APPROVE", "task", pendingTaskId,
                "confirmation=" + confirmation.getId() + ", recurringCollectorRule=" + ruleId, null, "success");
        String answer = json(Map.of("status", "COLLECTOR_APPROVED", "ruleId", ruleId, "confirmationTaskId", pendingTaskId));
        resumeRiskAfterCommit(pendingTaskId, answer, actor, mode.input(Decision.ONCE));
        patchApprovalOutcome(pendingTaskId, answer);
        if (notifications != null) notifications.resolveRequest(confirmation.getId());
        return task;
    }

    @Transactional
    public void reject(String pendingTaskId, Long actor) {
        withPending(pendingTaskId, actor, "DISPATCH_CONFIRMATION_REJECT", (c, username) -> {
            rejectInTransaction(c, pendingTaskId, actor, username);
            return null;
        });
    }

    /** Stop owns only the exact scan attempt. Lock in the same order as an approval decision. */
    @Transactional
    public boolean cancelScanApproval(String pendingTaskId, Long actor, String sessionId, String runId,
                                      boolean expired) {
        var c = confirmations.lockByPendingTaskId(pendingTaskId).orElse(null);
        var wait = continuations.lockedByWaitRef(pendingTaskId);
        if (wait == null || !"RISK_CONFIRMATION".equals(wait.waitKind())
                || !Objects.equals(actor, wait.userId()) || !Objects.equals(sessionId, wait.sessionId())
                || !Objects.equals(runId, wait.suspendedRunId())) return false;
        if (c != null && "pending".equals(c.getStatus())) {
            requirePending(c, actor);
            if (!"ai_auto".equals(c.getSource()) && !"ai-chat".equals(c.getSource()))
                throw invalid("Not a chat confirmation");
            if (!signatures.valid(c)) throw invalid("Confirmation intent invalid");
            DispatchSource source = provenance(c).source();
            if (source != null && (source.type() != DispatchSource.Type.CHAT_SESSION || !sessionId.equals(source.id())))
                throw invalid("Confirmation session mismatch");
        }
        // Retire the unique wait before reusing rejection bookkeeping. markRiskReady can only
        // transition WAITING, so it cannot enqueue a successor, even after a process restart.
        if (!continuations.finishScanWait(wait, expired)) return false;
        if (c != null && "pending".equals(c.getStatus()) && c.getExpiresAt().isAfter(LocalDateTime.now())) {
            rejectInTransaction(c, pendingTaskId, actor, c.getSubmittedUsername());
        }
        return true;
    }

    private void rejectInTransaction(DispatchConfirmation c, String pendingTaskId, Long actor, String username) {
        c.setStatus("rejected"); c.setDecidedBy(actor); c.setDecidedAt(LocalDateTime.now());
        try {
            confirmations.saveAndFlush(c);
        } catch (ObjectOptimisticLockingFailureException conflict) {
            // Same concurrent-decision boundary as confirm(); reject() audits the 409.
            throw new BusinessException(409, "Confirmation already decided");
        }
        var task = tasks.findById(pendingTaskId).orElseThrow(() -> invalid("Pending task missing"));
        task.setApprovalStatus("rejected"); task.setStatus(5); task.setFinishedAt(LocalDateTime.now());
        tasks.save(task);
        if (AiOpsRepairService.SOURCE.equals(c.getSource()) && opsRepairs != null)
            opsRepairs.closePending(pendingTaskId, "REJECTED");
        audit.logSync(actor, username, "DISPATCH_CONFIRMATION_REJECT", "task", pendingTaskId,
                "confirmation=" + c.getId(), null, "success");
        String answerJson = "{\"status\":\"REJECTED\",\"confirmationTaskId\":\""
                + pendingTaskId + "\"}";
        resumeRiskAfterCommit(pendingTaskId, answerJson, actor, RiskDecision.REJECTED);
        patchApprovalOutcome(pendingTaskId, answerJson);
        if (notifications != null) notifications.resolveRequest(c.getId());
    }

    /** Database-derived expiration survives restarts and never submits a dispatch. */
    @Scheduled(fixedDelay = 10000)
    @Transactional
    public void expirePending() {
        var candidates = confirmations.findTop100ByStatusAndExpiresAtLessThanEqualOrderByExpiresAtAsc("pending", LocalDateTime.now());
        for (var candidate : candidates.stream().sorted(Comparator.comparing(DispatchConfirmation::getId)).toList()) {
            var c = confirmations.lockById(candidate.getId()).orElse(null);
            if (c != null) entityManager.refresh(c, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            if (c == null || !"pending".equals(c.getStatus()) || c.getExpiresAt().isAfter(LocalDateTime.now())) continue;
            c.setStatus("expired");
            if (AiOpsRepairService.SOURCE.equals(c.getSource()) && opsRepairs != null)
                opsRepairs.closePending(c.getPendingTaskId(), "EXPIRED");
            tasks.findById(c.getPendingTaskId()).ifPresent(task -> {
                task.setApprovalStatus("expired"); task.setStatus(5); task.setFinishedAt(LocalDateTime.now()); tasks.save(task);
            });
            audit.logSync(c.getSubmittedBy(), c.getSubmittedUsername(), "DISPATCH_CONFIRMATION_EXPIRE", "task",
                    c.getPendingTaskId(), "confirmation=" + c.getId() + ", source=system_expiry", null, "expired");
            String answerJson = "{\"status\":\"EXPIRED\",\"confirmationTaskId\":\""
                    + c.getPendingTaskId() + "\"}";
            resumeRiskAfterCommit(c.getPendingTaskId(), answerJson, c.getSubmittedBy(), RiskDecision.EXPIRED);
            patchApprovalOutcome(c.getPendingTaskId(), answerJson);
            if (notifications != null) notifications.resolveRequest(c.getId());
        }
    }

    private void patchApprovalOutcome(String pendingTaskId, String answerJson) {
        if (approvalOutcomes != null) approvalOutcomes.patchPendingToolResult(pendingTaskId, answerJson);
    }

    /** Same transaction marks the suspended run READY; the new run starts only after commit. */
    private void resumeRiskAfterCommit(String pendingTaskId, String answerJson, long actor, RiskDecision decision) {
        var ready = continuations == null ? null : continuations.markRiskReady(pendingTaskId, answerJson, actor, decision);
        if (decision.automatic() && ready == null) throw new BusinessException(409, "AUTO_APPROVE_WAIT_CHANGED");
        if (ready == null || continuationResumer == null) return;
        String continuationId = ready.id();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { continuationResumer.tryResume(continuationId); }
            });
        } else {
            continuationResumer.tryResume(continuationId);
        }
    }

    @Transactional(readOnly = true)
    public TaskDetailVO.Confirmation summary(String pendingTaskId) {
        return confirmations.findByPendingTaskId(pendingTaskId)
                .filter(c -> Objects.equals(pendingTaskId, c.getPendingTaskId()))
                .map(c -> projectSummary(c, false, collectorReviews(List.of(c)).get(pendingTaskId))).orElse(null);
    }

    /** Display evidence only. A missing, ambiguous or unreadable row must not hide another task. */
    @Transactional(readOnly = true)
    public Map<String, TaskDetailVO.Confirmation> summaries(Collection<String> pendingTaskIds) {
        if (pendingTaskIds == null || pendingTaskIds.isEmpty()) return Map.of();
        var ids = pendingTaskIds.stream().filter(id -> id != null && !id.isBlank() && id.length() <= 64)
                .distinct().toList();
        var result = new LinkedHashMap<String, TaskDetailVO.Confirmation>();
        for (int start = 0; start < ids.size(); start += SUMMARY_BATCH_SIZE) {
            var batch = ids.subList(start, Math.min(start + SUMMARY_BATCH_SIZE, ids.size()));
            var byTask = new HashMap<String, DispatchConfirmation>();
            var ambiguous = new HashSet<String>();
            for (var row : confirmations.findByPendingTaskIdIn(batch)) {
                String key = row.getPendingTaskId();
                if (byTask.putIfAbsent(key, row) != null) ambiguous.add(key);
            }
            Map<String, TaskDetailVO.Collector> collectors;
            try {
                collectors = collectorReviews(byTask.values());
            } catch (BusinessException unavailable) {
                if (unavailable.getCode() == 503) return Map.of();
                throw unavailable;
            }
            // A case-insensitive database may also return rows for other spellings.
            for (String id : batch) {
                var row = byTask.get(id);
                if (row == null || ambiguous.contains(id)) continue;
                try {
                    var view = projectSummary(row, true, collectors.get(id));
                    if (view != null) result.put(id, view);
                } catch (BusinessException invalid) {
                    // Fail the whole projection before a signer outage can mark a joined snapshot rollback-only.
                    if (invalid.getCode() == 503) return Map.of();
                    if (invalid.getCode() != 449) throw invalid;
                }
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private Map<String, TaskDetailVO.Collector> collectorReviews(Collection<DispatchConfirmation> rows) {
        var pending = new HashMap<String, DispatchConfirmation>();
        for (var row : rows) {
            if (AiOpsCollectorApprovals.SOURCE.equals(row.getSource()) && "pending".equals(row.getStatus())) {
                pending.put(row.getPendingTaskId(), row);
            }
        }
        return pending.isEmpty() || collectorApprovals == null ? Map.of() : collectorApprovals.reviews(pending);
    }

    private TaskDetailVO.Confirmation projectSummary(DispatchConfirmation c, boolean skipMalformed,
                                                       TaskDetailVO.Collector collector) {
        String status = c.getConsumedAt() != null ? "confirmed" : c.getStatus();
        boolean expired = c.getExpiresAt() == null || !c.getExpiresAt().isAfter(LocalDateTime.now());
        boolean valid = signatures.valid(c);
        boolean confirmable = "pending".equals(status) && !expired && valid
                && (!AiOpsCollectorApprovals.SOURCE.equals(c.getSource()) || collector != null)
                && (!ScheduledExecutionBinding.SOURCE.equals(c.getSource()) || hasScheduledScope(c));
        if (!valid) status = "invalid";
        else if ("pending".equals(status) && expired) status = "expired";
        var signedTargets = valid ? targets(c) : null;
        if (skipMalformed && valid) {
            if (signedTargets == null || signedTargets.isEmpty() || c.getSubmittedBy() == null || c.getSubmittedBy() <= 0
                    || c.getTimeoutSeconds() == null || c.getTimeoutSeconds() <= 0 || c.getId().isBlank()
                    || status == null || status.isBlank()) return null;
            var agents = new HashSet<String>();
            for (var target : signedTargets) {
                if (target == null || !agents.add(target.agentId())) return null;
            }
        }
        var intent = valid ? new TaskDetailVO.SignedIntent(c.getProvenanceJson(), c.getRiskLevel()) : null;
        return new TaskDetailVO.Confirmation(c.getId(), status, c.getDispatchedTaskId(), c.getExpiresAt(), confirmable,
                valid ? c.getSubmittedBy() : null, signedTargets,
                valid ? c.getTimeoutSeconds() : null, valid ? c.getScriptPreview() : null,
                valid ? c.getSource() : null, confirmable ? collector : null, intent);
    }

    private record Prepared(String id, Object transactionMarker) implements PreparedEvidence { }
    // A previously approved row alone must never let a direct HUMAN_APPROVED call bypass wave admission.
    private record ScheduledDecision(String id) implements TransactionSynchronization { }

    @Override public DispatchAuthority supports() { return DispatchAuthority.HUMAN_APPROVED; }
    @Override public boolean acceptsEvidence(String ref) {
        return ref != null && ref.matches("dispatch_confirmation:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public PreparedEvidence prepare(String ref, Long actor) {
        if (!acceptsEvidence(ref)) return null;
        users.requireActive(actor);
        var c = confirmations.lockById(ref.substring("dispatch_confirmation:".length())).orElse(null);
        if (c != null) entityManager.refresh(c, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (!validApproved(c, actor)) return null;
        TransactionSynchronization marker = new TransactionSynchronization() { };
        TransactionSynchronizationManager.registerSynchronization(marker);
        return new Prepared(c.getId(), marker);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public String verifyAndConsume(PreparedEvidence prepared, String ref, DispatchContext context) {
        if (context == null || !(prepared instanceof Prepared p) || !acceptsEvidence(ref)
                || !ref.equals("dispatch_confirmation:" + p.id())
                || !TransactionSynchronizationManager.getSynchronizations().contains(p.transactionMarker())) return null;
        var c = confirmations.findById(p.id()).orElse(null);
        if (!validApproved(c, context.userId()) || !Objects.equals(c.getFinalScript(), context.scriptContent())
                || !Objects.equals(c.getScriptType(), context.scriptType())
                || !Objects.equals(c.getTimeoutSeconds(), context.timeoutSeconds())
                || !Objects.equals(provenance(c), context.provenance())
                || !new HashSet<>(targets(c)).equals(new HashSet<>(context.targets()))
                || context.taskId() == null || context.taskId().isBlank() || context.taskId().length() > 64) return null;
        if (AiOpsRepairService.SOURCE.equals(c.getSource())) {
            if (opsRepairs == null) return null;
            opsRepairs.consumeManual(c.getPendingTaskId(), context);
        }
        c.setConsumedAt(LocalDateTime.now()); c.setDispatchedTaskId(context.taskId());
        confirmations.saveAndFlush(c);
        return ref;
    }

    private boolean validApproved(DispatchConfirmation c, Long actor) {
        return c != null && !AiOpsCollectorApprovals.SOURCE.equals(c.getSource())
                && (!ScheduledExecutionBinding.SOURCE.equals(c.getSource())
                    || TransactionSynchronizationManager.getSynchronizations().contains(new ScheduledDecision(c.getId())))
                && Objects.equals(c.getSubmittedBy(), actor) && Objects.equals(c.getDecidedBy(), actor)
                && c.getDecidedAt() != null && "approved".equals(c.getStatus()) && c.getConsumedAt() == null
                && c.getDispatchedTaskId() == null && c.getExpiresAt().isAfter(LocalDateTime.now())
                && signatures.valid(c);
    }

    @Override public String verify(String ref, String script, Long actor) { return null; }

    private boolean hasScheduledScope(DispatchConfirmation c) {
        return c.getTargetsJson() != null && c.getTargetsJson().stripLeading().startsWith("{");
    }

    private ScheduledExecutionBinding.Scope scheduledScope(DispatchConfirmation c) {
        if (!hasScheduledScope(c)) throw invalid("Scheduled occurrence evidence missing");
        try {
            return mapper.readValue(c.getTargetsJson(), ScheduledExecutionBinding.Scope.class);
        } catch (Exception malformed) {
            throw invalid("Scheduled occurrence evidence invalid");
        }
    }

    private List<TaskTargetSnapshot.Target> targets(DispatchConfirmation c) {
        if (ScheduledExecutionBinding.SOURCE.equals(c.getSource()) && hasScheduledScope(c))
            return scheduledScope(c).snapshot().targets();
        try {
            if (AiOpsCollectorApprovals.SOURCE.equals(c.getSource()) && c.getTargetsJson().stripLeading().startsWith("{")) {
                return mapper.readValue(c.getTargetsJson(), AiOpsCollectorApprovals.Scope.class).targets();
            }
            return mapper.readValue(c.getTargetsJson(), new TypeReference<List<TaskTargetSnapshot.Target>>() { });
        } catch (Exception e) { throw invalid("Confirmation targets invalid"); }
    }

    private DispatchProvenance provenance(DispatchConfirmation c) {
        if (Integer.valueOf(1).equals(c.getSignatureVersion()) && c.getProvenanceJson() == null)
            return DispatchProvenance.global(c.getSubmittedBy());
        if (!Integer.valueOf(2).equals(c.getSignatureVersion())) throw invalid("Confirmation provenance invalid");
        try { return provenanceCodec.decode(c.getProvenanceJson()); }
        catch (RuntimeException invalid) { throw invalid("Confirmation provenance invalid"); }
    }
    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (Exception e) { throw invalid("Cannot encode confirmation intent"); }
    }
    private BusinessException invalid(String message) { return new BusinessException(449, message); }
}
