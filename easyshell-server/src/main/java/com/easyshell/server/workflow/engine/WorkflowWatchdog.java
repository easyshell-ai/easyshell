package com.easyshell.server.workflow.engine;

import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.approval.WorkflowApprovalStore;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Workflow watchdog (§3.10, four timeout levels and recovery for stuck attempts).
 *
 * <p>Scan run timeouts ({@code started_at + timeout < now}, default 3600 seconds),
 * approval timeouts at expires_at (resume applies onTimeout), and stale attempts
 * (mark timeout and drive again; disabled by default because side effects may be
 * unknown). Task-level timeouts already come from
 * {@code TaskServiceImpl.timeoutStaleJobs()} and are not duplicated here.</p>
 */
@Slf4j
@Component
public class WorkflowWatchdog {

    private static final List<String> ACTIVE_RUN = List.of("pending", "queued", "running");

    private final WorkflowRunRepository runRepository;
    private final WorkflowNodeRunRepository nodeRunRepository;
    private final WorkflowApprovalRepository approvalRepository;
    private final WorkflowVersionRepository versionRepository;
    private final WorkflowApprovalStore approvalStore;
    private final WorkflowEngine engine;
    private final AuditLogService auditLogService;
    private final WorkflowProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * Use an explicit transaction. The workflow-scheduler- thread has no bound
     * transaction, and Hibernate rejects the {@code @Modifying} UPDATE that finishes
     * a stuck attempt without one.
     */
    private final TransactionTemplate transactionTemplate;

