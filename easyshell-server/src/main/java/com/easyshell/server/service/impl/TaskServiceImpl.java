package com.easyshell.server.service.impl;

import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.service.ScheduledDispatchWaves;
import com.easyshell.server.ai.service.ShellInvocationService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.utils.ScriptParameterUtils;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.service.DispatchProvenanceService;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Script;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.beans.factory.annotation.Autowired;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TagService;
import com.easyshell.server.service.TaskDispatchQueue;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.service.TaskTrafficBudget;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.TaskLogWebSocketHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
public class TaskServiceImpl implements TaskService {

    /**
     * Maximum retained characters in a job's output column. A MEDIUMTEXT column
     * holds roughly 16 MB; 256K UTF-8 characters use at most about 1 MB with utf8mb4,
     * holding a useful log tail without approaching the column limit.
     */
    private static final int MAX_JOB_OUTPUT_LENGTH = 256 * 1024;

    private static final String NEWLINE = "\n";
    private static final int DEFAULT_TASK_TIMEOUT_SECONDS = 3600;
    private TaskDispatchQueue dispatchQueue = new TaskDispatchQueue(new TaskTrafficBudget(30), 1024, 12);

    private final TaskRepository taskRepository;
    private final JobRepository jobRepository;
    private final ScriptAccess scriptAccess;
    private final AgentRepository agentRepository;
    private final TaskCounterService taskCounterService;
    private final TaskLogWebSocketHandler logWebSocketHandler;
    private final AgentWebSocketHandler agentWebSocketHandler;
    private final ClusterService clusterService;
    private final TagService tagService;
    private final CommandRiskEngine riskEngine;
    private final AuditLogService auditLogService;
    private final HostAclService hostAclService;
    private final HostIdentityService hostIdentityService;
    private final TaskTargetSnapshotRepository targetSnapshots;
    /** Select an authority evidence verifier via supports(). Fail closed if no verifier supports the authority. */
    private final List<DispatchEvidenceVerifier> evidenceVerifiers;

    private DispatchConfirmationService confirmations;
    private LiteUserAccess liteUsers;
    private DispatchProvenanceService provenanceService;
    private final DispatchProvenanceCodec provenanceCodec = new DispatchProvenanceCodec();
    private com.easyshell.server.service.JobSendLedger sendLedger;
    private com.easyshell.server.service.JobLogBuffer jobLogBuffer;
    private ShellInvocationService shellInvocations;
    private AgentConnectionFence connectionFence;
    private com.easyshell.server.monitor.service.MonitorDispatchGuard monitorDispatch;
    private ScheduledDispatchWaves scheduledWaves;

    @Autowired(required = false)
    void setScheduledWaves(ScheduledDispatchWaves waves) { this.scheduledWaves = waves; }

    @Autowired(required = false)
    void setMonitorDispatch(com.easyshell.server.monitor.service.MonitorDispatchGuard guard) {
        this.monitorDispatch = guard;
    }

    @Autowired(required = false)
    void setDispatchQueue(TaskDispatchQueue dispatchQueue) { this.dispatchQueue = dispatchQueue; }

    @Autowired(required = false)
    void setConnectionFence(AgentConnectionFence connectionFence) { this.connectionFence = connectionFence; }

    @Autowired(required = false)
    void setShellInvocations(ShellInvocationService shellInvocations) { this.shellInvocations = shellInvocations; }

    @Autowired
    void setSendLedger(com.easyshell.server.service.JobSendLedger sendLedger) { this.sendLedger = sendLedger; }

    @Autowired(required = false)
    void setJobLogBuffer(com.easyshell.server.service.JobLogBuffer jobLogBuffer) { this.jobLogBuffer = jobLogBuffer; }

    @Autowired(required = false)
    void setProvenanceService(DispatchProvenanceService provenanceService) { this.provenanceService = provenanceService; }

    @Override
    @Transactional
    public Task createAndDispatchSelected(TaskCreateRequest request, Long actor, DispatchSource.Selection selection) {
        liteUsers.requireActive(actor);
        return dispatch(request, actor, null, null, sourceVerifier().captureSelected(selection, actor));
    }

    @Override
    public Task submitForConfirmationSelected(TaskCreateRequest request, Long actor, String source, String ip,
            DispatchSource.Selection selection) {
        return confirmations.submitSelected(request, actor, source, ip, selection);
    }

