package com.easyshell.server.workflow.engine;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.repository.WorkflowRecoveryClaimRepository.State;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.expression.ExpressionException;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.graph.DagValidator;
import com.easyshell.server.workflow.model.FailurePolicy;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowEdge;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.LocalDateTime;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Blocking execution loop for workflows (§3). The original M1 loop ran without Redis or compensation.
 *
 * <p>Detect cycles, find ready nodes, run them in parallel, join, checkpoint,
 * and decide whether to stop. Track workflow versions and attempts across
 * failures and cancellation.</p>
 *
 * <p>{@code drive()} and node execution run on the workflow engine pool, away from
 * the HTTP request thread (§3.2). Starting or finishing an attempt and checkpointing
 * each use a short transaction. Keep the execution loop outside a transaction and
 * never dispatch to an agent while holding a database row lock.</p>
 *
 * <p>Run triggers use the user-scoped {@code uk_wfr_idem} key (§3.5).
 * Attempt claims use {@code uk_node_run(run_id, node_key, attempt)} and handle duplicate keys.
 * Script dispatch records {@code execToken = runId:nodeKey:attempt} in the task name;
 * {@code reportJobResult} treats repeat results for a terminal job as duplicates.</p>
 */
@Slf4j
@Component
public class WorkflowEngine {

    private static final List<String> TERMINAL_RUN = List.of("succeeded", "failed", "cancelled", "timeout");
    private static final List<String> ACTIVE_RUN = List.of("pending", "queued", "running", "waiting");
    private static final Set<String> NODE_TERMINAL = Set.of("succeeded", "failed", "skipped", "cancelled", "timeout");
    private static final Set<String> NODE_FAILED = Set.of("failed", "timeout", "cancelled");

    private final WorkflowRunRepository runRepository;
    private final WorkflowNodeRunRepository nodeRunRepository;
    private final WorkflowApprovalRepository approvalRepository;
    private final WorkflowVersionRepository versionRepository;
    private final com.easyshell.server.repository.WorkflowRepository workflowRepository;
    private final JobRepository jobRepository;
    private final NodeExecutorRegistry registry;
    private final DagValidator dagValidator;
    private final ExpressionEvaluator expressionEvaluator;
    private final AttemptAllocator attemptAllocator;
    private final AuditLogService auditLogService;
    private final SensitiveDataFilter sensitiveDataFilter;
    private final Consumer<WorkflowEvent> eventSink;
    private final ExecutorService enginePool;
    private final TaskScheduler retryScheduler;
    private final WorkflowProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * Short transactions for state transitions (PROPAGATION_REQUIRED).
     *
     * <p>Do not wrap {@code drive()} in a transaction (§3.2.2): it dispatches agent
     * work and must not hold database row locks while doing so. Checkpoints,
     * finalization, cancellation, and resumption use separate short transactions.
     * Node execution stays outside those transactions.</p>
     */
    private final TransactionTemplate transactionTemplate;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager warningEntityManager;

    /** Fixed lock stripes survive terminal-state cleanup. Different runs may share a stripe. */
    private final ReentrantLock[] runLocks = java.util.stream.IntStream.range(0, 256)
            .mapToObj(i -> new ReentrantLock()).toArray(ReentrantLock[]::new);
    /** Monotonic per-process start times avoid wall-clock adjustments in fast run metrics. */
    private final Map<String, Long> runStartNanos = new ConcurrentHashMap<>();
    private final Set<String> deferredCleanup = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<Map<String, String>> claimedAttempts = new ThreadLocal<>();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkflowRecoveryClaimService recoveryClaims;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.workflow.service.WorkflowExecutionDefinitionService executionDefinitions;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess executionUsers;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.workflow.service.WorkflowRunProvenanceService executionProvenance;

    /** Per-run cancellation flag read at checkpoints by nodes executing in the same JVM (§3.10). */
    private final Map<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

    /** Per-run variable store shared across waves within the same JVM. In M1, a restart failed the run without rebuilding this store from the database. */
    private final Map<String, VariableStore> variableStores = new ConcurrentHashMap<>();

    /** Retry backoff deadlines: runId → nodeKey → due. In M1, these stayed in memory because restarting failed the run. */
    private final Map<String, Map<String, Instant>> retryDue = new ConcurrentHashMap<>();

    /** Runs deferred after tryLock fails are picked up by the ten-second scanner (§3.8 v3). */
    private final Set<String> pendingWakeups = ConcurrentHashMap.newKeySet();

    public WorkflowEngine(WorkflowRunRepository runRepository,
                          WorkflowNodeRunRepository nodeRunRepository,
                          WorkflowApprovalRepository approvalRepository,
                          WorkflowVersionRepository versionRepository,
                          com.easyshell.server.repository.WorkflowRepository workflowRepository,
                          JobRepository jobRepository,
                          NodeExecutorRegistry registry,
                          DagValidator dagValidator,
                          ExpressionEvaluator expressionEvaluator,
                          AttemptAllocator attemptAllocator,
                          AuditLogService auditLogService,
                          SensitiveDataFilter sensitiveDataFilter,
                          Optional<Consumer<WorkflowEvent>> eventSink,
                          @org.springframework.beans.factory.annotation.Qualifier("workflowEnginePool") ExecutorService enginePool,
                          @org.springframework.beans.factory.annotation.Qualifier("workflowScheduler") TaskScheduler retryScheduler,
                           WorkflowProperties properties,
                           ObjectMapper objectMapper,
                           PlatformTransactionManager transactionManager) {
        this.runRepository = runRepository;
        this.nodeRunRepository = nodeRunRepository;
        this.approvalRepository = approvalRepository;
        this.versionRepository = versionRepository;
        this.workflowRepository = workflowRepository;
        this.jobRepository = jobRepository;
        this.registry = registry;
        this.dagValidator = dagValidator;
        this.expressionEvaluator = expressionEvaluator;
        this.attemptAllocator = attemptAllocator;
        this.auditLogService = auditLogService;
        this.sensitiveDataFilter = sensitiveDataFilter;
        this.eventSink = eventSink.orElseGet(WorkflowEventPublisher::new);
        this.enginePool = enginePool;
        this.retryScheduler = retryScheduler;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.executionDefinitions = new com.easyshell.server.workflow.service.WorkflowExecutionDefinitionService(versionRepository, objectMapper);
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** Count in-memory variable stores, including runs awaiting approval, when deciding whether to release them sooner. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMetrics(MeterRegistry registry) {
        Gauge.builder("easyshell.workflow.variable.stores", variableStores, Map::size).register(registry);
    }

    // ==================================================================
    // Execution entry points
    // ==================================================================

    /** Submit new and recovered runs to the engine pool. Never run drive on the HTTP request thread. */
    public void submitDrive(WorkflowRun run) {
        if (run.getStartedAt() != null
                && WorkflowElapsedTime.nonNegativeMillis(run.getStartedAt(), LocalDateTime.now()) <= 5_000L) {
            runStartNanos.putIfAbsent(run.getId(), System.nanoTime());
        }
        enginePool.submit(() -> {
            try {
                drive(run);
            } catch (Exception e) {
                log.error("drive() 未预期异常: run={}", run.getId(), e);
                cancelRun(run, "failed", "engine_internal");
            }
        });
    }

    /** In-process wakeup called after an approval decision commits (§3.8, path 1). */
    public void submitResume(String runId) {
        enginePool.submit(() -> resumeRun(runId));
    }

    /**
     * Wakeup uses database state, in-process events, and a ten-second scan as a fallback (§3.8).
     *
     * <p>Resume only after all observed waiting nodes have decisions. If the run or any
     * attempt cannot be claimed, roll back without executing nodes. Other writers can add waits after this read.</p>
     */
    public void resumeRun(String runId) {
        // REQUIRED would otherwise join the caller's transaction: returning from the
        // claim would not mean it committed, yet resumeNodes could execute immediately.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("resumeRun cannot run inside an active transaction");
        }
        WorkflowRun candidate = runRepository.findById(runId).orElse(null);
        if (candidate == null || TERMINAL_RUN.contains(candidate.getStatus())) {
            return;
        }
        withLock(candidate, () -> resumeRunLocked(runId), () -> submitResume(runId));
    }

    private void resumeRunLocked(String runId) {
        Map<String, String> claimed = new LinkedHashMap<>();
        Map<String, RecoveryAttemptRef> refs = new LinkedHashMap<>();
        boolean durable = properties.getEngine().isDurableResumeEnabled();
        if (durable && recoveryClaims == null) throw new IllegalStateException("recovery service is unavailable");
        if (durable && executionProvenance.verifiedIdentity(runId)
                == com.easyshell.server.workflow.service.WorkflowRunProvenanceService.VerifiedIdentity.UNKNOWN) {
            WorkflowRun invalid = runRepository.findById(runId).orElse(null);
            if (invalid != null) {
                cancelRun(invalid, "failed", "execution_provenance_invalid",
                        "APPROVAL_PROVENANCE_UNKNOWN: 等待恢复的固定执行来源无法验证，未领取或执行节点");
            }
            return;
        }
        List<String> decidedKeys = transactionTemplate.execute(status -> {
            WorkflowRun run = (durable ? runRepository.lockById(runId) : runRepository.findById(runId)).orElse(null);
            if (run == null || TERMINAL_RUN.contains(run.getStatus())) {
                return List.of();
            }
            List<WorkflowNodeRun> waiting = nodeRunRepository.findByRunIdAndStatus(runId, "waiting");
            if (waiting.isEmpty()) {
                return List.of();
            }
            List<WorkflowNodeRun> attempts = nodeRunRepository.findByRunId(runId);
            Map<String, WorkflowNodeRun> latest = DagScheduler.latestByKey(attempts);
            var bindings = attempts.stream().map(WorkflowNodeRun::getApprovalId).filter(Objects::nonNull)
                    .collect(java.util.stream.Collectors.groupingBy(id -> id, java.util.stream.Collectors.counting()));
            for (WorkflowNodeRun row : waiting) {
                WorkflowNodeRun newest = latest.get(row.getNodeKey());
                if (claimed.putIfAbsent(row.getNodeKey(), row.getId()) != null
                        || newest == null || !Objects.equals(newest.getId(), row.getId())) {
                    log.warn("拒绝不明确的审批 attempt: run={} node={}", runId, row.getNodeKey());
                    return List.of();
                }
                if (!runId.equals(row.getRunId()) || row.getAttempt() == null || row.getAttempt() < 1
                        || row.getApprovalId() == null || row.getApprovalId() < 1
                        || bindings.getOrDefault(row.getApprovalId(), 0L) != 1L
                        || ("approval".equals(row.getNodeType()) && row.getTaskId() != null)) {
                    return List.of();
                }
                Optional<com.easyshell.server.model.entity.WorkflowApproval> approval =
                        approvalRepository.findById(row.getApprovalId());
                if (approval.isEmpty() || !Objects.equals(runId, approval.get().getRunId())
                        || !Objects.equals(row.getNodeKey(), approval.get().getNodeKey())
                        || !Objects.equals(row.getNodeType(), approval.get().getNodeType())
                        || !row.getApprovalId().equals(approval.get().getId())
                        || approval.get().getStatus() == null
                        || !Set.of("approved", "rejected", "timeout", "cancelled").contains(approval.get().getStatus())) {
                    return List.of();
                }
            }
            if (durable) {
                refs.putAll(recoveryClaims.claimWaiting(runId, waiting));
                if (refs.size() != waiting.size()) {
                    throw new IllegalStateException("incomplete recovery batch: " + runId);
                }
                return List.copyOf(refs.keySet());
            }
            if (runRepository.resumeIfWaiting(runId) != 1) {
                throw new IllegalStateException("run resume conflict: " + runId);
            }
            List<String> keys = new ArrayList<>();
            for (WorkflowNodeRun row : waiting) {
                if (nodeRunRepository.resumeWaitingAttempt(row.getId(), runId, row.getApprovalId()) != 1) {
                    throw new IllegalStateException("attempt resume conflict: " + row.getId());
                }
                keys.add(row.getNodeKey());
            }
            return keys;
        });
        if (decidedKeys != null && !decidedKeys.isEmpty()) {
            if (durable) {
                resumeNodes(runId, decidedKeys, Map.copyOf(refs));
                return;
            }
            claimedAttempts.set(claimed);
            try {
                resumeNodes(runId, decidedKeys);
            } finally {
                claimedAttempts.remove();
            }
        }
    }