    public WorkflowWatchdog(WorkflowRunRepository runRepository,
                            WorkflowNodeRunRepository nodeRunRepository,
                            WorkflowApprovalRepository approvalRepository,
                            WorkflowVersionRepository versionRepository,
                            WorkflowApprovalStore approvalStore,
                            WorkflowEngine engine,
                            AuditLogService auditLogService,
                            WorkflowProperties properties,
                            ObjectMapper objectMapper,
                            PlatformTransactionManager transactionManager) {
        this.runRepository = runRepository;
        this.nodeRunRepository = nodeRunRepository;
        this.approvalRepository = approvalRepository;
        this.versionRepository = versionRepository;
        this.approvalStore = approvalStore;
        this.engine = engine;
        this.auditLogService = auditLogService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Scheduled(fixedDelayString = "${easyshell.workflow.engine.watchdog-interval-sec:30}000",
            initialDelay = 20000)
    public void scan() {
        try {
            timeoutRuns();
            expireDispatchApprovals();
            expireApprovals();
            if (properties.getEngine().isAutomaticRecoveryEnabled()) {
                if (!properties.getEngine().isDurableResumeEnabled()) {
                    timeoutStaleAttempts();
                }
            }
        } catch (Exception e) {
            log.error("看门狗扫描异常: {}", e.getMessage(), e);
        }
    }

    /** Known unexecuted approval waits can expire without enabling recovery of unknown work. */
    private void expireDispatchApprovals() {
        if (!properties.getApproval().isDispatchEnabled()) return;
        for (WorkflowApproval approval : approvalRepository.findByStatusAndExpiresAtBefore("pending", LocalDateTime.now())) {
            if (!"script-exec".equals(approval.getNodeType())) continue;
            transactionTemplate.executeWithoutResult(tx -> {
                WorkflowRun run = runRepository.lockById(approval.getRunId()).orElse(null);
                if (run == null || !List.of("running", "waiting").contains(run.getStatus())) return;
                if (approvalStore.expire(approval.getId())) {
                    engine.cancelRun(run, "timeout", "dispatch_approval_timeout", "派发审批已过期，命令未执行");
                }
            });
        }
    }

    /** 1. Run timeout. Approval expires_at handles waiting runs. */
    private void timeoutRuns() {
        LocalDateTime deadline = LocalDateTime.now()
                .minusSeconds(properties.getEngine().getDefaultRunTimeoutSec());
        for (WorkflowRun run : runRepository.findByStatusInAndStartedAtBefore(ACTIVE_RUN, deadline)) {
            log.warn("run 级超时: run={} startedAt={}", run.getId(), run.getStartedAt());
            engine.cancelRun(run, "timeout", "run_timeout");
            auditLogService.logSync(null, "SYSTEM", "WORKFLOW_RUN_TIMEOUT", "workflow_run",
                    run.getId(), "run 级超时，已置 timeout", null, "warning");
        }
    }

    /** 2. At expires_at, time out the approval and wake the run so the node applies onTimeout. */
    private void expireApprovals() {
        LocalDateTime now = LocalDateTime.now();
        for (WorkflowApproval approval : approvalRepository.findByStatusAndExpiresAtBefore("pending", now)) {
            if (!"approval".equals(approval.getNodeType())) continue;
            if (approvalStore.expire(approval.getId())) {
                log.warn("审批超时: approval={} run={} node={}", approval.getId(), approval.getRunId(),
                        approval.getNodeKey());
                if (properties.getEngine().isDurableResumeEnabled()) {
                    engine.submitResume(approval.getRunId());
                } else {
                    engine.resumeRun(approval.getRunId());
                }
            }
        }
    }

    /**
     * 3. Recover a stuck attempt that has remained running past the node's timeoutSec,
     * for example after its executor stopped making progress. Mark it timeout and
     * drive again so downstream failure policy can resolve it instead of permanently
     * blocking later waves.
     */
    private void timeoutStaleAttempts() {
        LocalDateTime now = LocalDateTime.now();
        Map<String, List<WorkflowNodeRun>> byRun = new java.util.LinkedHashMap<>();
        for (WorkflowNodeRun row : nodeRunRepository.findByStatus("running")) {
            byRun.computeIfAbsent(row.getRunId(), k -> new java.util.ArrayList<>()).add(row);
        }
        for (Map.Entry<String, List<WorkflowNodeRun>> entry : byRun.entrySet()) {
            String runId = entry.getKey();
            Optional<WorkflowRun> runOpt = runRepository.findById(runId);
            if (runOpt.isEmpty()) {
                continue;
            }
            WorkflowDefinition def = loadDefinition(runOpt.get().getVersionId());
            if (def == null) {
                continue;
            }
            boolean anyTimedOut = false;
            for (WorkflowNodeRun row : entry.getValue()) {
                WorkflowNode node = def.nodeByKey(row.getNodeKey());
                if (node == null || row.getStartedAt() == null) {
                    continue;
                }
                int timeoutSec = node.timeoutSecOrDefault(properties.getEngine().getDefaultNodeTimeoutSec());
                if (row.getStartedAt().plusSeconds(timeoutSec).isAfter(now)) {
                    continue;
                }
                String rowId = row.getId();
                long durationMs = WorkflowElapsedTime.nonNegativeMillis(row.getStartedAt(), now);
                Integer marked = transactionTemplate.execute(tx -> {
                    WorkflowRun locked = runRepository.lockById(runId).orElse(null);
                    if (locked == null) return 0;
                    boolean active = "running".equals(locked.getStatus())
                            && Boolean.FALSE.equals(locked.getCancelRequested());
                    String outcome = active || "timeout".equals(locked.getStatus()) ? "timeout" : "cancelled";
                    int updated = nodeRunRepository.closeStaleAttempt(rowId, outcome,
                                null, null, active ? "NODE_TIMEOUT" : "RUN_TERMINATED",
                                active ? "attempt 超过 " + timeoutSec + "s 未终态（看门狗兜底）"
                                        : "run 已结束或取消；外部执行可能仍在运行",
                                 now, durationMs);
                    if (updated == 1) {
                        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                engine.publishStaleNode(runId, row.getNodeKey(), outcome);
                            }
                        });
                    }
                    return updated == 1 && active ? 2 : updated;
                });
                if (marked != null && marked > 0) {
                    anyTimedOut |= marked == 2;
                    log.warn("僵尸 attempt 已收尾: run={} node={} attempt={}",
                            runId, row.getNodeKey(), row.getAttempt());
                }
            }
            if (anyTimedOut) {
                engine.submitDrive(runOpt.get());
            }
        }
    }

    private WorkflowDefinition loadDefinition(Long versionId) {
        return versionRepository.findDefinition(versionId)
                .map(json -> {
                    try {
                        return objectMapper.readValue(json, WorkflowDefinition.class);
                    } catch (Exception e) {
                        return null;
                    }
                })
                .orElse(null);
    }

    /** Trigger one scan manually in tests. */
    public void scanOnce() {
        scan();
    }
}