    private DispatchProvenanceService sourceVerifier() {
        if (provenanceService == null) throw new BusinessException(409, "Dispatch source verifier unavailable");
        return provenanceService;
    }

    @Override
    @Transactional
    public Task createAndDispatch(TaskCreateRequest request, Long actor, DispatchSource source, ResourceScope expectedScope) {
        liteUsers.requireActive(actor);
        var provenance = sourceVerifier().capture(source, actor, expectedScope);
        return dispatch(request, actor, null, null, provenance);
    }

    @Override
    public Task submitForConfirmation(TaskCreateRequest request, Long actor, String source, String ip,
            DispatchSource dispatchSource, ResourceScope expectedScope) {
        return confirmations.submit(request, actor, source, ip, dispatchSource, expectedScope);
    }

    @Override
    @Transactional
    public Task createAndDispatch(TaskCreateRequest request, Long actor, DispatchAuthority authority,
            String evidenceRef, DispatchProvenance provenance) {
        if (evidenceRef == null || provenance == null
                || !((authority == DispatchAuthority.HUMAN_APPROVED && evidenceRef.startsWith("dispatch_confirmation:"))
                    || (authority == DispatchAuthority.AI_OPS_REUSE && evidenceRef.startsWith("ai_ops_repair:"))))
            throw new BusinessException(449, "Invalid frozen dispatch evidence");
        return dispatch(request, actor, authority, evidenceRef, provenance);
    }

    @Autowired
    void setConfirmationDependencies(@Lazy DispatchConfirmationService confirmations, LiteUserAccess liteUsers) {
        this.confirmations = confirmations;
        this.liteUsers = liteUsers;
    }

    @Override
    public Task submitForConfirmation(TaskCreateRequest request, Long actor, String source, String ip) {
        return confirmations.submit(request, actor, source, ip);
    }

    @Override
    public Task confirmExecution(String pendingTaskId, Long actor) {
        return confirmations.confirm(pendingTaskId, actor);
    }

    @Override
    public Task confirmExecution(String pendingTaskId, Long actor,
            com.easyshell.server.ai.ops.repair.AiOpsRepairService.Decision decision) {
        return confirmations.confirm(pendingTaskId, actor, decision);
    }

    @Override
    public void rejectExecution(String pendingTaskId, Long actor) {
        confirmations.reject(pendingTaskId, actor);
    }

    @Override
    public TaskDetailVO.Confirmation confirmationSummary(String pendingTaskId) {
        return confirmations.summary(pendingTaskId);
    }

    @Override
    public Map<String, TaskDetailVO.Confirmation> confirmationSummaries(Collection<String> pendingTaskIds) {
        return confirmations.summaries(pendingTaskIds);
    }

    public TaskServiceImpl(
            TaskRepository taskRepository,
            JobRepository jobRepository,
            ScriptAccess scriptAccess,
            AgentRepository agentRepository,
            TaskCounterService taskCounterService,
            TaskLogWebSocketHandler logWebSocketHandler,
            @Lazy AgentWebSocketHandler agentWebSocketHandler,
            @Lazy ClusterService clusterService,
            @Lazy TagService tagService,
            CommandRiskEngine riskEngine,
            AuditLogService auditLogService,
            List<DispatchEvidenceVerifier> evidenceVerifiers, HostAclService hostAclService,
            HostIdentityService hostIdentityService, TaskTargetSnapshotRepository targetSnapshots) {
        this.taskRepository = taskRepository;
        this.jobRepository = jobRepository;
        this.scriptAccess = scriptAccess;
        this.agentRepository = agentRepository;
        this.taskCounterService = taskCounterService;
        this.logWebSocketHandler = logWebSocketHandler;
        this.agentWebSocketHandler = agentWebSocketHandler;
        this.clusterService = clusterService;
        this.tagService = tagService;
        this.riskEngine = riskEngine;
        this.auditLogService = auditLogService;
        this.evidenceVerifiers = evidenceVerifiers;
        this.hostAclService = hostAclService;
        this.hostIdentityService = hostIdentityService;
        this.targetSnapshots = targetSnapshots;
    }

    @Override
    @Transactional
    public Task createAndDispatch(TaskCreateRequest request, Long userId) {
        // A caller without dispatch authority, including the controller and AI tools, may submit only LOW-risk tasks.
        return createAndDispatch(request, userId, (DispatchAuthority) null, null);
    }

