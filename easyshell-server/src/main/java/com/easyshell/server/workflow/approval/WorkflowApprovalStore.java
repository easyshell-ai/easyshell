package com.easyshell.server.workflow.approval;

import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * Approval persistence; the database is authoritative (§3.8).
 *
 * <p>Render {@code detail_json} once at creation and keep it immutable (§7.1.2).
 * Decisions use a conditional update with an optimistic version check. Duplicate
 * decisions affect no rows (409 APPROVAL_DECIDED).</p>
 */
@Slf4j
@Service
public class WorkflowApprovalStore {

    private final WorkflowApprovalRepository approvalRepository;
    private final EntityManager entityManager;

    private final TransactionTemplate requiredTransaction;

    public WorkflowApprovalStore(WorkflowApprovalRepository approvalRepository,
                                 EntityManager entityManager,
                                 PlatformTransactionManager transactionManager) {
        this.approvalRepository = approvalRepository;
        this.entityManager = entityManager;
        this.requiredTransaction = new TransactionTemplate(transactionManager);
    }

    public WorkflowApproval create(String runId, String nodeKey, String nodeType, String title,
                                   String detailJson, String riskLevel, String riskMatches,
                                   String approverRole, int timeoutSec) {
        throw new IllegalStateException("审批必须通过挂起服务与 attempt 原子绑定");
    }

    /** Create the approval in the caller's transaction without opening a separate transaction. */
    WorkflowApproval createInTransaction(String runId, String nodeKey, String nodeType, String title,
                                                String detailJson, String riskLevel, String riskMatches,
                                                String approverRole, int timeoutSec) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("审批创建必须在调用方事务内执行");
        }
        LocalDateTime now = LocalDateTime.now();
        WorkflowApproval approval = new WorkflowApproval();
        approval.setRunId(runId);
        approval.setNodeKey(nodeKey);
        approval.setNodeType(nodeType);
        approval.setTitle(title);
        approval.setDetailJson(detailJson);
        approval.setRiskLevel(riskLevel);
        approval.setRiskMatches(riskMatches);
        approval.setApproverRole("USER");
        approval.setStatus("pending");
        approval.setExpiresAt(now.plusSeconds(Math.max(60, timeoutSec)));
        return approvalRepository.save(approval);
    }

    public Optional<WorkflowApproval> findById(Long approvalId) {
        return approvalRepository.findById(approvalId);
    }

    public Optional<WorkflowApproval> findByRunAndNode(String runId, String nodeKey) {
        return approvalRepository.findByRunIdAndNodeKey(runId, nodeKey);
    }

    /**
     * Sole decision write path (MF-8); only transition the state.
     *
     * @return the updated approval, still uncommitted in the caller's transaction,
     *         or null if another decision won or the version advanced (409 APPROVAL_DECIDED).
     *         <p>{@code @Modifying} bulk updates bypass the persistence context. Returning
     *         its original snapshot would show pending after a successful decision.
     *         Refresh the row to return the real state and incremented version. The
     *         caller must not mutate the managed row, as flushing it may cause a
     *         spurious optimistic-lock conflict.</p>
     */
    public WorkflowApproval decide(Long approvalId, String status, Long decidedBy, String comment) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("审批决策必须在调用方事务内执行");
        }
        Optional<WorkflowApproval> current = approvalRepository.findById(approvalId);
        if (current.isEmpty()) {
            return null;
        }
        WorkflowApproval approval = current.get();
        if (!lockRunAndRefreshApproval(approval)) {
            return null;
        }
        if (!"pending".equals(approval.getStatus())) {
            return null;
        }
        LocalDateTime now = LocalDateTime.now();
        // The run lock acquired above fences cancellation against this decision. Refresh
        // after locking: a controller/read-only capability snapshot is not authority.
        WorkflowRun run = entityManager.find(WorkflowRun.class, approval.getRunId());
        if (run == null) return null;
        entityManager.refresh(run, LockModeType.PESSIMISTIC_WRITE);
        if (!java.util.Set.of("running", "waiting").contains(run.getStatus())
                || !Boolean.FALSE.equals(run.getCancelRequested())
                || approval.getExpiresAt() == null || !approval.getExpiresAt().isAfter(now)) return null;
        int updated = approvalRepository.decideIfPending(approvalId, status, decidedBy, now,
                comment, approval.getVersion());
        if (updated != 1) {
            return null;
        }
        entityManager.refresh(approval);
        return approval;
    }

    /**
     * Time out an approval from the watchdog (§3.10, approval-level timeout).
     *
     * @return true if this caller marked it timed out; false if a manual decision won
     */
    public boolean expire(Long approvalId) {
        return Boolean.TRUE.equals(requiredTransaction.execute(tx -> {
            Optional<WorkflowApproval> current = approvalRepository.findById(approvalId);
            if (current.isEmpty() || !lockRunAndRefreshApproval(current.get())
                    || !"pending".equals(current.get().getStatus())) {
                return false;
            }
            return approvalRepository.expireIfPending(approvalId, current.get().getVersion()) == 1;
        }));
    }

    /** Read the immutable runId before locking the run. The approval may change while waiting, so refresh its snapshot afterward. */
    private boolean lockRunAndRefreshApproval(WorkflowApproval approval) {
        if (entityManager.find(WorkflowRun.class, approval.getRunId(), LockModeType.PESSIMISTIC_WRITE) == null) {
            return false;
        }
        entityManager.refresh(approval);
        return true;
    }
}