    /**
     * Resume the woken nodes using their existing attempt rows.
     *
     * <p>The nodes are running rather than pending, so the normal readiness scan
     * cannot pick them up. The same attempt must account for time waiting for approval.</p>
     */
    public void resumeNodes(String runId, List<String> nodeKeys) {
        resumeNodes(runId, nodeKeys, Map.of());
    }

    private void resumeNodes(String runId, List<String> nodeKeys, Map<String, RecoveryAttemptRef> refs) {
        boolean durable = properties.getEngine().isDurableResumeEnabled();
        Map<String, String> claimed = durable ? null : claimedAttempts.get();
        List<String> remaining = new ArrayList<>(nodeKeys.stream().distinct().toList());
        // These are deliberately separate from the work-list. A claim is not an
        // accepted submission, and an accepted submission must not be cleaned up
        // merely because its future has not started yet.
        Set<String> accepted = new java.util.HashSet<>();
        try {
        WorkflowRun run = runRepository.findById(runId).orElse(null);
        if (run == null || TERMINAL_RUN.contains(run.getStatus())) {
            return;
        }
        withLock(run, () -> {
            if (!initVariablesIfAbsentOrFail(run)) {
                return;
            }
            WorkflowDefinition def = executionDefinitions.load(run);
            if (def == null) {
                failRun(run, "definition_missing: 无法加载工作流定义");
                return;
            }
            Map<String, WorkflowNodeRun> latest = latestByKey(runId);
            WorkflowRun currentRun = runRepository.findById(runId).orElse(null);
            if (currentRun == null || TERMINAL_RUN.contains(currentRun.getStatus())) {
                return;
            }
            if (Boolean.TRUE.equals(currentRun.getCancelRequested())) {
                cancelRun(currentRun, "cancelled", "user_cancelled");
                return;
            }
            if (durable ? refs.isEmpty() : claimed == null) {
                // External callers cannot prove ownership of a running attempt.
                // A previously failed strict AI node must still terminate the run;
                // do not claim or rewrite any unowned running attempt here.
                abortFailedNode(currentRun, def, latest);
                log.warn("拒绝无领取凭据的恢复: run={}", runId);
                return;
            }
            if (abortFailedNode(currentRun, def, latest)) {
                return;
            }
            AtomicBoolean cancelled = cancelFlags.computeIfAbsent(runId, k -> new AtomicBoolean());
            // Process negative decisions before approvals; no later wave may run after rejection.
            Map<String, WorkflowNodeRun> selected = latest;
            remaining.sort(java.util.Comparator.comparingInt(key -> {
                WorkflowNodeRun row = selected.get(key);
                return row != null && row.getApprovalId() != null
                        && approvalRepository.findById(row.getApprovalId())
                                .map(a -> !"approved".equals(a.getStatus())).orElse(true) ? 0 : 1;
            }));
            Set<String> negative = remaining.stream().filter(key -> {
                WorkflowNodeRun row = selected.get(key);
                return row == null || row.getApprovalId() == null
                        || approvalRepository.findById(row.getApprovalId())
                                .map(a -> !"approved".equals(a.getStatus())).orElse(true);
            }).collect(java.util.stream.Collectors.toSet());
            int limit = Math.max(1, properties.getEngine().getMaxConcurrentNodes());
                while (!remaining.isEmpty()) {
                    WorkflowRun current = runRepository.findById(runId).orElse(null);
                    if (current == null || TERMINAL_RUN.contains(current.getStatus()) || cancelled.get()) {
                        return;
                    }
                    if (Boolean.TRUE.equals(current.getCancelRequested())) {
                        cancelRun(current, "cancelled", "user_cancelled");
                        return;
                    }
                    latest = latestByKey(runId);
                    if (abortFailedNode(current, def, latest)) {
                        return;
                    }
                    int waveSize = negative.contains(remaining.get(0)) ? 1 : Math.min(limit, remaining.size());
                    List<String> keys = new ArrayList<>(remaining.subList(0, waveSize));
                    List<WorkflowNode> wave = new ArrayList<>();
                    for (String key : keys) {
                        WorkflowNodeRun row = latest.get(key);
                        WorkflowNode node = def.nodeByKey(key);
                        boolean exactDispatch = node != null && node.nodeType() == NodeType.SCRIPT_EXEC
                                && properties.getApproval().isDispatchEnabled() && row != null
                                && validDispatchSuspension(row);
                        if (node != null && node.nodeType() == NodeType.SCRIPT_EXEC && !exactDispatch) {
                            cancelRun(current, "failed", "resume_unsupported",
                                    "SCRIPT_APPROVAL_RESUME_UNSUPPORTED: 历史脚本动态审批恢复暂不支持，请联系管理员处理");
                            return;
                        }
                        RecoveryAttemptRef ref = refs.get(key);
                        if (row == null || !(durable ? matchesRecovery(row, ref)
                                : Objects.equals(claimed.get(key), row.getId()))
                                || !"running".equals(row.getStatus()) || node == null
                                || (node.nodeType() != NodeType.APPROVAL && !exactDispatch)) {
                            cancelRun(current, "failed", "resume_attempt_invalid");
                            return;
                        }
                        wave.add(node);
                    }
                    try {
                        runWave(current, def, wave, latest, cancelled, true, new AtomicBoolean(),
                                key -> {
                                    accepted.add(key);
                                    remaining.remove(key);
                                 }, refs);
                    } catch (java.util.concurrent.RejectedExecutionException rejected) {
                        // runWave joins every successfully submitted future before propagating.
                        // Only keys still in remaining were never accepted by this pool.
                        cancelRun(current, "failed", "resume_dispatch_rejected");
                        return;
                    }
                    checkpoint(current, def);
                    if (!postWave(current, def, cancelled)) {
                        return;
                    }
                    if (durable && keys.stream().map(latestByKey(runId)::get)
                            .anyMatch(row -> row != null && "waiting".equals(row.getStatus()))) {
                        return;
                    }
                }
                driveLocked(run);
        });
        } finally {
            // The claim and terminal run transaction have committed before these independent
            // attempt transactions. A process crash between them remains unrecovered.
            // Only a claim for which runAsync threw before returning is undelivered.
            // In particular, do not close an accepted future that is still queued.
            if (durable) {
                for (RecoveryAttemptRef ref : refs.values()) {
                    // CAS only CLAIMED members. Accepted/ENTERED work can never be inferred unexecuted.
                    try {
                        attemptAllocator.closeRecoveryAborted(ref, false, ignored -> publish(WorkflowEvent.of(
                                "NODE_CANCELLED", runId, ref.member().nodeKey(), "resume_aborted")));
                        attemptAllocator.markRecoveryUncertain(ref);
                    } catch (RuntimeException cleanupFailure) {
                        log.error("恢复成员收尾失败，保留持久状态禁止重派: run={} node={}",
                                runId, ref.member().nodeKey(), cleanupFailure);
                    }
                }
            } else if (claimed != null) {
                Set<String> undelivered = new java.util.HashSet<>(claimed.keySet());
                undelivered.removeAll(accepted);
                for (String key : undelivered) {
                    String id = claimed.get(key);
                    if (id == null) continue;
                    WorkflowNodeRun row = nodeRunRepository.findById(id).orElse(null);
                    if (row == null) continue;
                    attemptAllocator.closeResumeAborted(runId, key, id, row.getAttempt(),
                            "resume_aborted: 恢复在执行此节点前中止",
                            ignored -> publish(WorkflowEvent.of("NODE_CANCELLED", runId, key, "resume_aborted")));
                }
            }
        }
    }

    private boolean matchesRecovery(WorkflowNodeRun row, RecoveryAttemptRef ref) {
        return ref != null && Objects.equals(row.getRunId(), ref.claim().runId())
                && Objects.equals(row.getId(), ref.member().nodeRunId())
                && Objects.equals(row.getNodeKey(), ref.member().nodeKey())
                && Objects.equals(row.getAttempt(), ref.member().attempt());
    }

    /** Blocking execution loop; tests may call it directly. */
    public void drive(WorkflowRun run) {
        // Queued and recovered runs bypass the immediate-start path in WorkflowRunService.
        // Seed run.input.* and run metadata here so both paths start with the same inputs.
        withLock(run, () -> {
            if (initVariablesIfAbsentOrFail(run)) {
                driveLocked(run);
            }
        }, () -> submitDrive(run));
    }

    private void withLock(WorkflowRun run, Runnable body) {
        // Direct resumeNodes callers cannot safely replay an already-running attempt.
        withLock(run, body, null);
    }

