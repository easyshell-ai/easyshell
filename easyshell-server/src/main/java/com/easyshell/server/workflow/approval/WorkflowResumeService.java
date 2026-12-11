package com.easyshell.server.workflow.approval;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.engine.WorkflowEngine;
import com.easyshell.server.workflow.engine.WorkflowRecoveryClaimService;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Suspend and resume workflows for approval (§3.8). The database is authoritative.
 *
 * <p>Decisions wake the local JVM through {@link #submitResume} after commit.
 * Cross-JVM Redis publish is deferred to M2. {@link #scanWakeups} checks the
 * database every ten seconds as a fallback. Decision and cancellation race on
 * approval state and version: only the first update succeeds. Resumption likewise
 * checks that the run is still waiting and does nothing for a terminal run.</p>
 */
@Slf4j
@Service
public class WorkflowResumeService {

    private static final List<String> TERMINAL_RUN = List.of("succeeded", "failed", "cancelled", "timeout");

    private final WorkflowApprovalStore approvalStore;
    private final WorkflowRunRepository runRepository;
    private final WorkflowNodeRunRepository nodeRunRepository;
    private final WorkflowEngine engine;
    private final AuditLogService auditLogService;
    private final WorkflowProperties properties;

    private WorkflowRecoveryClaimService recoveryClaims;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.workflow.service.WorkflowDispatchApprovalAccessService dispatchIntentCheck;

    private static final int DURABLE_SCAN_LIMIT = 100;
    // Discovery position only, never execution authority. Failed candidates also advance it.
    private String durableScanAfterRunId;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRecoveryClaims(WorkflowRecoveryClaimService recoveryClaims) {
        this.recoveryClaims = recoveryClaims;
    }

    /** Use an explicit REQUIRED transaction to commit the decision and its audit together. */
    private final TransactionTemplate transactionTemplate;

    public WorkflowResumeService(WorkflowApprovalStore approvalStore,
                                 WorkflowRunRepository runRepository,
                                 WorkflowNodeRunRepository nodeRunRepository,
                                 WorkflowEngine engine,
                                 AuditLogService auditLogService,
                                 WorkflowProperties properties,
                                 PlatformTransactionManager transactionManager) {
        this.approvalStore = approvalStore;
        this.runRepository = runRepository;
        this.nodeRunRepository = nodeRunRepository;
        this.engine = engine;
        this.auditLogService = auditLogService;
        this.properties = properties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * Record an approval decision without running the workflow driver (MF-8).
     *
     * <p>In one transaction, update the approval conditionally and audit it
     * synchronously. Resume only after commit so the engine sees the committed decision.</p>
     *
     * @param decision approved or rejected
     * @return the updated approval row
     * @throws BusinessException for 409 APPROVAL_DECIDED or 404 APPROVAL_NOT_FOUND
     */
    public WorkflowApproval decide(Long approvalId, String decision, Long decidedBy, String comment) {
        return transactionTemplate.execute(status ->
                decideInTransaction(approvalId, decision, decidedBy, comment));
    }

    private WorkflowApproval decideInTransaction(Long approvalId, String decision, Long decidedBy,
                                                 String comment) {
        WorkflowApproval approval = approvalStore.findById(approvalId)
                .orElseThrow(() -> new BusinessException(404, "APPROVAL_NOT_FOUND"));
        var actor = users.requireActive(decidedBy);
        if ("script-exec".equals(approval.getNodeType())) {
            WorkflowRun run = runRepository.findById(approval.getRunId())
                    .orElseThrow(() -> new BusinessException(404, "RUN_NOT_FOUND"));
            if (!decidedBy.equals(run.getStartedBy())) {
                throw new BusinessException(403, "WORKFLOW_CONFIRMATION_ACCOUNT_MISMATCH");
            }
            if ("approved".equals(decision) && !dispatchIntentCheck.canConfirm(decidedBy, approval)) {
                throw new BusinessException(403, "WORKFLOW_DISPATCH_INTENT_INVALID: 最终派发意图无法验证");
            }
        }
        if (!"approved".equals(decision) && !"rejected".equals(decision)) {
            throw new BusinessException(400, "WORKFLOW_PARAM_INVALID: decision 必须是 approved / rejected");
        }
        // Return the refreshed approval row, including the incremented version.
        // Do not mutate the managed approval in place. A later flush would issue an UPDATE
        // with the old version and misreport a successful decision as an optimistic-lock conflict.
        WorkflowApproval decided = approvalStore.decide(approvalId, decision, decidedBy, comment);
        if (decided == null) {
            throw new BusinessException(409, "APPROVAL_DECIDED");
        }

        // One of six high-risk events: audit synchronously and fail the decision if the audit write fails (C-13).
        auditLogService.logSync(decidedBy, actor.getUsername(),
                "approved".equals(decision) ? "WORKFLOW_APPROVE" : "WORKFLOW_REJECT",
                "workflow_approval", String.valueOf(approvalId),
                "run=" + decided.getRunId() + ", node=" + decided.getNodeKey()
                        + ", decision=" + decision, null, "success");

        String runId = decided.getRunId();
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("审批决策必须支持事务提交后恢复");
        }
        TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        submitResume(runId);
                    }
                });
        return decided;
    }

    /** Wakeup path 1: event within the same JVM. */
    public void submitResume(String runId) {
        engine.submitResume(runId);
    }

    /**
     * Wakeup path 3: every ten seconds, scan for runs with waiting nodes and try to resume them.
     *
     * <p>Derive waiting nodes from {@code workflow_node_run}, not a run-level
     * waiting_node_key, so missed events and restarts do not lose waiting state (MF-9).</p>
     */
    @Scheduled(fixedDelayString = "${easyshell.workflow.engine.wakeup-interval-sec:10}000",
            initialDelay = 5000)
    public synchronized void scanWakeups() {
        if (!properties.getEngine().isAutomaticRecoveryEnabled()
                && !properties.getEngine().isDurableResumeEnabled()) {
            return;
        }
        if (properties.getEngine().isDurableResumeEnabled()) {
            scanDurableWakeups();
            return;
        }
        List<com.easyshell.server.model.entity.WorkflowNodeRun> waiting = nodeRunRepository.findByStatus("waiting");
        Set<String> runIds = new java.util.HashSet<>();
        for (com.easyshell.server.model.entity.WorkflowNodeRun row : waiting) {
            runIds.add(row.getRunId());
        }
        for (String runId : runIds) {
            try {
                resumeIfReady(runId);
            } catch (Exception e) {
                log.warn("兜底恢复失败: run={}", safeRunId(runId));
            }
        }
        // Include runs deferred after tryLock failed so they are not silently dropped (§3.8 v3).
        for (String runId : engine.pendingWakeups()) {
            Optional<WorkflowRun> run = runRepository.findById(runId);
            if (run.isPresent() && !TERMINAL_RUN.contains(run.get().getStatus())) {
                try {
                    resumeIfReady(runId);
                } catch (Exception e) {
                    log.warn("兜底恢复失败: run={}", safeRunId(runId));
                }
            }
        }
    }

    private void scanDurableWakeups() {
        List<String> candidates;
        try {
            candidates = nodeRunRepository.findWaitingRunIdsAfter(durableScanAfterRunId,
                    org.springframework.data.domain.PageRequest.of(0, DURABLE_SCAN_LIMIT));
        } catch (RuntimeException failure) {
            log.warn("持久审批唤醒候选读取失败");
            return;
        }
        Set<String> seen = new java.util.HashSet<>();
        for (String runId : candidates.stream().limit(DURABLE_SCAN_LIMIT).toList()) {
            durableScanAfterRunId = runId;
            if (!seen.add(runId)) continue;
            try {
                resumeIfReady(runId);
            } catch (RuntimeException failure) {
                // Submission rejection leaves waiting untouched; a later cursor pass retries it.
                log.warn("持久审批唤醒提交失败: run={}", safeRunId(runId));
            }
        }
        if (candidates.size() < DURABLE_SCAN_LIMIT) durableScanAfterRunId = null;
    }

    private static String safeRunId(String runId) {
        return runId != null && runId.matches("[A-Za-z0-9_-]{1,64}") ? runId : "<invalid>";
    }

    /**
     * Resume one run. Durable recovery submits a candidate asynchronously; legacy recovery executes synchronously.
     *
     * <p>Resume only when every waiting node has a decision. If any approval remains
     * pending, defer the whole run to the next scan rather than partially resuming it.</p>
     */
    public void resumeIfReady(String runId) {
        WorkflowRun run = runRepository.findById(runId).orElse(null);
        if (run == null || TERMINAL_RUN.contains(run.getStatus()) || !Boolean.FALSE.equals(run.getCancelRequested())) {
            return;
        }
        if (properties.getEngine().isDurableResumeEnabled()
                && (!"waiting".equals(run.getStatus()) || recoveryClaims == null
                    || recoveryClaims.hasActiveBatch(runId))) {
            return;
        }
        List<com.easyshell.server.model.entity.WorkflowNodeRun> waiting =
                nodeRunRepository.findByRunIdAndStatus(runId, "waiting");
        if (waiting.isEmpty()) {
            return;
        }
        for (com.easyshell.server.model.entity.WorkflowNodeRun row : waiting) {
            if (row.getApprovalId() == null) {
                return;
            }
            Optional<WorkflowApproval> approval = approvalStore.findById(row.getApprovalId());
            if (approval.isEmpty() || !java.util.Objects.equals(runId, approval.get().getRunId())
                    || !java.util.Objects.equals(row.getNodeKey(), approval.get().getNodeKey())
                    || !java.util.Objects.equals(row.getNodeType(), approval.get().getNodeType())
                    || approval.get().getStatus() == null
                    || !Set.of("approved", "rejected", "timeout", "cancelled").contains(approval.get().getStatus())) {
                return;   // An approval is still pending.
            }
        }
        if (properties.getEngine().isDurableResumeEnabled()) {
            engine.submitResume(runId);
        } else {
            engine.resumeRun(runId);
        }
    }
}