    /**
     * Display-only preparation: resolve the library script, fill parameters and assess risk.
     * This method makes no dispatch decision and never consumes an approval; the unique gate
     * remains in {@link #createAndDispatch}.
     */
    @Override
    @Transactional(readOnly = true)
    public com.easyshell.server.service.TaskPreparation prepare(TaskCreateRequest request, Long actor) {
        if (actor == null || actor <= 0) throw new BusinessException(403, "Dispatch identity is required");
        String scriptContent = request.getScriptContent();
        if (request.getScriptId() != null) {
            Script script = scriptAccess.requireRead(actor, request.getScriptId());
            if (scriptContent != null) {
                throw new BusinessException(400, "Specify either scriptId or scriptContent");
            }
            scriptContent = script.getContent();
            request.setScriptType(script.getScriptType());
        }

        if (scriptContent != null && request.getParameters() != null && !request.getParameters().isEmpty()) {
            Set<String> missing = ScriptParameterUtils.findMissingParameters(scriptContent, request.getParameters());
            if (!missing.isEmpty()) {
                throw new BusinessException(400, "Missing parameter values: " + String.join(", ", missing));
            }
            scriptContent = ScriptParameterUtils.substituteParameters(scriptContent, request.getParameters());
            request.setScriptContent(scriptContent);
            request.setScriptId(null);
            request.setParameters(null);
        }

        RiskAssessment risk = scriptContent == null || scriptContent.isBlank()
                ? null : riskEngine.assessScript(scriptContent);
        return new com.easyshell.server.service.TaskPreparation(request, risk);
    }

    @Override
    @Transactional
    public Task createAndDispatch(TaskCreateRequest request, Long userId,
                                  DispatchAuthority authority, String evidenceRef) {
        if (userId == null || userId <= 0) throw new BusinessException(403, "Dispatch identity is required");
        return dispatch(request, userId, authority, evidenceRef, DispatchProvenance.global(userId));
    }

    private Task dispatch(TaskCreateRequest request, Long userId, DispatchAuthority authority, String evidenceRef,
                          DispatchProvenance provenance) {
        if (userId == null) {
            throw new BusinessException(403, "Dispatch identity is required");
        }
        liteUsers.requireActive(userId);
        ScriptResolution script = resolveScriptContent(request, userId);
        VerifiedEvidence evidence = verifyEvidence(authority, evidenceRef, userId, provenance);
        LockedTargets lockedTargets = lockTargetsInOrder(request, userId, provenance);

        String taskId = "task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        int effectiveTimeout = request.getTimeoutSeconds() != null
                ? request.getTimeoutSeconds() : DEFAULT_TASK_TIMEOUT_SECONDS;
        if (effectiveTimeout <= 0 || script.type() == null || script.type().isBlank()
                || script.type().length() > 32) {
            throw new BusinessException(400, "Invalid dispatch interpreter or timeout");
        }
        var reservation = dispatchQueue.reserve(lockedTargets.targets().size());

        // Run the sole risk gate after locking and authorizing all target generations and before writing any task rows.
        DispatchEvidenceVerifier.DispatchContext context = new DispatchEvidenceVerifier.DispatchContext(
                script.content(), userId, lockedTargets.targets(), effectiveTimeout, taskId, script.type(), provenance);
        enforceRiskGate(script.content(), userId, authority, evidenceRef,
                evidence.verifier(), evidence.prepared(), context);

        boolean repairReuse = authority == DispatchAuthority.AI_OPS_REUSE;
        boolean scheduled = scheduledWaves != null && scheduledWaves.submitting();
        PersistedJobs persisted = persistJobs(taskId, request, userId, script, lockedTargets,
                effectiveTimeout, provenance, authority, scheduled);
        if ((authority == null || repairReuse) && shellInvocations != null) {
            shellInvocations.bindTask(provenance, userId, taskId, false);
        }
        if (authority == DispatchAuthority.MONITOR_PROBE) {
            if (monitorDispatch == null) throw new BusinessException(449, "Monitor dispatch guard unavailable");
            // The JDBC binding references the Task written by JPA in this transaction.
            taskRepository.flush();
            monitorDispatch.bind(taskId, evidenceRef);
        }
        if (scheduled) {
            taskRepository.flush();
            scheduledWaves.stage(persisted.task(), authority, evidenceRef, lockedTargets.targets(),
                    persisted.postCommitDispatches(), reservation);
        } else {
            reservation.stage(persisted.postCommitDispatches());
        }
        return persisted.task();
    }