    private void withLock(WorkflowRun run, Runnable body, Runnable retry) {
        ReentrantLock lock = lockFor(run.getId());
        if (!lock.tryLock()) {
            // Retry the original operation, not the approval-only pendingWakeups scanner.
            // A resume retry occurs before any waiting -> running transition.
            if (retry != null) {
                try {
                    retryScheduler.schedule(retry, Instant.now().plusSeconds(1));
                } catch (RuntimeException e) {
                    // No attempt has been claimed on this path. Scanner may retry later.
                    log.error("重试调度失败，保留原状态等待扫描: run={}", run.getId(), e);
                }
            } else {
                log.warn("拒绝重放未持锁的 running attempt: run={}", run.getId());
            }
            return;
        }
        try {
            WorkflowRun current = runRepository.findById(run.getId()).orElse(null);
            if (current != null && !TERMINAL_RUN.contains(current.getStatus())) {
                body.run();
            }
        } finally {
            lock.unlock();
            deferredCleanup.stream().filter(id -> lockFor(id) == lock).forEach(this::cleanup);
        }
    }

    private ReentrantLock lockFor(String runId) {
        return runLocks[Math.floorMod(runId.hashCode(), runLocks.length)];
    }

    private void driveLocked(WorkflowRun run) {
        WorkflowDefinition def = executionDefinitions.load(run);
        if (def == null) {
            failRun(run, "definition_missing");
            return;
        }
        if (dagValidator.hasCycle(def)) {
            failRun(run, "workflow.graph.cycle");
            return;
        }
        String runId = run.getId();
        AtomicBoolean cancelled = cancelFlags.computeIfAbsent(runId, k -> new AtomicBoolean());

        while (!cancelled.get()) {
            WorkflowRun current = runRepository.findById(runId).orElse(null);
            if (current == null || TERMINAL_RUN.contains(current.getStatus())) {
                cleanup(runId);
                return;
            }
            if (Boolean.TRUE.equals(current.getCancelRequested())) {
                cancelRun(current, "cancelled", "user_cancelled");
                return;
            }

            Map<String, WorkflowNodeRun> latest = latestByKey(runId);
            if (abortFailedNode(current, def, latest)) {
                return;
            }
            // An unowned running attempt may already have performed external effects.
            // Without durable fencing, neither replay nor additional work is safe.
            if (latest.values().stream().anyMatch(row -> "running".equals(row.getStatus()))) {
                log.warn("存在无法安全恢复的 running attempt，停止自动重放: run={}", runId);
                return;
            }
            List<WorkflowNode> ready = dagSchedulerFindReady(def, latest, runId);
            if (ready.isEmpty()) {
                if (DagScheduler.hasPendingRetry(def, latest)) {
                    // Keep the heartbeat and running state while retries are backing off. The scheduler drives the run again when due.
                    checkpoint(current, def);
                    return;
                }
                break;
            }

            AtomicBoolean attemptConflict = new AtomicBoolean(false);
            runWave(current, def, ready, latest, cancelled, false, attemptConflict);
            checkpoint(current, def);
            if (attemptConflict.get()) {
                cancelRun(current, "failed", "attempt_conflict");
                return;
            }
            if (!postWave(current, def, cancelled)) {
                return;
            }
        }
        finalizeRun(run);
    }

    // ==================================================================
    // Execution waves and nodes
    // ==================================================================

    private void runWave(WorkflowRun run, WorkflowDefinition def, List<WorkflowNode> ready,
                         Map<String, WorkflowNodeRun> latest, AtomicBoolean cancelled,
                         boolean resume, AtomicBoolean attemptConflict) {
        runWave(run, def, ready, latest, cancelled, resume, attemptConflict, key -> {}, Map.of());
    }

    private void runWave(WorkflowRun run, WorkflowDefinition def, List<WorkflowNode> ready,
                         Map<String, WorkflowNodeRun> latest, AtomicBoolean cancelled,
                         boolean resume, AtomicBoolean attemptConflict, Consumer<String> submitted,
                         Map<String, RecoveryAttemptRef> refs) {
        // Limit each wave to max-concurrent-nodes and defer the remaining nodes to later waves (§3.9).
        int limit = Math.max(1, properties.getEngine().getMaxConcurrentNodes());
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        try {
            for (WorkflowNode node : ready.stream().limit(limit).toList()) {
                if (cancelled.get()) {
                    break;
                }
                RecoveryAttemptRef ref = refs.get(node.getKey());
                if (resume && properties.getEngine().isDurableResumeEnabled()
                        && (ref == null || !attemptAllocator.enterRecovery(ref))) {
                    throw new IllegalStateException("recovery enter conflict: " + node.getKey());
                }
                CompletableFuture<Void> future;
                try {
                    future = CompletableFuture.runAsync(
                            () -> runNode(run, def, node, latest, cancelled, resume, attemptConflict, ref), enginePool);
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    if (ref != null) attemptAllocator.closeRecoveryAborted(ref, true, ignored -> publish(
                            WorkflowEvent.of("NODE_CANCELLED", run.getId(), node.getKey(), "resume_aborted")));
                    throw rejected;
                }
                futures.add(future);
                submitted.accept(node.getKey());
            }
        } finally {
            for (CompletableFuture<Void> future : futures) {
                try {
                    future.join();
                } catch (CompletionException | java.util.concurrent.CancellationException e) {
                    log.warn("节点执行 future 异常: run={} err={}", run.getId(), e.getMessage());
                }
            }
        }
    }

    private void runNode(WorkflowRun run, WorkflowDefinition def, WorkflowNode node,
                         Map<String, WorkflowNodeRun> latest, AtomicBoolean cancelled,
                          boolean resume, AtomicBoolean attemptConflict, RecoveryAttemptRef ref) {
        String runId = run.getId();
        VariableStore store = variableStores.computeIfAbsent(runId, k -> new VariableStore());

        // 1. Check for cancellation.
        if (cancelled.get()) {
            WorkflowNodeRun existing = latest.get(node.getKey());
            if (existing != null && "running".equals(existing.getStatus())) {
                finishNode(store, run, existing, "cancelled", "user_cancelled", "用户取消", null, ref);
            } else {
                insertStandaloneTerminalRow(runId, node, "cancelled", "user_cancelled", null);
            }
            return;
        }

        // 2. Apply incoming edge gates and upstream failure policy. Resumed nodes already passed these checks.
        if (!resume) {
            GateDecision gate = evaluateGate(def, node, latest, store);
            if (gate.action() == GateAction.SKIP) {
                insertStandaloneTerminalRow(runId, node, "skipped", gate.reason(), "NODE_SKIPPED");
                return;
            }
            if (gate.action() == GateAction.CANCEL) {
                insertStandaloneTerminalRow(runId, node, "cancelled", gate.reason(), "NODE_CANCELLED");
                return;
            }
        }

        // 3. Claim the attempt. The uk_node_run constraint backs up this claim (MF-10).
        WorkflowNodeRun row;
        if (resume) {
            row = latest.get(node.getKey());
            if (ref != null && (row == null || !matchesRecovery(row, ref))) {
                throw new IllegalStateException("recovery attempt changed before execution");
            }
            if (row == null) {
                row = startAttemptSafely(run, node, attemptConflict, latest.get(node.getKey()));
                if (row == null) {
                    return;
                }
            }
        } else {
            row = startAttemptSafely(run, node, attemptConflict, latest.get(node.getKey()));
            if (row == null) {
                return;
            }
        }

        publish(WorkflowEvent.of("NODE_STARTED", runId, node.getKey(), "attempt=" + row.getAttempt()));

        NodeExecutor executor = registry.executorFor(node.nodeType());
        if (executor == null) {
            finishNode(store, run, row, "failed", "NODE_TYPE_UNKNOWN",
                     "节点类型无执行器: " + node.getType(), null, ref);
            return;
        }

        AtomicBoolean nodeCancelled = new AtomicBoolean(false);
        // Each invocation, including a resume, buffers writes separately and reads only ancestor snapshots.
        // This prevents runtime access to sibling or descendant outputs if publish-time validation missed a reference.
        java.util.Set<String> ancestors = dagValidator.ancestorMap(def)
                .getOrDefault(node.getKey(), java.util.Set.of());
        VariableStore readView = store.createSnapshot(ancestors);
        VariableStore attemptStore = new VariableStore();
        try {
            executionUsers.requireActive(run.getStartedBy());
            NodeContext ctx = new NodeContext(run, row, node, def, attemptStore, enginePool, cancelled,
                    nodeCancelled, false, eventSink, readView);
            NodeOutcome outcome = executeWithTimeout(executor, ctx, node, ref);
            switch (outcome) {
                case SUCCEEDED -> finishNode(store, attemptStore, run, row, "succeeded", null, null, null, ref);
                case SKIPPED -> finishNode(store, run, row, "skipped", null, null, null, ref);
                case WAITING -> {
                    if (node.nodeType() == NodeType.APPROVAL
                            || (node.nodeType() == NodeType.SCRIPT_EXEC && properties.getApproval().isDispatchEnabled())) {
                        if (!recognizeApprovalSuspension(ctx)) {
                            finishNode(store, run, row, "cancelled", "cancel_race", "审批未成功挂起", null, ref);
                        } else if (ref != null) {
                            finishNode(store, run, row, "failed", "RECOVERY_WAITING",
                                    "恢复执行再次挂起，禁止自动重派", null, ref);
                        }
                        break;
                    }
                    // A non-approval executor cannot create or replace an approval binding by returning WAITING.
                    finishNode(store, null, run, row, "failed", "WAITING_UNSUPPORTED",
                            "非审批节点不支持挂起", null, true, ref);
                }
                case FAILED -> {
                    if (!DagScheduler.automaticRetryAllowed(node)) {
                        finishNode(store, run, row, "failed", node.nodeType() == NodeType.SCRIPT_EXEC
                                        ? "SCRIPT_RETRY_UNSAFE" : "EXTERNAL_RETRY_UNSAFE",
                                "节点返回失败；外部副作用未知，禁止自动重派", null, ref);
                    } else {
                        handleFailure(run, node, row, store, "NODE_FAILED", "节点返回失败", ref);
                    }
                }
            }
        } catch (NodeCancelledException e) {
            finishNode(store, run, row, "cancelled", "user_cancelled", e.getMessage(), null, ref);
        } catch (NodeFailedException e) {
            handleFailure(run, node, row, store, e.getCode(), e.getMessage(), ref);
        } catch (ExpressionException e) {
            handleFailure(run, node, row, store, e.getCode(), e.getMessage(), ref);
        } catch (BusinessException e) {
            // Dispatch errors such as 449 may include risk levels or matched patterns, but not the original script (C-9).
            handleFailure(run, node, row, store,
                    e.getCode() == 503 ? "EXECUTION_UNAVAILABLE" : "RISK_BLOCKED", e.getMessage(), ref);
        } catch (Exception e) {
            log.error("节点执行未预期异常: run={} node={}", runId, node.getKey(), e);
            handleFailure(run, node, row, store, "NODE_INTERNAL",
                    "节点内部错误: " + e.getClass().getSimpleName(), ref);
        } finally {
            // Diagnostics only: do not pass failed/cancelled output buffers into finishAttempt.
            try {
                appendAttemptWarnings(row, attemptStore.drainWarnings());
            } catch (RuntimeException diagnosticFailure) {
                // Never replace a committed outcome or the primary executor failure. No
                // throwable/message logging: persistence errors may echo sensitive payloads.
                log.warn("WORKFLOW_WARNING_PERSIST_FAILED run={} node={}",
                        sensitiveDataFilter.filter(row.getRunId()), sensitiveDataFilter.filter(row.getNodeKey()));
            }
        }
    }

