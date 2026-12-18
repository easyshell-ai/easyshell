package com.easyshell.server.service;

import com.easyshell.server.ai.ops.repair.AiOpsRepairService;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService.Decision;
import com.easyshell.server.ai.ops.AiOpsCollectorApprovals;
import com.easyshell.server.ai.ops.AiOpsAutoApproval;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Personal intent persistence. Only the TaskService chokepoint may consume this evidence. */
@Service
public class DispatchConfirmationService implements DispatchEvidenceVerifier {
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

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOpsAutoApproval(AiOpsAutoApproval opsAutoApproval) { this.opsAutoApproval = opsAutoApproval; }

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
            DispatchSource dispatchSource, List<ResourceScope> expectedProofs) {
        if (dispatchSource == null || !Objects.equals(ip, dispatchSource.sourceIp()))
            throw new BusinessException(409, "Dispatch source mismatch");
        users.requireActive(actor);
        if (provenanceService == null) throw new BusinessException(409, "Dispatch source verifier unavailable");
        return submitIntent(request, actor, source, ip, provenanceService.captureSelected(dispatchSource, actor, expectedProofs));
    }

    private Task submitIntent(TaskCreateRequest request, Long actor, String source, String ip, DispatchProvenance provenance) {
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
        c.setScriptType(type); c.setFinalScript(script); c.setTargetsJson(json(targets));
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

    private enum ApprovalMode { PERSONAL, ACCOUNT, OPS_PLAN }

    @Transactional
    public Task confirm(String pendingTaskId, Long actor) {
        return confirmDecision(pendingTaskId, actor, Decision.ONCE, ApprovalMode.PERSONAL);
    }

    @Transactional
    public Task confirm(String pendingTaskId, Long actor, Decision decision) {
        return confirmDecision(pendingTaskId, actor, decision == null ? Decision.ONCE : decision, ApprovalMode.PERSONAL);
    }

    @Transactional
    public Task confirmAutomatically(String pendingTaskId, Long actor) {
        return confirmDecision(pendingTaskId, actor, Decision.ONCE, ApprovalMode.ACCOUNT);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Task confirmForOpsPlan(String pendingTaskId, Long actor) {
        return confirmDecision(pendingTaskId, actor, Decision.ONCE, ApprovalMode.OPS_PLAN);
    }

    private Task confirmDecision(String pendingTaskId, Long actor, Decision decision, ApprovalMode mode) {
        var user = users.requireActive(actor);
        try {
            return confirmInTransaction(pendingTaskId, actor, user.getUsername(), decision, mode);
        } catch (BusinessException e) {
            failureAudit.record(actor, user.getUsername(), pendingTaskId, "DISPATCH_CONFIRMATION_APPROVE", e.getCode());
            throw e;
        }
    }

    private Task confirmInTransaction(String pendingTaskId, Long actor, String username, Decision decision, ApprovalMode mode) {
        var c = pending(pendingTaskId, actor);
        boolean repair = AiOpsRepairService.SOURCE.equals(c.getSource());
        if (mode == ApprovalMode.ACCOUNT && !"ai_auto".equals(c.getSource())) throw invalid("Confirmation requires a personal decision");
        if (mode == ApprovalMode.OPS_PLAN) {
            if (opsAutoApproval == null || !opsAutoApproval.allows(c, provenance(c).source())
                    || !risks.assessScript(c.getFinalScript()).getOverallRisk().name().equals(c.getRiskLevel())) {
                throw invalid("Confirmation requires a personal decision");
            }
            audit.logSync(actor, username, "DISPATCH_CONFIRMATION_AUTO_APPROVE", "task", pendingTaskId,
                    "risk=" + c.getRiskLevel() + ";mode=OPS_PLAN;source=" + c.getSource(), null, "success");
        }
        if (AiOpsCollectorApprovals.SOURCE.equals(c.getSource())) {
            if (collectorApprovals == null || decision != Decision.ONCE) throw invalid("Collector confirmation unavailable");
            return confirmCollector(c, actor, username);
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
        request.setName(pending.getName()); request.setScriptContent(c.getFinalScript());
        request.setScriptType(c.getScriptType());
        request.setTimeoutSeconds(c.getTimeoutSeconds());
        request.setAgentIds(targets(c).stream().map(TaskTargetSnapshot.Target::agentId).toList());
        // Frozen content: never re-read a script, re-expand selectors, or substitute parameters here.
        DispatchProvenance provenance = provenance(c);
        // Legacy GLOBAL confirmations keep their original dispatch overload for compatibility.
        Task executed = provenance.source() == null
                ? dispatcher.createAndDispatch(request, actor, DispatchAuthority.HUMAN_APPROVED, "dispatch_confirmation:" + c.getId())
                : dispatcher.createAndDispatch(request, actor, DispatchAuthority.HUMAN_APPROVED,
                    "dispatch_confirmation:" + c.getId(), provenance);
        // Counter updates may use bulk SQL; return the persisted status, including all-offline failure.
        entityManager.flush();
        // save() merges assigned-ID tasks; the dispatcher may return its original detached
        // object. Counter bulk updates may also clear the persistence context.
        executed = tasks.findById(executed.getId()).orElseThrow(() -> invalid("Dispatched task missing"));
        entityManager.refresh(executed);
        executed.setSource(c.getSource()); executed.setRiskLevel(c.getRiskLevel());
        tasks.save(executed);
        pending.setApprovalStatus("approved"); pending.setStatus(0); pending.setFinishedAt(LocalDateTime.now());
        tasks.save(pending);
        audit.logSync(actor, username, "DISPATCH_CONFIRMATION_APPROVE", "task", pendingTaskId,
                "confirmation=" + c.getId() + ", dispatchedTask=" + executed.getId()
                        + (repair ? ", decision=" + decision : ""), null, "success");
        String answerJson = "{\"status\":\"DISPATCHED\",\"taskId\":\""
                + executed.getId() + "\",\"confirmationTaskId\":\"" + pendingTaskId + "\"}";
        resumeRiskAfterCommit(pendingTaskId, answerJson);
        patchApprovalOutcome(pendingTaskId, answerJson);
        if (notifications != null) notifications.resolveRequest(c.getId());
        return executed;
    }

    private Task confirmCollector(DispatchConfirmation confirmation, long actor, String username) {
        long ruleId = collectorApprovals.confirm(confirmation, actor);
        confirmation.setStatus("approved");
        confirmation.setDecidedBy(actor);
        confirmation.setDecidedAt(LocalDateTime.now());
        confirmations.saveAndFlush(confirmation);
        String pendingTaskId = confirmation.getPendingTaskId();
        Task task = tasks.findById(pendingTaskId).orElseThrow(() -> invalid("Pending task missing"));
        task.setStatus(2);
        task.setApprovalStatus("approved");
        task.setFinishedAt(LocalDateTime.now());
        tasks.save(task);
        audit.logSync(actor, username, "DISPATCH_CONFIRMATION_APPROVE", "task", pendingTaskId,
                "confirmation=" + confirmation.getId() + ", recurringCollectorRule=" + ruleId, null, "success");
        String answer = json(Map.of("status", "COLLECTOR_APPROVED", "ruleId", ruleId, "confirmationTaskId", pendingTaskId));
        resumeRiskAfterCommit(pendingTaskId, answer);
        patchApprovalOutcome(pendingTaskId, answer);
        if (notifications != null) notifications.resolveRequest(confirmation.getId());
        return task;
    }

    @Transactional
    public void reject(String pendingTaskId, Long actor) {
        var user = users.requireActive(actor);
        try {
            rejectInTransaction(pendingTaskId, actor, user.getUsername());
        } catch (BusinessException e) {
            failureAudit.record(actor, user.getUsername(), pendingTaskId, "DISPATCH_CONFIRMATION_REJECT", e.getCode());
            throw e;
        }
    }

    private void rejectInTransaction(String pendingTaskId, Long actor, String username) {
        var c = pending(pendingTaskId, actor);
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
        resumeRiskAfterCommit(pendingTaskId, answerJson);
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
            resumeRiskAfterCommit(c.getPendingTaskId(), answerJson);
            patchApprovalOutcome(c.getPendingTaskId(), answerJson);
            if (notifications != null) notifications.resolveRequest(c.getId());
        }
    }

    private void patchApprovalOutcome(String pendingTaskId, String answerJson) {
        if (approvalOutcomes != null) approvalOutcomes.patchPendingToolResult(pendingTaskId, answerJson);
    }

    /** Same transaction marks the suspended run READY; the new run starts only after commit. */
    private void resumeRiskAfterCommit(String pendingTaskId, String answerJson) {
        if (continuations == null) return;
        var ready = continuations.markRiskReady(pendingTaskId, answerJson);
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

    private DispatchConfirmation pending(String taskId, Long actor) {
        var c = confirmations.lockByPendingTaskId(taskId)
                .orElseThrow(() -> invalid("Confirmation evidence missing; resubmit the operation"));
        entityManager.refresh(c, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (!Objects.equals(c.getSubmittedBy(), actor)) throw new BusinessException(403, "Personal confirmation required");
        if (!"pending".equals(c.getStatus()) || c.getConsumedAt() != null) throw new BusinessException(409, "Confirmation already decided");
        if (!c.getExpiresAt().isAfter(LocalDateTime.now())) throw new BusinessException(409, "Confirmation expired; resubmit the operation");
        if (!signatures.valid(c)) throw invalid("Confirmation intent invalid");
        return c;
    }

    @Transactional(readOnly = true)
    public com.easyshell.server.model.vo.TaskDetailVO.Confirmation summary(String pendingTaskId) {
        return confirmations.findByPendingTaskId(pendingTaskId).map(c -> {
            String status = c.getConsumedAt() != null ? "confirmed" : c.getStatus();
            boolean expired = c.getExpiresAt() == null || !c.getExpiresAt().isAfter(LocalDateTime.now());
            boolean valid = signatures.valid(c);
            boolean confirmable = "pending".equals(status) && !expired && valid;
            if (!valid) status = "invalid";
            else if ("pending".equals(status) && expired) status = "expired";
            return new com.easyshell.server.model.vo.TaskDetailVO.Confirmation(c.getId(), status,
                    c.getDispatchedTaskId(), c.getExpiresAt(), confirmable,
                    valid ? c.getSubmittedBy() : null, valid ? targets(c) : null,
                    valid ? c.getTimeoutSeconds() : null, valid ? c.getScriptPreview() : null);
        }).orElse(null);
    }

    private record Prepared(String id, Object transactionMarker) implements PreparedEvidence { }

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
                && Objects.equals(c.getSubmittedBy(), actor) && Objects.equals(c.getDecidedBy(), actor)
                && c.getDecidedAt() != null && "approved".equals(c.getStatus()) && c.getConsumedAt() == null
                && c.getDispatchedTaskId() == null && c.getExpiresAt().isAfter(LocalDateTime.now())
                && signatures.valid(c);
    }

    @Override public String verify(String ref, String script, Long actor) { return null; }

    private List<TaskTargetSnapshot.Target> targets(DispatchConfirmation c) {
        try {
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