    /** Resolve scriptId or scriptContent and substitute parameters to produce the final script and interpreter. */
    private ScriptResolution resolveScriptContent(TaskCreateRequest request, Long userId) {
        String scriptContent = request.getScriptContent();
        String scriptType = request.getScriptType() == null ? "shell" : request.getScriptType();

        if (request.getScriptId() != null) {
            Script script = scriptAccess.requireRead(userId, request.getScriptId());
            if (scriptContent != null) {
                throw new BusinessException(400, "Specify either scriptId or scriptContent");
            }
            scriptContent = script.getContent();
            scriptType = script.getScriptType();
        }

        if (scriptContent == null || scriptContent.isBlank()) {
            throw new BusinessException(400, "Script content is required");
        }

        if (request.getParameters() != null && !request.getParameters().isEmpty()) {
            Set<String> missing = ScriptParameterUtils.findMissingParameters(scriptContent, request.getParameters());
            if (!missing.isEmpty()) {
                throw new BusinessException(400, "Missing parameter values: " + String.join(", ", missing));
            }
            scriptContent = ScriptParameterUtils.substituteParameters(scriptContent, request.getParameters());
        }
        return new ScriptResolution(scriptContent, scriptType);
    }

    /** Prepare authority evidence and recheck the source. Acquire evidence and source locks before cluster and ledger locks. */
    private VerifiedEvidence verifyEvidence(DispatchAuthority authority, String evidenceRef, Long userId,
                                            DispatchProvenance provenance) {
        DispatchEvidenceVerifier preparedVerifier = null;
        DispatchEvidenceVerifier.PreparedEvidence preparedEvidence = null;
        if (authority == DispatchAuthority.HUMAN_APPROVED || authority == DispatchAuthority.AI_OPS_REUSE) {
            for (DispatchEvidenceVerifier verifier : evidenceVerifiers) {
                if (verifier.supports() == authority && verifier.acceptsEvidence(evidenceRef)) {
                    if (preparedVerifier != null) throw new BusinessException(449, "Invalid dispatch evidence");
                    preparedVerifier = verifier;
                }
            }
            if (preparedVerifier == null || (preparedEvidence = preparedVerifier.prepare(evidenceRef, userId)) == null)
                throw new BusinessException(449, "Invalid dispatch evidence");
        }
        if (provenance.source() != null) sourceVerifier().revalidateSource(provenance, userId);
        return new VerifiedEvidence(preparedVerifier, preparedEvidence);
    }

    /** Lock target generations and capture a snapshot ordered by agentId. ProvenanceService resolves targets for source-backed dispatch. */
    private LockedTargets lockTargetsInOrder(TaskCreateRequest request, Long userId,
                                             DispatchProvenance provenance) {
        Set<String> resolvedAgentIds = new LinkedHashSet<>();
        List<TaskTargetSnapshot.Target> targets;
        if (provenance.source() != null) {
            targets = sourceVerifier().lockTargets(request, userId, provenance, clusterService, tagService, hostAclService);
            targets.forEach(t -> resolvedAgentIds.add(t.agentId()));
        } else {
            if (request.getAgentIds() != null) {
                resolvedAgentIds.addAll(request.getAgentIds());
            }
            if (request.getClusterIds() != null && !request.getClusterIds().isEmpty()) {
                resolvedAgentIds.addAll(clusterService.getAgentIdsByClusterIds(request.getClusterIds()));
            }
            if (request.getTagIds() != null && !request.getTagIds().isEmpty()) {
                resolvedAgentIds.addAll(tagService.getAgentIdsByTagIds(request.getTagIds()));
            }

            if (resolvedAgentIds.isEmpty()) {
                throw new BusinessException(400,
                        "At least one agent must be specified (via agentIds, clusterIds, or tagIds)");
            }

            targets = new ArrayList<>();
            for (String agentId : resolvedAgentIds.stream().sorted().toList()) {
                var identity = hostIdentityService.lock(agentId);
                if (!identity.active() || identity.generation() <= 0 || !agentRepository.existsById(agentId)
                        || !hostAclService.isActiveGeneration(userId, agentId, identity.generation())) {
                    throw new BusinessException(403, "Host execute permission required");
                }
                targets.add(new TaskTargetSnapshot.Target(agentId, identity.generation()));
            }
        }
        return new LockedTargets(resolvedAgentIds, targets);
    }