    /** Suspension and this diagnostic transaction are intentionally not crash-atomic. */
    private void appendAttemptWarnings(WorkflowNodeRun expected, List<String> warnings) {
        if (warnings.isEmpty() || warningEntityManager == null) return;
        transactionTemplate.executeWithoutResult(tx -> {
            if (runRepository.lockById(expected.getRunId()).isEmpty()) return;
            var lock = jakarta.persistence.LockModeType.PESSIMISTIC_WRITE;
            WorkflowNodeRun actual = warningEntityManager.find(WorkflowNodeRun.class, expected.getId(), lock);
            if (actual == null) return;
            warningEntityManager.refresh(actual, lock);
            if (!Objects.equals(expected.getRunId(), actual.getRunId())
                    || !Objects.equals(expected.getNodeKey(), actual.getNodeKey())
                    || !Objects.equals(expected.getNodeType(), actual.getNodeType())
                    || !Objects.equals(expected.getAttempt(), actual.getAttempt())
                    || !Objects.equals(expected.getApprovalId(), actual.getApprovalId())) return;
            if (actual.getApprovalId() != null) {
                var approval = approvalRepository.findById(actual.getApprovalId()).orElse(null);
                if (approval == null || !Objects.equals(actual.getRunId(), approval.getRunId())
                        || !Objects.equals(actual.getNodeKey(), approval.getNodeKey())
                        || !Objects.equals(actual.getNodeType(), approval.getNodeType())) return;
            }
            actual.setWarningMessage(mergeWarnings(actual.getWarningMessage(), String.join("；", warnings)));
        });
    }

    private String mergeWarnings(String existing, String added) {
        var messages = new java.util.LinkedHashSet<String>();
        for (String text : new String[]{existing, added}) {
            if (text == null || text.isBlank()) continue;
            for (String message : text.split("；")) {
                String safe = sensitiveDataFilter.filter(message);
                if (safe != null && !safe.isBlank()) messages.add(safe);
            }
        }
        return messages.isEmpty() ? null : truncate(String.join("；", messages), 1000);
    }

    private WorkflowNodeRun startAttemptSafely(WorkflowRun run, WorkflowNode node, AtomicBoolean attemptConflict,
                                                WorkflowNodeRun previous) {
        try {
            return attemptAllocator.startAttempt(run.getId(), node.getKey(), node.getType(),
                    previous == null ? 0 : previous.getAttempt());
        } catch (AttemptConflictException e) {
            log.error("attempt 抢占失败，终止 run: {}", e.getMessage());
            attemptConflict.set(true);
            auditLogService.logSync(null, "SYSTEM", "WORKFLOW_ATTEMPT_CONFLICT",
                    "workflow_node_run", run.getId() + ":" + node.getKey(), e.getMessage(), null, "error");
            return null;
        }
    }

    private void handleFailure(WorkflowRun run, WorkflowNode node, WorkflowNodeRun row,
                               VariableStore store, String code, String message, RecoveryAttemptRef ref) {
        if (ref != null) {
            // A recovery delivery is never retried from an uncertain executor result.
            finishNode(store, run, row, "failed", code, message, null, ref);
            return;
        }
        if (!DagScheduler.automaticRetryAllowed(node)) {
            finishNode(store, run, row, "failed", code,
                    "外部副作用未知，禁止自动重派；" + message, null, ref);
            return;
        }
        int attempt = row.getAttempt() == null ? 1 : row.getAttempt();
        int allowed = isStrictAi(node) ? 1 : node.retryMaxOrDefault(0) + 1;
        if (DagScheduler.retryableCode(code) && attempt < allowed && row.getApprovalId() == null && row.getTaskId() == null) {
            if (finishNode(store, null, run, row, "failed", code,
                    message + "（attempt " + attempt + " 失败，将退避重试）", null, false, ref)) {
                scheduleRetry(run, node, attempt);
            }
            return;
        }
        finishNode(store, run, row, "failed", code, message, null, ref);
    }

    private void scheduleRetry(WorkflowRun run, WorkflowNode node, int attempt) {
        int interval = node.retryIntervalSecOrDefault(properties.getEngine().getRetryIntervalSec());
        long backoff = Math.min(300L, interval * (1L << Math.min(10, attempt - 1)));
        // ±20% jitter（§3.12）
        double jitterFactor = java.util.concurrent.ThreadLocalRandom.current().nextDouble() - 0.5;
        long delay = Math.max(1L, backoff + Math.round(backoff * 0.2 * jitterFactor));
        retryDue.computeIfAbsent(run.getId(), ignored -> new ConcurrentHashMap<>())
                .put(node.getKey(), Instant.now().plusSeconds(delay));
        retryScheduler.schedule(() -> {
            Map<String, Instant> runDue = retryDue.get(run.getId());
            if (runDue != null) {
                runDue.remove(node.getKey());
            }
            submitDrive(run);
        }, Instant.now().plusSeconds(delay));
        log.info("节点 {} 将在 {}s 后重试（attempt={}）", node.getKey(), delay, attempt);
    }

    private NodeOutcome executeWithTimeout(NodeExecutor executor, NodeContext ctx, WorkflowNode node,
                                           RecoveryAttemptRef ref) throws Exception {
        int timeoutSec = node.timeoutSecOrDefault(properties.getEngine().getDefaultNodeTimeoutSec());
        CompletableFuture<NodeOutcome> future;
        try {
            future = CompletableFuture.supplyAsync(() -> {
                if (ref != null && (ctx.nodeCancelled().get() || !attemptAllocator.verifyRecoveryEntered(ref))) {
                    throw new NodeFailedException("RECOVERY_AUTHORITY_LOST", "恢复执行凭据已失效");
                }
                return executor.execute(ctx);
            }, enginePool);
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            if (ref != null) {
                attemptAllocator.closeRecoveryAborted(ref, true, ignored -> publish(WorkflowEvent.of(
                        "NODE_CANCELLED", ctx.run().getId(), node.getKey(), "resume_aborted")));
                throw new NodeFailedException("RECOVERY_SUBMISSION_REJECTED", "恢复执行提交被拒绝");
            }
            throw rejected;
        }
        try {
            return future.get(timeoutSec, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            // A timed-out thread may still be running. Set its cancellation flag so it can stop at the next checkpoint (§3.10).
            // finishAttemptAtomically discards late results when the attempt is no longer running.
            synchronized (ctx.nodeCancelled()) {
                try {
                    if ((node.nodeType() == NodeType.APPROVAL
                            || (node.nodeType() == NodeType.SCRIPT_EXEC && properties.getApproval().isDispatchEnabled()))
                            && recognizeApprovalSuspension(ctx)) {
                        return NodeOutcome.WAITING;
                    }
                } catch (RuntimeException lookupFailure) {
                    ctx.nodeCancelled().set(true);
                    throw lookupFailure;
                }
                ctx.nodeCancelled().set(true);
            }
            throw new NodeFailedException("NODE_TIMEOUT", "节点执行超过 " + timeoutSec + " 秒");
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw new NodeFailedException("NODE_INTERNAL", "节点执行失败: " + cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NodeCancelledException("节点执行被中断");
        }
    }

    /** Accept an approval wait only if its binding was committed for this attempt. */
    private boolean recognizeApprovalSuspension(NodeContext ctx) {
        WorkflowNodeRun expected = ctx.nodeRun();
        String expectedType = ctx.node().getType();
        if (!("approval".equals(expectedType) || ("script-exec".equals(expectedType)
                && properties.getApproval().isDispatchEnabled()))) return false;
        return nodeRunRepository.findById(expected.getId()).filter(actual ->
                "waiting".equals(actual.getStatus()) && expectedType.equals(actual.getNodeType())
                && Objects.equals(actual.getRunId(), ctx.run().getId())
                && Objects.equals(actual.getNodeKey(), ctx.node().getKey())
                && Objects.equals(actual.getAttempt(), expected.getAttempt())
                && actual.getApprovalId() != null
                && approvalRepository.findById(actual.getApprovalId()).filter(approval ->
                        Objects.equals(approval.getRunId(), actual.getRunId())
                        && Objects.equals(approval.getNodeKey(), actual.getNodeKey())
                        && expectedType.equals(approval.getNodeType())).isPresent()
                && (!"script-exec".equals(expectedType) || validDispatchSuspension(actual)))
                .map(actual -> { expected.setApprovalId(actual.getApprovalId()); return true; }).orElse(false);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.repository.WorkflowDispatchApprovalBindingRepository dispatchBindings;

    private boolean validDispatchSuspension(WorkflowNodeRun row) {
        if (dispatchBindings == null || row.getTaskId() != null) return false;
        return Boolean.TRUE.equals(transactionTemplate.execute(tx -> dispatchBindings.find(row.getApprovalId())
                .filter(binding -> row.getId().equals(binding.nodeRunId())
                        && Objects.equals(row.getAttempt(), binding.attempt())
                        && binding.userId() != null && binding.userId() > 0 && binding.timeoutSec() != null
                        && binding.timeoutSec() > 0 && binding.targets() != null && !binding.targets().isBlank()
                        && binding.consumedAt() == null && binding.taskId() == null).isPresent()));
    }

    // ==================================================================
    // Edge gating
    // ==================================================================

    private enum GateAction {PASS, SKIP, CANCEL}

    private record GateDecision(GateAction action, String reason) {
    }

    private GateDecision evaluateGate(WorkflowDefinition def, WorkflowNode node,
                                      Map<String, WorkflowNodeRun> latest, VariableStore store) {
        List<WorkflowEdge> inEdges = def.inEdges(node.getKey());
        if (inEdges.isEmpty()) {
            return new GateDecision(GateAction.PASS, null);   // Entry node
        }
        boolean anyTraversable = false;
        boolean anyUnsettled = false;
        boolean anyUpstreamFailed = false;
        for (WorkflowEdge edge : inEdges) {
            WorkflowNodeRun upstream = latest.get(edge.getFrom());
            String status = upstream == null ? "pending" : upstream.getStatus();
            if (!NODE_TERMINAL.contains(status)) {
                anyUnsettled = true;
                continue;
            }
            // A skipped node is on an unselected path, not a successful node with empty output. Propagate the skip across downstream edges.
            if ("skipped".equals(status)) {
                continue;
            }
            if (NODE_FAILED.contains(status)) {
                anyUpstreamFailed = true;
                FailurePolicy policy = FailurePolicyResolver.resolve(edge, node, def);
                if (policy == FailurePolicy.ABORT) {
                    return new GateDecision(GateAction.CANCEL, "upstream_failed");
                }
                if (policy == FailurePolicy.SKIP) {
                    continue;   // This edge cannot be followed.
                }
                // If the branch node failed, never select a branch using output from an older attempt.
                WorkflowNode source = def.nodeByKey(edge.getFrom());
                if (source != null && (source.nodeType() == NodeType.CONDITION
                        || source.nodeType() == NodeType.CLASSIFIER)) {
                    continue;
                }
                // For ordinary upstream nodes, PARTIAL allows downstream execution under the existing failure policy.
            }
            Boolean handleDecision = evaluateConditionHandle(def, edge, store);
            if (handleDecision != null) {
                // A condition node's sourceHandle takes precedence over the legacy edge.condition expression.
                if (!handleDecision) {
                    continue;
                }
            } else if (edge.getCondition() != null && !edge.getCondition().isBlank()) {
                boolean pass;
                try {
                    pass = expressionEvaluator.evaluate(edge.getCondition(), store);
                } catch (ExpressionException e) {
                    // Fail closed: an edge that cannot be evaluated does not authorize downstream execution.
                    store.addWarning("边条件求值失败（" + e.getCode() + "），边未通行: "
                            + edge.getFrom() + " -> " + node.getKey());
                    continue;
                }
                if (!pass) {
                    continue;
                }
            }
            anyTraversable = true;
        }
        if (anyTraversable) {
            return new GateDecision(GateAction.PASS, null);
        }
        // Upstream nodes should be terminal after findReady. Skip unexpected states to avoid a busy loop.
        // Record upstream_failed for upstream failures and condition_false when only the edge condition did not match (§2.8).
        if (anyUpstreamFailed) {
            return new GateDecision(GateAction.SKIP, "upstream_failed");
        }
        return new GateDecision(GateAction.SKIP, anyUnsettled ? "upstream_not_settled" : "condition_false");
    }

    /**
     * Evaluate a condition or classifier's outgoing handle (Workflow 2.0 §2.2 and 2.1 §3).
     *
     * @return null when legacy edge.condition should decide, otherwise whether the handle is open.
     *         Return false if the output is missing, the result is not boolean, or the handle is invalid.
     */
    private Boolean evaluateConditionHandle(WorkflowDefinition def, WorkflowEdge edge,
                                            VariableStore store) {
        String handle = edge.getSourceHandle();
        WorkflowNode upstream = def.nodeByKey(edge.getFrom());
        // Legacy definitions select a condition branch using edge.condition. The expression still has to be evaluated.
        if (upstream != null && upstream.nodeType() == NodeType.CONDITION
                && (handle == null || handle.isBlank())
                && edge.getCondition() != null && !edge.getCondition().isBlank()) {
            // Accept only the standard legacy branch expressions. An always-true or compound expression must not override branch gating.
            String resultPath = "nodes." + edge.getFrom() + ".output.result";
            String legacy = edge.getCondition().trim();
            if (legacy.matches(java.util.regex.Pattern.quote(resultPath) + "\\s*==\\s*(true|false)")) {
                return null;
            }
            return false;
        }
        if (upstream != null && (upstream.nodeType() == NodeType.CLASSIFIER
                || upstream.nodeType() == NodeType.CONDITION) && (handle == null || handle.isBlank())) {
            store.addWarning("分支出边缺少 sourceHandle，边未通行: " + edge.getFrom() + " -> " + edge.getTo());
            return false;
        }
        if (upstream != null && upstream.nodeType() == NodeType.CLASSIFIER) {
            return evaluateClassifierHandle(upstream, edge, handle, store);
        }
        if (upstream == null || upstream.nodeType() != NodeType.CONDITION) {
            return null;   // A non-condition sourceHandle such as out does not affect gating.
        }
        Boolean result = readConditionResult(store, edge.getFrom());
        boolean isTrueHandle = "true".equals(handle);
        boolean isFalseHandle = "false".equals(handle);
        if (result == null || (!isTrueHandle && !isFalseHandle)) {
            store.addWarning("condition 出边门控失败（sourceHandle=" + handle + "，上游输出"
                    + (result == null ? "缺失或 result 不是布尔值" : "可解析")
                    + "），边未通行: " + edge.getFrom() + " -> " + edge.getTo());
            return false;
        }
        return isTrueHandle ? result : !result;
    }

    /**
     * Gate dynamic classifier handles (Workflow 2.1 §3).
     *
     * <ul>
     *   <li>A class handle opens only on an exact match with {@code output.class}.</li>
     *   <li>{@code default} cannot open without a valid class either.</li>
     *   <li>Missing or unreadable classifier output closes every handle.</li>
     *   <li>An unconfigured class handle is rejected at runtime as well as at publish time.</li>
     * </ul>
     */
    private Boolean evaluateClassifierHandle(WorkflowNode upstream, WorkflowEdge edge,
                                             String handle, VariableStore store) {
        VariableStore.StoredOutput output = store.nodeOutput(edge.getFrom());
        if (output == null) {
            store.addWarning("classifier 出边门控失败（上游输出缺失），边未通行: "
                    + edge.getFrom() + " -> " + edge.getTo());
            return false;
        }

        Set<String> classes = configuredClassifierClasses(upstream);
        Object classValue = readClassifierClass(output);
        if (!(classValue instanceof String text) || !classes.contains(text) || "default".equals(text)) {
            store.addWarning("classifier 出边门控失败（类别缺失、未知或不可读），边未通行: "
                    + edge.getFrom() + " -> " + edge.getTo());
            return false;
        }

        if ("default".equals(handle)) {
            return false;
        }
        if (!classes.contains(handle)) {
            store.addWarning("classifier 出边 handle '" + handle + "' 不在配置类别中，边未通行: "
                    + edge.getFrom() + " -> " + edge.getTo());
            return false;
        }
        return handle.equals(classValue);
    }

    /** Sentinel for output that exists but cannot be interpreted. */
    private static final Object READ_UNREADABLE = new Object();

    private Object readClassifierClass(VariableStore.StoredOutput output) {
        Object value = output.value();
        if (value instanceof Map<?, ?> map) {
            return map.containsKey("class") ? map.get("class") : null;
        }
        Object parsed = ExpressionEvaluator.readJsonPath(output.json(), "class");
        if (parsed != null) {
            return parsed;
        }
        // If the output is not a Map, valid JSON could still omit class or set it to null.
        // Truncated previews and invalid JSON are unreadable and must fail closed.
        String json = output.json();
        if (json != null && (json.trim().startsWith("{") || json.trim().startsWith("["))) {
            Object root = ExpressionEvaluator.readJsonPath(json, "$");
            if (root instanceof Map<?, ?>) {
                return null;
            }
        }
        return READ_UNREADABLE;
    }

    private Set<String> configuredClassifierClasses(WorkflowNode node) {
        Set<String> names = new java.util.LinkedHashSet<>();
        java.util.List<Object> rows = node.configList("classes");
        if (rows == null) {
            return names;
        }
        for (Object row : rows) {
            if (row instanceof Map<?, ?> map && map.get("name") instanceof String name
                    && !name.isBlank()) {
                names.add(name);
            }
        }
        return names;
    }

    /** Read the condition result as a Boolean or a string equal to "true" or "false". */
    private Boolean readConditionResult(VariableStore store, String nodeKey) {
        VariableStore.StoredOutput output = store.nodeOutput(nodeKey);
        if (output == null) {
            return null;
        }
        Object value = output.value();
        if (value instanceof Map<?, ?> map) {
            return asBoolean(map.get("result"));
        }
        if (value == null) {
            return null;
        }
        return asBoolean(ExpressionEvaluator.readJsonPath(output.json(), "result"));
    }

    private static Boolean asBoolean(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            String text = s.trim();
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text)) {
                return false;
            }
        }
        return null;
    }

    // ==================================================================
    // End of wave and terminal states
    // ==================================================================

    /**
     * Decide whether execution continues after a wave.
     *
     * @return true to continue; false if the run has finished, suspended, or stopped
     */
    private boolean postWave(WorkflowRun run, WorkflowDefinition def, AtomicBoolean cancelled) {
        String runId = run.getId();
        WorkflowRun current = runRepository.findById(runId).orElse(null);
        if (current == null || TERMINAL_RUN.contains(current.getStatus())) {
            afterCommit(() -> cleanup(runId));
            return false;
        }
        if (Boolean.TRUE.equals(current.getCancelRequested())) {
            cancelRun(current, "cancelled", "user_cancelled");
            return false;
        }
        List<WorkflowNodeRun> rows = nodeRunRepository.findByRunId(runId);
        Map<String, WorkflowNodeRun> latest = DagScheduler.latestByKey(rows);

        if (abortFailedNode(current, def, latest)) {
            return false;
        }

        // Set the run to waiting only when every node in this wave is terminal or waiting (MF-9).
        if (properties.getEngine().isDurableResumeEnabled()
                && rows.stream().anyMatch(row -> "running".equals(row.getStatus()))) {
            // Known aborts above retain priority; unknown work never opens another wave.
            return false;
        }
        boolean anyWaiting = rows.stream().anyMatch(r -> "waiting".equals(r.getStatus()));
        if (anyWaiting && rows.stream().allMatch(
                r -> NODE_TERMINAL.contains(r.getStatus()) || "waiting".equals(r.getStatus()))) {
            Integer suspended = transactionTemplate.execute(status -> runRepository.suspendIfRunning(runId));
            if (suspended != null && suspended == 1) {
                publish(WorkflowEvent.of("RUN_WAITING", runId, null, "等待审批"));
                return false;
            }
            // If no row changed, the run has left running because of cancellation or another transition. The ten-second scanner rechecks it.
        }
        return true;
    }