    /** Persist the task, target snapshot, and jobs. Prepare failed job records and afterCommit dispatch actions together. */
    private PersistedJobs persistJobs(String taskId, TaskCreateRequest request, Long userId,
                                      ScriptResolution script, LockedTargets lockedTargets,
                                      int effectiveTimeout, DispatchProvenance provenance, DispatchAuthority authority,
                                      boolean scheduled) {
        Task task = new Task();
        task.setId(taskId);
        task.setName(request.getName());
        task.setScriptId(request.getScriptId());
        task.setScriptContent(script.content());
        task.setScriptType(script.type());
        task.setTimeoutSeconds(effectiveTimeout);
        task.setStatus(1);
        task.setTotalCount(lockedTargets.agentIds().size());
        task.setSuccessCount(0);
        task.setFailedCount(0);
        task.setCreatedBy(userId);
        if (scheduled) {
            task.setSource(ScheduledDispatchWaves.SOURCE);
        } else if (authority == DispatchAuthority.AI_OPS_REUSE) {
            task.setSource(com.easyshell.server.ai.ops.repair.AiOpsRepairService.SOURCE);
        } else if (authority == DispatchAuthority.MONITOR_PROBE) {
            task.setSource(com.easyshell.server.monitor.service.MonitorDispatchGuard.SOURCE);
        }
        task.setProvenanceJson(provenanceCodec.encode(provenance));
        task.setStartedAt(LocalDateTime.now());
        taskRepository.save(task);
        targetSnapshots.create(new TaskTargetSnapshot(task.getId(), lockedTargets.targets()));

        // Collect dispatch actions to execute AFTER transaction commits
        // This prevents the race condition where fast agents return results
        // before the creating transaction is visible to other threads
        List<TaskDispatchQueue.Dispatch> postCommitDispatches = new ArrayList<>();

        for (TaskTargetSnapshot.Target target : lockedTargets.targets()) {
            String agentId = target.agentId();
            Agent agent = agentRepository.findById(agentId).orElse(null);
            if (agent == null) {
                log.warn("Skipping unknown agent: {}", agentId);
                saveFailedJob(task, target, false, "Agent not found");
                taskCounterService.applyJobResult(task.getId(), 3);
                continue;
            }
            // Check both DB status AND WebSocket connectivity.
            // Agent may be marked offline by heartbeat monitor but still have active WebSocket.
            if (agent.getStatus() == 0 && !agentWebSocketHandler.isAgentConnected(agentId)) {
                log.warn("Skipping offline agent (no DB status, no WebSocket): {}", agentId);
                saveFailedJob(task, target, false, "Agent is offline or not found");
                taskCounterService.applyJobResult(task.getId(), 3);
                continue;
            }

            Job job = new Job();
            job.setId("job_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            job.setTaskId(task.getId());
            job.setAgentId(agentId);
            job.setTargetGeneration(target.generation());
            // Provenance fences the target, independent of the authentication mechanism.
            job.setBoundRequired(false);
            job.setStatus(0);
            jobRepository.save(job);

            postCommitDispatches.add(new TaskDispatchQueue.Dispatch(job.getId(), effectiveTimeout,
                    () -> dispatchCommitted(job, target, userId, script.content(), effectiveTimeout, scheduled),
                    () -> taskCounterService.failPendingDispatch(job, 4, "Task waited too long for dispatch")));
        }

        // Do not recalculate task status here. Each failed job already updates the counters atomically,
        // and the last failure can finalize the task. If a job was dispatched, keep waiting for its result.
        return new PersistedJobs(task, postCommitDispatches);
    }

    private boolean dispatchCommitted(Job job, TaskTargetSnapshot.Target target, Long userId, String script,
                                      int timeout, boolean scheduled) {
        var window = new TaskDispatchQueue.ClaimWindow();
        String host = target.agentId();
        while (true) {
            boolean authorized;
            try {
                authorized = hostAclService.isActiveGeneration(userId, host, target.generation());
            } catch (Exception e) {
                log.warn("Host ACL check failed before dispatch for job {}", job.getId(), e);
                authorized = false;
            }
            if (!authorized) {
                taskCounterService.failPendingDispatch(job, 3, "Host execute permission unavailable or revoked");
                return false;
            }
            var dispatch = agentWebSocketHandler.dispatchJobDetailed(host, job, script, timeout,
                    target.generation(), job.isBoundRequired());
            if (dispatch == null || dispatch.outcome() == AgentWebSocketHandler.DispatchOutcome.UNKNOWN) {
                // Unresolved transport or lost commit acknowledgement cannot be counted as failure.
                if (sendLedger == null) return true;
                sendLedger.unknown(job.getId());
                return sendLedger.hasAttempt(job.getId());
            }
            if (dispatch.outcome() == AgentWebSocketHandler.DispatchOutcome.SENT) return true;
            if (dispatch.outcome() == AgentWebSocketHandler.DispatchOutcome.NOT_SENT
                    && connectionFence != null && !connectionFence.heldByCurrentThread()) {
                if (scheduled && dispatch.failure() == AgentWebSocketHandler.DispatchFailure.CLAIM_REJECTED
                        && scheduledWaves.deferScheduleClaim(job.getId())) return false;
                // Both selected-host operations and dedicated repairs lock the original admission in the ledger.
                if (!scheduled && dispatch.failure() == AgentWebSocketHandler.DispatchFailure.OPS_ADMISSION_BUSY
                        && window.defer()) continue;
            }
            log.warn("Agent {} dispatch rejected ({}), marking job {} as failed", host, dispatch.failure(), job.getId());
            taskCounterService.failPendingDispatch(job, 3, dispatchFailureOutput(host, dispatch));
            return false;
        }
    }

    /**
     * Authoritative dispatch risk check (B1-b).
     * <ul>
     *   <li>Without an authority, any risk other than LOW returns 449.</li>
     *   <li>Workflow and non-human authorities cannot authorize BANNED commands.
     *       Validate evidence before authorizing other requests; invalid evidence returns 449.
     *       Audit authority, evidence, risk, and matched patterns synchronously, without the original script.</li>
     * </ul>
     * Use the same risk engine and rendered script as TaskController's preflight check,
     * so rechecking an already cleared LOW script gives the same result.
     */
    private void enforceRiskGate(String scriptContent, Long userId,
                                 DispatchAuthority authority, String evidenceRef,
                                 DispatchEvidenceVerifier preparedVerifier,
                                 DispatchEvidenceVerifier.PreparedEvidence preparedEvidence,
                                 DispatchEvidenceVerifier.DispatchContext context) {
        RiskAssessment risk = riskEngine.assessScript(scriptContent);

        if (risk.getOverallRisk() == RiskLevel.BANNED) {
            log.warn("Blocked banned script dispatch: authority={}", authority);
            throw new BusinessException(449, SCRIPT_BLOCKED, "Script is blocked");
        }
        if (authority == null) {
            if (risk.getOverallRisk() != RiskLevel.LOW) {
                log.warn("Blocked dispatch at chokepoint: risk={}", risk.getOverallRisk());
                throw new BusinessException(449, CONFIRMATION_REQUIRED, "需人工确认");
            }
            return;
        }

        if (authority == DispatchAuthority.AI_OPS_REUSE && risk.getOverallRisk() == RiskLevel.HIGH) {
            throw new BusinessException(449, "Current risk requires a personal confirmation");
        }

        // Authority declares the intended authorization path. Verify evidence against the script, task, and user before allowing dispatch.
        String evidence = preparedVerifier != null
                ? preparedVerifier.verifyAndConsume(preparedEvidence, evidenceRef, context)
                : verifyDispatchEvidence(authority, evidenceRef, context);
        if (evidence == null) {
            log.warn("Blocked dispatch: authority={} evidence verification failed", authority);
            throw new BusinessException(449, "派发授权证据不成立，已拒绝派发");
        }

        // Audit an authorized exemption with its authority, evidence, risk, and matched patterns. Omit the original script.
        String actorName = liteUsers.requireActive(userId).getUsername();
        auditLogService.logSync(userId, actorName, "SCRIPT_DISPATCH", "task", context.taskId(),
                "authority=" + authority + ", evidence=" + evidence
                        + ", risk=" + risk.getOverallRisk(),
                null, "success");
    }

    /**
     * Legacy verification is only for non-human server authorities. Human confirmation always
     * requires the prepared, complete dispatch context and atomic consumption above.
     * Workflow evidence uses {@code workflow_approval:<runId>:<id>} (§6.3.3) and is checked
     * by its registered {@link DispatchEvidenceVerifier}. Monitor probes also verify that
     * the actual target snapshot matches the authorized probe.
     */
    private String verifyDispatchEvidence(DispatchAuthority authority, String evidenceRef,
                                          DispatchEvidenceVerifier.DispatchContext context) {
        if (authority == DispatchAuthority.HUMAN_APPROVED || authority == DispatchAuthority.AI_OPS_REUSE) {
            return null;
        }
        for (DispatchEvidenceVerifier verifier : evidenceVerifiers) {
            if (verifier.supports() == authority) {
                return authority == DispatchAuthority.MONITOR_PROBE
                        ? verifier.verifyAndConsume(null, evidenceRef, context)
                        : verifier.verify(evidenceRef, context.scriptContent(), context.userId());
            }
        }
        return null;
    }

    @Override
    public TaskDetailVO getTaskDetail(String taskId) {
        Task task = taskRepository.findById(taskId)
                .orElseThrow(() -> new BusinessException(404, "Task not found"));
        List<Job> jobs = jobRepository.findByTaskId(taskId);
        return TaskDetailVO.builder().task(task).jobs(jobs)
                .confirmation(confirmations.summary(taskId)).build();
    }

    @Override
    public List<Task> listTasks() {
        return taskRepository.findAllByOrderByCreatedAtDesc();
    }

    @Override
    public List<Task> listTasks(Long createdBy) {
        return taskRepository.findByCreatedByOrderByCreatedAtDesc(createdBy);
    }

    @Override
    public Page<Task> listTasks(Integer status, Pageable pageable) {
        if (status != null) {
            return taskRepository.findByStatusOrderByCreatedAtDesc(status, pageable);
        }
        return taskRepository.findAllByOrderByCreatedAtDesc(pageable);
    }

    @Override
    public Page<Task> listTasksByUser(Long createdBy, Pageable pageable) {
        return taskRepository.findByCreatedByOrderByCreatedAtDesc(createdBy, pageable);
    }

    @Override
    public Page<Task> listTasksByUser(Integer status, Long createdBy, Pageable pageable) {
        return taskRepository.findByStatusAndCreatedByOrderByCreatedAtDesc(status, createdBy, pageable);
    }

    @Override
    public void reportJobResult(JobResultRequest request, String agentId) {
        // The HTTP protocol authenticates and locks identity before independent job/task mutation.
        // Rejected evidence must never fall through to the historical unbound writer.
        if (sendLedger == null) throw new BusinessException(503, "Job result protocol unavailable");
        sendLedger.resultHttp(request, agentId);
    }

    @Override
    @Transactional
    public void appendJobLog(String jobId, String logLine, String agentId) {
        var route = jobRepository.findLogRouteById(jobId).orElse(null);
        if (route == null) return;

        if (agentId != null && !agentId.equals(route.getAgentId())) {
            log.warn("Ignoring log for job {} submitted by agent {} (job belongs to {})",
                    jobId, agentId, route.getAgentId());
            return;
        }

        // Append output in one UPDATE instead of reading, concatenating, and writing it back.
        // The row lock serializes concurrent log lines for the same job. Keep only the tail above MAX_JOB_OUTPUT_LENGTH
        // to stay within MEDIUMTEXT. The transaction preserves the boundary before the WebSocket update.
        if (jobLogBuffer == null || !jobLogBuffer.isEnabled()) {
            int appended = jobRepository.appendOutputAtomically(jobId, logLine, NEWLINE, MAX_JOB_OUTPUT_LENGTH);
            if (appended == 0) {
                log.warn("Job {} disappeared while appending log, dropping line", jobId);
                return;
            }
        } else {
            jobLogBuffer.append(jobId, logLine);
        }

        Runnable publish = () -> logWebSocketHandler.sendLog(route.getTaskId(), jobId, logLine);
        // A slow browser subscriber must not hold the Agent's JDBC identity lock.
        if (connectionFence != null && connectionFence.heldByCurrentThread()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    connectionFence.afterRelease(publish);
                }
            });
        } else {
            publish.run();
        }
    }

    private Job saveFailedJob(Task task, TaskTargetSnapshot.Target target, boolean bound, String reason) {
        Job failedJob = new Job();
        failedJob.setId("job_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        failedJob.setTaskId(task.getId());
        failedJob.setAgentId(target.agentId());
        failedJob.setTargetGeneration(target.generation());
        failedJob.setBoundRequired(bound);
        failedJob.setStatus(3);
        failedJob.setOutput(reason);
        failedJob.setFinishedAt(LocalDateTime.now());
        jobRepository.save(failedJob);
        return failedJob;
    }

    @Override
    public boolean expireQueuedJob(Job job) {
        return taskCounterService.failPendingDispatch(job, 4, "Workflow stopped waiting before dispatch");
    }

    @Override
    public void timeoutStaleJobs() {
        // One SQL scan returns only ids; markUnknown re-checks each row under lock.
        List<String> timedOutJobIds = jobRepository.findTimedOutJobIds();
        if (timedOutJobIds.isEmpty()) return;
        // Missing historical send identity is uncertainty too, never a local failure.
        if (sendLedger == null) throw new BusinessException(503, "Job send protocol unavailable");
        for (String jobId : timedOutJobIds) sendLedger.unknown(jobId);
    }

    @Override
    public void failRunningJobsForAgent(String agentId, String reason) {
        List<Job> runningJobs = jobRepository.findByAgentIdAndStatus(agentId, 1);
        List<Job> pendingJobs = jobRepository.findByAgentIdAndStatus(agentId, 0);

        if (sendLedger == null) throw new BusinessException(503, "Job send protocol unavailable");
        for (Job job : runningJobs) sendLedger.unknown(job.getId());
        for (Job job : pendingJobs) sendLedger.unknown(job.getId());
    }

    @jakarta.annotation.PreDestroy
    public void stopDispatchExecutor() {
        dispatchQueue.shutdown();
    }

    private record ScriptResolution(String content, String type) {
    }

    private record VerifiedEvidence(DispatchEvidenceVerifier verifier,
                                    DispatchEvidenceVerifier.PreparedEvidence prepared) {
    }

    private record LockedTargets(Set<String> agentIds, List<TaskTargetSnapshot.Target> targets) {
    }

    /**
     * Non-secret dispatch diagnostics. The stable DISPATCH_* prefix is consumed by the UI and
     * AI tools; never append a credential or raw transport exception here.
     */
    static String dispatchFailureOutput(String agentId, AgentWebSocketHandler.DispatchResult dispatch) {
        String expected = dispatch.expectedGeneration() == null ? "unknown"
                : String.valueOf(dispatch.expectedGeneration());
        String current = dispatch.currentGeneration() == null ? "unknown"
                : String.valueOf(dispatch.currentGeneration());
        return switch (dispatch.failure()) {
            case LEGACY_BOUND_UNSUPPORTED -> "DISPATCH_LEGACY_BOUND_UNSUPPORTED: Agent " + agentId
                    + " is connected with legacy authentication, but this operation requires a bound Agent. "
                    + "Switch the host to bound mode and retry.";
            case NOT_CONNECTED -> "DISPATCH_NOT_CONNECTED: Agent " + agentId
                    + " is not connected via WebSocket. Check the Agent service and retry.";
            case GENERATION_CHANGED -> "DISPATCH_GENERATION_CHANGED: Agent " + agentId
                    + " identity generation changed (expected " + expected + ", current " + current
                    + "). Refresh the host and retry.";
            case IDENTITY_INACTIVE -> "DISPATCH_IDENTITY_INACTIVE: Agent " + agentId
                    + " identity is inactive. Reinstall or rebind the Agent and retry.";
            case SESSION_INVALID -> "DISPATCH_SESSION_INVALID: Agent " + agentId
                    + " WebSocket session is no longer valid. Wait for it to reconnect and retry.";
            case QUEUE_SATURATED -> "DISPATCH_QUEUE_SATURATED: Agent " + agentId
                    + " dispatch queue is saturated. Retry shortly.";
            case DUPLICATE_ATTEMPT -> "DISPATCH_DUPLICATE_ATTEMPT: Agent " + agentId
                    + " already has a send attempt for this job. Do not retry automatically.";
            case CLAIM_REJECTED -> "DISPATCH_CLAIM_REJECTED: Agent " + agentId
                    + " did not accept the send claim. Retry after refreshing the host.";
            case OPS_ADMISSION_BUSY -> "DISPATCH_OPS_ADMISSION_BUSY: The incident session was busy. No job was sent.";
            case SEND_FAILED, SEND_TIMEOUT, FENCE_FAILED, DEADLINE_EXPIRED -> "DISPATCH_UNKNOWN: Agent "
                    + agentId + " dispatch outcome is unknown; do not retry automatically.";
            case NONE -> "DISPATCH_NOT_SENT: Agent " + agentId + " did not accept the job.";
        };
    }

    private record PersistedJobs(Task task, List<TaskDispatchQueue.Dispatch> postCommitDispatches) {
    }
}