    /** Apply the same failure decision after a wave and before resuming. Strict AI ignores partial and retry policies. */
    private boolean abortFailedNode(WorkflowRun run, WorkflowDefinition def,
                                          Map<String, WorkflowNodeRun> latest) {
        for (WorkflowNode node : def.getNodes()) {
            WorkflowNodeRun row = latest.get(node.getKey());
            if (row == null || !NODE_FAILED.contains(row.getStatus())) continue;
            if (node.nodeType() == NodeType.APPROVAL || "approval".equals(row.getNodeType())) {
                ApprovalFailure failure = approvalFailure(run.getId(), node, row);
                if (failure == ApprovalFailure.UNKNOWN) {
                    cancelRun(run, "failed", "approval_outcome_unknown");
                    return true;
                }
                if (failure == ApprovalFailure.REJECTED && !"continue".equals(def.onRejectionOrAbort())) {
                    cancelRun(run, "failed", "approval_rejected");
                    return true;
                }
            }
            if (isStrictAi(node) || (!DagScheduler.hasRetryRemaining(node, row)
                    && FailurePolicyResolver.ownFailure(node, def) == FailurePolicy.ABORT)) {
                cancelRun(run, "failed", "upstream_failed", "node_failed:" + node.getKey());
                return true;
            }
        }
        return false;
    }

    private enum ApprovalFailure { REJECTED, OTHER, UNKNOWN }

    /** A legacy attempt may lack a code, but only its own persisted decision can prove rejection. */
    private ApprovalFailure approvalFailure(String runId, WorkflowNode node, WorkflowNodeRun row) {
        if (node.nodeType() != NodeType.APPROVAL || !"approval".equals(row.getNodeType())
                || !runId.equals(row.getRunId()) || !node.getKey().equals(row.getNodeKey())
                || row.getAttempt() == null || row.getAttempt() < 1 || row.getTaskId() != null) {
            return ApprovalFailure.UNKNOWN;
        }
        String code = row.getErrorCode();
        if (row.getApprovalId() == null) {
            return DagScheduler.retryableAttempt(node.getType(), row) ? ApprovalFailure.OTHER : ApprovalFailure.UNKNOWN;
        }
        if (row.getApprovalId() < 1) return ApprovalFailure.UNKNOWN;
        var approval = approvalRepository.findById(row.getApprovalId()).orElse(null);
        if (approval == null || !row.getApprovalId().equals(approval.getId())
                || !runId.equals(approval.getRunId()) || !node.getKey().equals(approval.getNodeKey())
                || !"approval".equals(approval.getNodeType())
                || nodeRunRepository.countByRunIdAndApprovalId(runId, row.getApprovalId()) != 1) {
            return ApprovalFailure.UNKNOWN;
        }
        if ("failed".equals(row.getStatus()) && "rejected".equals(approval.getStatus())
                && (code == null || "approval_rejected".equals(code))) return ApprovalFailure.REJECTED;
        if ("failed".equals(row.getStatus()) && "timeout".equals(approval.getStatus())
                && (code == null || "approval_timeout".equals(code))) return ApprovalFailure.OTHER;
        if (("failed".equals(row.getStatus()) || "cancelled".equals(row.getStatus()))
                && "cancelled".equals(approval.getStatus()) && (code == null || "approval_cancelled".equals(code))) {
            return ApprovalFailure.OTHER;
        }
        return ApprovalFailure.UNKNOWN;
    }

    private boolean isStrictAi(WorkflowNode node) {
        return (node.nodeType() == NodeType.LLM || node.nodeType() == NodeType.AI_ANALYZE)
                && "json_schema_v1".equals(node.configString("outputMode"));
    }

    /** In one transaction, checkpoint the heartbeat, current wave nodes, and full scalar-variable snapshot (§3.7). */
    private void checkpoint(WorkflowRun run, WorkflowDefinition def) {
        VariableStore store = variableStores.get(run.getId());
        VariableStore.Snapshot snapshot = store != null
                ? store.snapshot() : new VariableStore.Snapshot("{}", false);
        List<String> runningKeys = nodeRunRepository.findByRunIdAndStatus(run.getId(), "running").stream()
                .map(WorkflowNodeRun::getNodeKey).toList();
        String runId = run.getId();
        String currentNodes = toJson(runningKeys);
        String variablesJson = snapshot.json();
        boolean truncated = snapshot.truncated();
        transactionTemplate.execute(status -> {
            runRepository.checkpointAtomically(runId, LocalDateTime.now(), currentNodes, variablesJson, truncated);
            return null;
        });
    }

    private void finalizeRun(WorkflowRun run) {
        terminalTransaction(() -> {
            finalizeRunInTransaction(run);
        });
    }

    private void finalizeRunInTransaction(WorkflowRun run) {
        String runId = run.getId();
        WorkflowRun current = runRepository.lockById(runId).orElse(null);
        if (current == null || TERMINAL_RUN.contains(current.getStatus())) {
            afterCommit(() -> cleanup(runId));
            return;
        }
        WorkflowDefinition def = loadDefinition(current.getVersionId());
        // Record skipped (not_reached) for nodes that never started.
        if (def != null) {
            Map<String, WorkflowNodeRun> latest = latestByKey(runId);
            for (WorkflowNode node : def.getNodes()) {
                if (!latest.containsKey(node.getKey())) {
                    insertTerminalRow(runId, node, "skipped", "not_reached");
                }
            }
        }
        Map<String, WorkflowNodeRun> latest = latestByKey(runId);
        boolean anyFailed = latest.values().stream().anyMatch(r -> NODE_FAILED.contains(r.getStatus()));
        String status = anyFailed ? "failed" : "succeeded";
        String error = latest.values().stream()
                .filter(r -> NODE_FAILED.contains(r.getStatus()))
                .map(WorkflowNodeRun::getErrorMessage)
                .filter(Objects::nonNull).findFirst().orElse(null);
        LocalDateTime finishedAt = LocalDateTime.now();
        long duration = elapsedMillis(runId, current.getStartedAt(), finishedAt);
        int finished = runRepository.finishRunAtomically(runId, status, finishedAt, duration,
                buildRunOutput(runId, def, latest), truncate(error, 1000), TERMINAL_RUN);
        afterCommit(() -> {
            try {
                if (finished == 1) {
                    publish(WorkflowEvent.of(anyFailed ? "RUN_FAILED" : "RUN_SUCCEEDED", runId, null,
                            anyFailed ? truncate(error, 200) : "运行完成"));
                }
            } finally {
                cleanup(runId);
            }
        });
    }

    /**
     * Run output contract (Workflow 2.0 §2.4).
     * With exactly one successful end node, prefer {@link VariableStore#runOutput()}
     * for the full object without preview truncation, then fall back to valid output_json.
     * Use the legacy aggregation of node output_json when the definition is missing, the
     * end node did not succeed or is unreadable, or there are multiple end nodes.
     */
    private String buildRunOutput(String runId, WorkflowDefinition def,
                                  Map<String, WorkflowNodeRun> latest) {
        if (def != null && def.getNodes() != null) {
            List<WorkflowNode> ends = def.getNodes().stream()
                    .filter(n -> n.nodeType() == NodeType.END)
                    .toList();
            if (ends.size() == 1) {
                WorkflowNodeRun endRow = latest.get(ends.get(0).getKey());
                if (endRow != null && "succeeded".equals(endRow.getStatus())) {
                    VariableStore store = variableStores.get(runId);
                    Object dedicated = store == null ? null : store.runOutput();
                    if (dedicated != null) {
                        return toJson(dedicated);
                    }
                    if (isValidJson(endRow.getOutputJson())) {
                        return endRow.getOutputJson();
                    }
                }
            }
        }
        Map<String, Object> output = new LinkedHashMap<>();
        long total = 0;
        for (WorkflowNodeRun row : latest.values()) {
            if (row.getOutputJson() == null) {
                continue;
            }
            output.put(row.getNodeKey(), row.getOutputJson());
            total += row.getOutputJson().length();
            if (total > 65536) {
                output.put("_truncated", "输出摘要超过 64KB，已停止汇总");
                break;
            }
        }
        return toJson(output);
    }

    /** Check whether output_json is valid JSON. An end-node preview may be truncated and cannot serve as full run output. */
    private boolean isValidJson(String json) {
        if (json == null || json.isBlank()) {
            return false;
        }
        try {
            return objectMapper.readTree(json) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private void failRun(WorkflowRun run, String reason) {
        String safeReason = sensitiveDataFilter.filter(reason);
        transactionTemplate.execute(status -> {
            LocalDateTime finishedAt = LocalDateTime.now();
            long duration = elapsedMillis(run.getId(), run.getStartedAt(), finishedAt);
            int finished = runRepository.finishRunAtomically(run.getId(), "failed", finishedAt, duration,
                    null, truncate(safeReason, 1000), TERMINAL_RUN);
            afterCommit(() -> {
                try {
                    if (finished == 1) {
                        publish(WorkflowEvent.of("RUN_FAILED", run.getId(), null, safeReason));
                    }
                } finally {
                    cleanup(run.getId());
                }
            });
            return null;
        });
    }

    // ==================================================================
    // Cancellation
    // ==================================================================

    /**
     * Cancel the workflow without assuming already dispatched jobs have stopped (B10).
     *
     * <p>Set job.status to 5 (cancelled). {@code TaskServiceImpl.reportJobResult}
     * drops late results because the job is already terminal. This requires no
     * cancellation message in the agent protocol (X4).</p>
     */
    public void requestCancel(String runId, Long userId) {
        var actor = executionUsers.requireActive(userId);
        terminalTransaction(() -> {
            int marked = runRepository.requestCancelAtomically(runId);
            if (marked == 0) {
                return;   // Cancellation is a no-op if the run is missing, already cancelled, or otherwise terminal.
            }
            WorkflowRun run = runRepository.findById(runId).orElse(null);
            if (run == null) {
                return;
            }
            List<String> taskIds = nodeRunRepository.findByRunId(runId).stream()
                    .map(WorkflowNodeRun::getTaskId).filter(Objects::nonNull).distinct().toList();
            // Audit the actor, run ID, and task IDs of the affected nodes (§3.10).
            auditLogService.logSync(userId, actor.getUsername(), "WORKFLOW_RUN_CANCEL", "workflow_run", runId,
                    "task_ids=" + taskIds, null, "success");
            cancelRunInTransaction(run, "cancelled", "user_cancelled", "user_cancelled");
        });
    }

    /**
     * Propagate cancellation or termination to outstanding work (§3.10 and §2.8).
     *
     * @param runStatus terminal status: cancelled, failed, or timeout
     * @param nodeReason cancellation reason for nodes that have not started or are waiting
     */
    public void cancelRun(WorkflowRun run, String runStatus, String nodeReason) {
        cancelRun(run, runStatus, nodeReason, nodeReason);
    }

    /**
     * @param runStatus terminal status: cancelled, failed, or timeout
     * @param nodeReason reason an unstarted or waiting node will not execute, for audit and UI
     * @param runError node or event that ended the run, stored in error_message
     */
    public void cancelRun(WorkflowRun run, String runStatus, String nodeReason, String runError) {
        terminalTransaction(() -> {
            cancelRunInTransaction(run, runStatus, nodeReason, runError);
        });
    }

    private void cancelRunInTransaction(WorkflowRun run, String runStatus, String nodeReason, String runError) {
        String runId = run.getId();
        String safeRunError = sensitiveDataFilter.filter(runError);
        String safeNodeReason = sensitiveDataFilter.filter(nodeReason);
        WorkflowRun current = runRepository.lockById(runId).orElse(null);
        if (current == null) {
            afterCommit(() -> cleanup(runId));
            return;
        }
        if (TERMINAL_RUN.contains(current.getStatus())) {
            afterCommit(() -> cleanup(runId));
            return;
        }
        LocalDateTime finishedAt = LocalDateTime.now();
        long duration = elapsedMillis(runId, current.getStartedAt(), finishedAt);
        int finished = runRepository.finishRunAtomically(runId, runStatus, finishedAt, duration,
                null, truncate(safeRunError, 1000), TERMINAL_RUN);
        if (finished == 0) {
            afterCommit(() -> cleanup(runId));
            return;   // Another thread already recorded a terminal state. Keep its outcome if cancellation and recovery raced.
        }

        // 1. Cancel unstarted and waiting nodes in bulk.
        nodeRunRepository.cancelUnfinishedNodes(runId, safeNodeReason);

        // 2. Record cancelled rows for nodes that never started so the run details can explain why.
        WorkflowDefinition def = loadDefinition(current.getVersionId());
        if (def != null) {
            Map<String, WorkflowNodeRun> latest = latestByKey(runId);
            for (WorkflowNode node : def.getNodes()) {
                if (!latest.containsKey(node.getKey())) {
                    insertTerminalRow(runId, node, "cancelled", safeNodeReason);
                }
            }
        }

        // 3. Mark dispatched jobs cancelled so terminal-state checks discard their late results.
        cancelDispatchedJobs(runId);

        // 4. Clean up dangling approvals (SF-7).
        approvalRepository.cancelPendingByRunId(runId);

        afterCommit(() -> {
            AtomicBoolean flag = cancelFlags.get(runId);
            if (flag != null) {
                flag.set(true);
            }
            try {
                publish(WorkflowEvent.of("cancelled".equals(runStatus) ? "RUN_CANCELLED" : "RUN_FAILED",
                        runId, null, safeRunError));
            } finally {
                cleanup(runId);
            }
        });
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private void cancelDispatchedJobs(String runId) {
        LocalDateTime now = LocalDateTime.now();
        Set<String> taskIds = nodeRunRepository.findByRunId(runId).stream()
                .map(WorkflowNodeRun::getTaskId).filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        for (String taskId : taskIds) {
            for (Job job : jobRepository.findByTaskId(taskId)) {
                if (job.getStatus() != null && job.getStatus() < 2) {
                    int cancelled = jobRepository.finalizeJobAtomically(job.getId(), 5, null,
                            "[SYSTEM] 工作流运行已取消：作业无法远程中止，将在主机侧继续执行完毕，其结果会被丢弃", now);
                    if (cancelled == 1) {
                        log.info("job {} 已逻辑取消（agent 侧无 cancel 消息，X4）", job.getId());
                    }
                }
            }
        }
    }

    // ==================================================================
    // Helpers
    // ==================================================================

    private List<WorkflowNode> dagSchedulerFindReady(WorkflowDefinition def,
                                                     Map<String, WorkflowNodeRun> latest, String runId) {
        return DagScheduler.findReady(def, latest, node -> {
            Map<String, Instant> runDue = retryDue.get(runId);
            Instant due = runDue == null ? null : runDue.get(node.getKey());
            return due == null || !Instant.now().isBefore(due);
        }).stream().filter(node -> def.inEdges(node.getKey()).stream().noneMatch(edge -> {
            WorkflowNode source = def.nodeByKey(edge.getFrom());
            WorkflowNodeRun row = latest.get(edge.getFrom());
            if (source == null || row == null || !("failed".equals(row.getStatus())
                    || "timeout".equals(row.getStatus()))) {
                return false;
            }
            return DagScheduler.hasRetryRemaining(source, row);
        })).toList();
    }

    /** Record the attempt's terminal state, refresh variables, and publish the event. */
    private void finishNode(VariableStore store, WorkflowRun run, WorkflowNodeRun row, String status,
                            String errorCode, String errorMessage, String warningMessage) {
        finishNode(store, run, row, status, errorCode, errorMessage, warningMessage, null);
    }

    private void finishNode(VariableStore store, WorkflowRun run, WorkflowNodeRun row, String status,
                            String errorCode, String errorMessage, String warningMessage, RecoveryAttemptRef ref) {
        finishNode(store, null, run, row, status, errorCode, errorMessage, warningMessage, ref);
    }

    private void finishNode(VariableStore store, VariableStore attemptStore, WorkflowRun run, WorkflowNodeRun row,
                            String status, String errorCode, String errorMessage, String warningMessage,
                            RecoveryAttemptRef ref) {
        finishNode(store, attemptStore, run, row, status, errorCode, errorMessage, warningMessage, false, ref);
    }

    private boolean finishNode(VariableStore store, VariableStore attemptStore, WorkflowRun run, WorkflowNodeRun row,
                            String status, String errorCode, String errorMessage, String warningMessage,
                            boolean preserveApprovalBinding, RecoveryAttemptRef ref) {
        if (ref != null && "RECOVERY_SUBMISSION_REJECTED".equals(errorCode)) return false;
        State recoveryState = null;
        if (ref != null) {
            recoveryState = errorCode == null && ("succeeded".equals(status) || "skipped".equals(status))
                    ? State.SUCCEEDED : State.UNCERTAIN;
        }
        VariableStore.StoredOutput output = attemptStore == null ? null : attemptStore.nodeOutput(row.getNodeKey());
        String warning = warningMessage;
        long duration = WorkflowElapsedTime.nonNegativeMillis(row.getStartedAt(), LocalDateTime.now());
        String error = errorCode == null ? null
                : truncate(errorCode + ": " + (errorMessage == null ? "" : errorMessage), 1000);

        // If cancellation or timeout finalized the run first, mark the node cancelled even if its executor succeeded.
        // The propagation rule (§3.10) applies even if the executor did not check the cancellation flag.
        String effectiveStatus = status;
        if (ref != null && "approval".equals(row.getNodeType()) && "approval_cancelled".equals(errorCode)) {
            effectiveStatus = "cancelled";
        }
        if (("succeeded".equals(status) || "skipped".equals(status))
                && runRepository.findById(run.getId())
                        .map(current -> TERMINAL_RUN.contains(current.getStatus())
                                || Boolean.TRUE.equals(current.getCancelRequested())).orElse(true)) {
            effectiveStatus = "cancelled";
            error = "run 已终态，节点结果作废";
        }
        if (!"succeeded".equals(effectiveStatus)) {
            output = null;
        }
        String filteredError = truncate(sensitiveDataFilter.filter(error), 1000);
        int updated = attemptAllocator.finishAttempt(row, AttemptAllocator.AttemptResult.builder()
                .status(effectiveStatus)
                // Persist the executor's rendered parameters alongside the attempt's terminal state (MF-13).
                // They are not available at startAttempt; this UPDATE records them in input_json.
                .inputJson(row.getInputJson())
                .outputJson(output == null ? null : truncate(output.json(), 262144))
                .outputSha256(output == null ? null : output.sha256())
                .previewSha256(output == null ? null : output.previewSha256())
                .rawParams(row.getRawParams())
                .artifactIds(row.getArtifactIds())
                // Redact expression text and upstream values before persisting errors. Filter them again for display.
                .errorMessage(filteredError)
                .warningMessage(truncate(sensitiveDataFilter.filter(warning), 1000))
                .agentVersions(row.getAgentVersions())
                .taskId(row.getTaskId())
                .approvalId(row.getApprovalId())
                .cancelDelivered(false)
                .durationMs(duration)
                .build(), outcome -> publishStaleNode(row.getRunId(), row.getNodeKey(), outcome),
                preserveApprovalBinding, ref, recoveryState, errorCode);
        if (updated == 0) {
            log.info("迟到结果被丢弃（attempt 已终态或被并发收尾）: run={} node={} attempt={}",
                    run.getId(), row.getNodeKey(), row.getAttempt());
            return false;
        }
        if ("succeeded".equals(effectiveStatus) && attemptStore != null) {
            store.mergeAttempt(attemptStore, row.getNodeKey());
        }
        store.putNodeStatus(row.getNodeKey(), effectiveStatus, duration, row.getAttempt());
        publish(WorkflowEvent.of(switch (effectiveStatus) {
            case "succeeded" -> "NODE_SUCCEEDED";
            case "skipped" -> "NODE_SKIPPED";
            case "cancelled" -> "NODE_CANCELLED";
            default -> "NODE_FAILED";
        }, run.getId(), row.getNodeKey(), effectiveStatus.equals("succeeded") ? null : filteredError));
        return true;
    }

    void publishStaleNode(String runId, String nodeKey, String outcome) {
        publish(WorkflowEvent.of("cancelled".equals(outcome) ? "NODE_CANCELLED" : "NODE_FAILED",
                runId, nodeKey, null));
    }

    /** Reread after the entire transaction rolls back. Retrying inside an outer transaction is unsafe. */
    private void terminalTransaction(Runnable action) {
        boolean participating = TransactionSynchronizationManager.isActualTransactionActive();
        for (int attempt = 0; ; attempt++) {
            try {
                transactionTemplate.executeWithoutResult(tx -> action.run());
                return;
            } catch (TerminalRowConflict e) {
                if (participating || attempt >= 2) {
                    throw e;
                }
                log.debug("终态留痕冲突，回滚整个事务后重试: attempt={}", attempt + 1);
            }
        }
    }

    private void insertStandaloneTerminalRow(String runId, WorkflowNode node, String status, String reason,
                                             String eventType) {
        terminalTransaction(() -> {
            if (runRepository.lockById(runId).isPresent() && insertTerminalRow(runId, node, status, reason)
                    && eventType != null) {
                afterCommit(() -> publish(WorkflowEvent.of(eventType, runId, node.getKey(), reason)));
            }
        });
    }

    /** Commit audit evidence and terminal state together; handle conflicts at the transaction boundary. */
    private boolean insertTerminalRow(String runId, WorkflowNode node, String status, String reason) {
        // An existing attempt row means a concurrent claim won or the audit record was already written. Do not insert a duplicate.
        if (nodeRunRepository.findByRunIdAndNodeKeyAndAttempt(runId, node.getKey(), 1).isPresent()) {
            log.debug("终态留痕跳过（已有 attempt=1 行）: run={} node={} status={}", runId, node.getKey(), status);
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        WorkflowNodeRun row = new WorkflowNodeRun();
        row.setId("wnr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        row.setRunId(runId);
        row.setNodeKey(node.getKey());
        row.setNodeType(node.getType());
        row.setAttempt(1);
        row.setStatus(status);
        if ("cancelled".equals(status)) row.setErrorCode("NODE_CANCELLED");
        row.setErrorMessage(truncate(reason, 1000));
        row.setStartedAt(now);
        row.setFinishedAt(now);
        try {
            nodeRunRepository.saveAndFlush(row);
            return true;
        } catch (DataIntegrityViolationException e) {
            if (isNodeRunUniqueConflict(e)) {
                throw new TerminalRowConflict(e);
            }
            throw e;
        }
    }

    private static boolean isNodeRunUniqueConflict(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql &&
                    ("23505".equals(sql.getSQLState()) ||
                            ("23000".equals(sql.getSQLState()) && sql.getErrorCode() == 1062))) {
                String message = sql.getMessage();
                if (message != null && java.util.regex.Pattern.compile(
                        "(?i)(?<![a-z0-9_])uk_node_run(?:_index_[a-z0-9]+)?(?![a-z0-9_])")
                        .matcher(message).find()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final class TerminalRowConflict extends RuntimeException {
        private TerminalRowConflict(Throwable cause) {
            super(cause);
        }
    }

    private Map<String, WorkflowNodeRun> latestByKey(String runId) {
        return DagScheduler.latestByKey(nodeRunRepository.findByRunId(runId));
    }

    private WorkflowDefinition loadDefinition(Long versionId) {
        Optional<String> json = versionRepository.findDefinition(versionId);
        if (json.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readValue(json.get(), WorkflowDefinition.class);
        } catch (Exception e) {
            log.error("定义反序列化失败: versionId={} err={}", versionId, e.getMessage());
            return null;
        }
    }

    /** Release in-memory state when a run becomes terminal so the maps do not grow indefinitely. */
    private void cleanup(String runId) {
        ReentrantLock lock = lockFor(runId);
        if (!lock.tryLock()) {
            deferredCleanup.add(runId);
            // Close the race with the execution thread releasing its lock.
            if (!lock.tryLock()) {
                return;
            }
        }
        try {
            deferredCleanup.remove(runId);
            cancelFlags.remove(runId);
            runStartNanos.remove(runId);
            variableStores.remove(runId);
            retryDue.remove(runId);
            pendingWakeups.remove(runId);
        } finally {
            lock.unlock();
        }
    }

    private long elapsedMillis(String runId, LocalDateTime startedAt, LocalDateTime finishedAt) {
        Long monotonicStart = runStartNanos.get(runId);
        if (monotonicStart != null) {
            return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                    Math.max(0L, System.nanoTime() - monotonicStart));
        }
        // After a process restart the monotonic start is unavailable; retain the persisted
        // wall-clock fallback, clamped in case the host clock moved backwards.
        return WorkflowElapsedTime.nonNegativeMillis(startedAt, finishedAt);
    }

    /** Runs registered after tryLock failed, for the ten-second scanner to pick up. */
    public java.util.Set<String> pendingWakeups() {
        return pendingWakeups;
    }

    public VariableStore variableStore(String runId) {
        return variableStores.computeIfAbsent(runId, k -> new VariableStore());
    }

    /** Seed run-level inputs when triggering a run. This is their only entry point into the scalar variable store. */
    public void initVariables(WorkflowRun run, WorkflowDefinition def, Map<String, Object> input) {
        Map<String, Object> inputCopy = input == null ? Map.of() : new LinkedHashMap<>(input);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                throw new IllegalStateException("variable initialization requires transaction synchronization");
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    initializeCommittedVariables(run, def, inputCopy);
                }
            });
        } else {
            initializeCommittedVariables(run, def, inputCopy);
        }
    }

    private void seedVariables(VariableStore store, WorkflowRun run, Map<String, Object> input) {
        store.putRunMetadata("run.id", run.getId());
        String workflowName = run.getWorkflowId() == null ? null
                : workflowRepository.findById(run.getWorkflowId())
                        .map(com.easyshell.server.model.entity.Workflow::getName).orElse(null);
        store.putRunMetadata("run.workflowName",
                workflowName != null ? workflowName : run.getWorkflowId());
        store.putRunMetadata("run.startedBy", run.getStartedBy());
        store.putRunMetadata("run.triggerType", run.getTriggerType());
        if (input != null) {
            input.forEach((key, value) -> store.putInput(key, value));
        }
    }

    /**
     * If the run has no in-memory variable store, reconstruct {@code run.input.*}
     * and run metadata from {@code input_json} and the versioned definition.
     *
     * <p>{@code WorkflowPendingWakeupScanner} starts queued runs and the recovery scanner
     * resumes runs with expired heartbeats. Both bypass the immediate start path in
     * {@code WorkflowRunService}, so seeding inputs here prevents downstream nodes from
     * treating them as absent.</p>
     */
    public void initVariablesIfAbsent(WorkflowRun run) {
        if (run == null || run.getId() == null) {
            return;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("variable recovery cannot publish inside a transaction");
        }
        initializeCommittedVariables(run, null, null);
    }

    private void initializeCommittedVariables(WorkflowRun run, WorkflowDefinition suppliedDefinition,
                                              Map<String, Object> suppliedInput) {
        ReentrantLock lock = lockFor(run.getId());
        lock.lock();
        try {
            VariableStore handle = variableStore(run.getId());
            WorkflowDefinition def = executionDefinitions.load(run);
            if (handle.isInitialized()) return;
            if (def == null) {
                return;
            }
            VariableStore candidate = new VariableStore();
            seedVariables(candidate, run, suppliedInput != null ? suppliedInput : parseRunInput(run.getInputJson()));
            if (def.getNodes() != null) {
                restoreSucceededNodeOutputs(run.getId(), def, candidate);
            }
            handle.publishInitialized(candidate);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Restore successful node outputs from {@code workflow_node_run} before resuming.
     *
     * <p>After a restart or a queued start, the variable store is empty. Rehydrate
     * output_json via {@link VariableStore#putNodeOutput}, including outputVar aliases.
     * If a condition output cannot be restored or its completeness cannot be verified,
     * fail with VARIABLE_RESTORE_FAILED before following any downstream branch.</p>
     */
    private boolean initVariablesIfAbsentOrFail(WorkflowRun run) {
        if (run != null && TERMINAL_RUN.contains(run.getStatus())) {
            return true;   // driveLocked cleans up terminal runs. Do not report a new RUN_FAILED event if variable restoration fails.
        }
        try {
            initVariablesIfAbsent(run);
            return true;
        } catch (NodeFailedException e) {
            // Terminate explicitly on restoration failure. Continuing silently would leave both condition branches closed.
            failRun(run, e.getCode() + ": " + e.getMessage());
            return false;
        }
    }

    private void restoreSucceededNodeOutputs(String runId, WorkflowDefinition def, VariableStore store) {
        Map<String, WorkflowNodeRun> latest = latestByKey(runId);
        for (WorkflowNode node : def.getNodes()) {
            WorkflowNodeRun row = latest.get(node.getKey());
            if (row == null || !"succeeded".equals(row.getStatus())) {
                continue;
            }
            String json = row.getOutputJson();
            if (json == null || row.getOutputSha256() == null || row.getPreviewSha256() != null
                    || !row.getOutputSha256().equals(sha256Output(json))) {
                throw restoreFailure(node);
            }
            Object parsed;
            try {
                parsed = objectMapper.readerFor(Object.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(json);
                // putNodeOutput serializes again with its own default mapper. Reject values
                // that would change on that round trip rather than invent a new fingerprint.
                if (parsed == null || !json.equals(new ObjectMapper().writeValueAsString(parsed))) {
                    throw restoreFailure(node);
                }
            } catch (NodeFailedException e) {
                throw e;
            } catch (Exception e) {
                throw restoreFailure(node);
            }
            if (node.nodeType() == NodeType.CONDITION) {
                Object result = parsed instanceof Map<?, ?> map ? map.get("result") : null;
                if (!(result instanceof Boolean)) {
                    throw new NodeFailedException("VARIABLE_RESTORE_FAILED",
                            "条件节点 " + node.getKey() + " 的已成功输出无法恢复（result 缺失或非布尔值）");
                }
            }
            VariableStore.StoredOutput restored = store.putNodeOutput(node.getKey(), node.getOutputVar(), parsed);
            if (restored.truncated() || !row.getOutputSha256().equals(restored.sha256())) {
                throw restoreFailure(node);
            }
            store.putNodeStatus(node.getKey(), row.getStatus(), row.getDurationMs(), row.getAttempt());
            if (node.nodeType() == NodeType.END) store.setRunOutput(parsed);
        }
    }

    private NodeFailedException restoreFailure(WorkflowNode node) {
        return new NodeFailedException("VARIABLE_RESTORE_FAILED",
                "节点 " + node.getKey() + " 的已成功输出无法证明完整并恢复");
    }

    private String sha256Output(String json) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(json.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private Map<String, Object> parseRunInput(String json) {
        if (json == null || json.isBlank()) {
            throw new NodeFailedException("WORKFLOW_INPUT_INVALID", "保存的运行输入缺失，禁止继续执行");
        }
        try {
            Map<String, Object> input = objectMapper.readerFor(
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {})
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(json);
            if (input == null) throw new IllegalArgumentException();
            return input;
        } catch (Exception e) {
            // Jackson's exception message can include source input; do not log it.
            throw new NodeFailedException("WORKFLOW_INPUT_INVALID", "保存的运行输入损坏，禁止继续执行");
        }
    }

    private void publish(WorkflowEvent event) {
        if (eventSink != null) {
            try {
                eventSink.accept(event);
            } catch (Exception e) {
                log.warn("事件出口异常: {}", e.getMessage());
            }
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
