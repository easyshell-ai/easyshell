package com.easyshell.server.workflow.engine;

import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowRecoveryClaimRepository.State;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Allocate attempts and record terminal outcomes (§3.6 and §3.2.2).
 *
 * <p>{@code startAttempt} and {@code finishAttempt} each use a short,
 * independent REQUIRES_NEW transaction. The attempt transaction must not stay
 * open throughout node execution, which can take minutes.</p>
 *
 * <p>Lock the run first to serialize with cancellation, then verify the latest
 * attempt seen by the caller before scheduling. The unique key protects against
 * writers outside this lock protocol without overwriting an existing attempt.</p>
 */
@Slf4j
@Service
public class AttemptAllocator {

    private final WorkflowNodeRunRepository nodeRunRepository;
    private final WorkflowRunRepository runRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkflowRecoveryClaimService recoveryClaims;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    /**
     * Use an explicit PROPAGATION_REQUIRES_NEW template. Objects assembled on the
     * engine pool are not guaranteed to pass through a Spring proxy, so an annotation
     * alone might not start the required independent transaction.
     */
    private final TransactionTemplate transactionTemplate;

    public AttemptAllocator(WorkflowNodeRunRepository nodeRunRepository, WorkflowRunRepository runRepository,
                            PlatformTransactionManager transactionManager) {
        this.nodeRunRepository = nodeRunRepository;
        this.runRepository = runRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Claim an attempt by inserting a running node_run row.
     *
     * @return the inserted attempt with status running and startedAt set
     * @throws AttemptConflictException when uk_node_run indicates another executor claimed it
     */
    public WorkflowNodeRun startAttempt(String runId, String nodeKey, String nodeType) {
        return startAttempt(runId, nodeKey, nodeType, 0);
    }

    /** expectedPrevious is the failed attempt visible when the caller decided to retry. Use zero for the first start. */
    public WorkflowNodeRun startAttempt(String runId, String nodeKey, String nodeType, int expectedPrevious) {
        try {
            return transactionTemplate.execute(status -> {
                var run = runRepository.lockById(runId).orElse(null);
                if (run == null || !"running".equals(run.getStatus()) || !Boolean.FALSE.equals(run.getCancelRequested())) {
                    return null;
                }
                var previous = nodeRunRepository.findFirstByRunIdAndNodeKeyOrderByAttemptDesc(runId, nodeKey);
                if (previous.isPresent() ? !DagScheduler.retryableAttempt(nodeType, previous.get())
                        || previous.get().getAttempt() != expectedPrevious
                        || !runId.equals(previous.get().getRunId()) || !nodeKey.equals(previous.get().getNodeKey())
                        : expectedPrevious != 0) {
                    return null;
                }
                int next = expectedPrevious + 1;
                WorkflowNodeRun row = new WorkflowNodeRun();
                row.setId(newNodeRunId());
                row.setRunId(runId);
                row.setNodeKey(nodeKey);
                row.setNodeType(nodeType);
                row.setAttempt(next);
                row.setStatus("running");
                row.setStartedAt(LocalDateTime.now());
                return nodeRunRepository.saveAndFlush(row);
            });
        } catch (DataIntegrityViolationException e) {
            // The uk_node_run conflict can surface during flush or commit (MF-10).
            // H2 row locking can make the later writer block before failing. In either case, another executor has claimed the attempt.
            // Audit in a new transaction because the original transaction will roll back.
            int blocking = nodeRunRepository.findMaxAttempt(runId, nodeKey).orElse(1);
            log.warn("attempt 抢占失败: run={} node={} attempt={}", runId, nodeKey, blocking);
            throw new AttemptConflictException(runId, nodeKey, blocking);
        }
    }

    public int finishAttempt(WorkflowNodeRun row, AttemptResult result) {
        return finishAttempt(row, result, outcome -> {});
    }

    public int finishAttempt(WorkflowNodeRun row, AttemptResult result, Consumer<String> staleCommitted) {
        return finishAttempt(row, result, staleCommitted, false);
    }

    public int finishAttempt(WorkflowNodeRun row, AttemptResult result, Consumer<String> staleCommitted,
                             boolean preserveApprovalBinding) {
        return finishAttempt(row, result, staleCommitted, preserveApprovalBinding, null, null);
    }

    public int finishAttempt(WorkflowNodeRun row, AttemptResult result, Consumer<String> staleCommitted,
                             boolean preserveApprovalBinding, RecoveryAttemptRef ref, State recoveryState) {
        return finishAttempt(row, result, staleCommitted, preserveApprovalBinding, ref, recoveryState, null);
    }

    public int finishAttempt(WorkflowNodeRun row, AttemptResult result, Consumer<String> staleCommitted,
                             boolean preserveApprovalBinding, RecoveryAttemptRef ref, State recoveryState,
                             String errorCode) {
        return transactionTemplate.execute(status -> {
            var run = runRepository.lockById(row.getRunId()).orElse(null);
            if (run == null) return 0;
            if (ref != null) {
                requireMatchingRef(row, ref);
                State outcome = recoveryState == State.UNCERTAIN
                        ? knownUnexecutedOutcome(row, ref, errorCode) : recoveryState;
                if (outcome == null || !recoveryClaims.finish(ref, outcome)) {
                    throw new IllegalStateException("recovery completion conflict: " + row.getId());
                }
                // Unknown execution keeps its node running and its durable slot occupied.
                if (outcome == State.UNCERTAIN) return 0;
            }
            if (!"running".equals(run.getStatus()) || !Boolean.FALSE.equals(run.getCancelRequested())) {
                // Finalize only the local record. External effects may still be running; do not claim cancellation was delivered.
                String outcome = "timeout".equals(run.getStatus()) ? "timeout" : "cancelled";
                int updated = nodeRunRepository.closeStaleAttempt(row.getId(), outcome,
                        result.inputJson(), result.taskId(), "RUN_TERMINATED",
                        "run 已结束或取消，迟到结果已丢弃；外部执行可能仍在运行",
                        LocalDateTime.now(), result.durationMs());
                if (ref != null && updated != 1) {
                    throw new IllegalStateException("recovery node completion conflict: " + row.getId());
                }
                if (updated == 1) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            staleCommitted.accept(outcome);
                        }
                    });
                }
                // Return zero to prevent the caller from applying the result, even if this call finalized the running record.
                return 0;
            }
            // Only the locked attempt can supply the approval binding; the executor row is detached.
            var actual = nodeRunRepository.lockRunningAttempt(row.getId(), row.getRunId(), row.getNodeKey(), row.getAttempt())
                    .orElse(null);
            if (actual != null && entityManager != null) entityManager.refresh(actual, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            if (actual == null || !row.getId().equals(actual.getId()) || !row.getRunId().equals(actual.getRunId())
                    || !row.getNodeKey().equals(actual.getNodeKey()) || !row.getNodeType().equals(actual.getNodeType())
                    || !row.getAttempt().equals(actual.getAttempt()) || !"running".equals(actual.getStatus())) {
                if (ref != null) throw new IllegalStateException("recovery node completion conflict: " + row.getId());
                return 0;
            }
            String warning = mergeWarnings(actual.getWarningMessage(), result.warningMessage());
            boolean mismatchedApproval = "approval".equals(actual.getNodeType())
                    && (!java.util.Objects.equals(actual.getApprovalId(), row.getApprovalId())
                        || !java.util.Objects.equals(actual.getApprovalId(), result.approvalId()));
            if (mismatchedApproval && (ref != null || !"failed".equals(result.status()))) {
                throw new NodeFailedException("APPROVAL_MISMATCH", "APPROVAL_MISMATCH");
            }
            int updated = nodeRunRepository.finishAttemptAtomically(
                row.getId(),
                result.status(),
                result.inputJson(),
                result.outputJson(),
                result.outputSha256(),
                result.previewSha256(),
                result.rawParams(),
                result.artifactIds(),
                mismatchedApproval ? "APPROVAL_MISMATCH" : storedCode(errorCode),
                result.errorMessage(),
                warning,
                result.agentVersions(),
                result.taskId(),
                result.approvalId(),
                preserveApprovalBinding,
                result.cancelDelivered(),
                LocalDateTime.now(),
                result.durationMs());
            if (ref != null && updated != 1) {
                throw new IllegalStateException("recovery node completion conflict: " + row.getId());
            }
            return updated;
        });
    }

    private static String storedCode(String code) {
        if (code == null) return null;
        return code.length() <= 128 && code.matches("[A-Za-z][A-Za-z0-9_]*") ? code : "NODE_ERROR_UNKNOWN";
    }

    private String mergeWarnings(String existing, String incoming) {
        var filter = new com.easyshell.server.ai.security.SensitiveDataFilter();
        var messages = new java.util.LinkedHashSet<String>();
        for (String text : new String[]{existing, incoming}) {
            if (text == null || text.isBlank()) continue;
            for (String message : text.split("；")) {
                String safe = filter.filter(message);
                if (safe != null && !safe.isBlank()) messages.add(safe);
            }
        }
        if (messages.isEmpty()) return null;
        String merged = String.join("；", messages);
        return merged.substring(0, Math.min(merged.length(), 1000));
    }

    /** A code alone is not evidence: require the persisted ordinary approval and exact attempt binding. */
    private State knownUnexecutedOutcome(WorkflowNodeRun expected, RecoveryAttemptRef ref, String errorCode) {
        if (!"script-exec".equals(expected.getNodeType())) return ordinaryApprovalOutcome(expected, ref, errorCode);
        if (entityManager == null || !("DISPATCH_TRANSACTION_ROLLED_BACK".equals(errorCode)
                || "DISPATCH_APPROVAL_REJECTED".equals(errorCode))) return State.UNCERTAIN;
        var lock = jakarta.persistence.LockModeType.PESSIMISTIC_WRITE;
        WorkflowNodeRun actual = entityManager.find(WorkflowNodeRun.class, ref.member().nodeRunId(), lock);
        if (actual == null) return State.UNCERTAIN;
        entityManager.refresh(actual, lock);
        requireMatchingRef(actual, ref);
        if (!"running".equals(actual.getStatus()) || actual.getTaskId() != null || actual.getApprovalId() == null
                || !java.util.Objects.equals(actual.getApprovalId(), expected.getApprovalId())) return State.UNCERTAIN;
        var approval = entityManager.find(com.easyshell.server.model.entity.WorkflowApproval.class,
                actual.getApprovalId(), lock);
        if (approval == null) return State.UNCERTAIN;
        entityManager.refresh(approval, lock);
        if (!java.util.Objects.equals(actual.getRunId(), approval.getRunId())
                || !java.util.Objects.equals(actual.getNodeKey(), approval.getNodeKey())
                || !"script-exec".equals(approval.getNodeType())) return State.UNCERTAIN;
        Number bindings = (Number) entityManager.createNativeQuery("SELECT COUNT(*) FROM workflow_dispatch_approval_binding "
                        + "WHERE approval_id = :approval AND dispatch_node_run_id = :node "
                        + "AND dispatch_attempt = :attempt AND dispatch_consumed_at IS NULL AND dispatch_task_id IS NULL")
                .setParameter("approval", approval.getId())
                .setParameter("node", actual.getId()).setParameter("attempt", actual.getAttempt()).getSingleResult();
        return bindings.longValue() == 1 ? State.FAILED : State.UNCERTAIN;
    }

    private State ordinaryApprovalOutcome(WorkflowNodeRun expected, RecoveryAttemptRef ref, String errorCode) {
        if (!"approval".equals(expected.getNodeType()) || entityManager == null) return State.UNCERTAIN;
        String decision = switch (errorCode == null ? "" : errorCode) {
            case "approval_rejected" -> "rejected";
            case "approval_timeout" -> "timeout";
            case "approval_cancelled" -> "cancelled";
            default -> null;
        };
        if (decision == null) return State.UNCERTAIN;
        var lock = jakarta.persistence.LockModeType.PESSIMISTIC_WRITE;
        WorkflowNodeRun actual = entityManager.find(WorkflowNodeRun.class, ref.member().nodeRunId(), lock);
        if (actual == null) return State.UNCERTAIN;
        entityManager.refresh(actual, lock);
        requireMatchingRef(actual, ref);
        if (!"running".equals(actual.getStatus()) || !"approval".equals(actual.getNodeType())
                || actual.getTaskId() != null || expected.getTaskId() != null || actual.getApprovalId() == null
                || !java.util.Objects.equals(actual.getApprovalId(), expected.getApprovalId())) {
            return State.UNCERTAIN;
        }
        var approval = entityManager.find(com.easyshell.server.model.entity.WorkflowApproval.class,
                actual.getApprovalId(), lock);
        if (approval == null) return State.UNCERTAIN;
        entityManager.refresh(approval, lock);
        if (!java.util.Objects.equals(actual.getRunId(), approval.getRunId())
                || !java.util.Objects.equals(actual.getNodeKey(), approval.getNodeKey())
                || !"approval".equals(approval.getNodeType()) || !decision.equals(approval.getStatus())
                || nodeRunRepository.countByRunIdAndApprovalId(actual.getRunId(), actual.getApprovalId()) != 1) {
            return State.UNCERTAIN;
        }
        return "cancelled".equals(decision) ? State.CANCELLED : State.FAILED;
    }

    /** Each barrier returns only after its independent transaction committed. */
    public boolean enterRecovery(RecoveryAttemptRef ref) {
        return Boolean.TRUE.equals(transactionTemplate.execute(tx -> {
            var run = runRepository.lockById(ref.claim().runId()).orElse(null);
            return run != null && "running".equals(run.getStatus())
                    && Boolean.FALSE.equals(run.getCancelRequested()) && recoveryClaims.enter(ref);
        }));
    }

    public boolean verifyRecoveryEntered(RecoveryAttemptRef ref) {
        return Boolean.TRUE.equals(transactionTemplate.execute(tx -> {
            var run = runRepository.lockById(ref.claim().runId()).orElse(null);
            return run != null && "running".equals(run.getStatus())
                    && Boolean.FALSE.equals(run.getCancelRequested()) && recoveryClaims.verifyEntered(ref);
        }));
    }

    /** Best-effort conservative closure of ENTERED work with no committed result. Never grants delivery. */
    public boolean markRecoveryUncertain(RecoveryAttemptRef ref) {
        return Boolean.TRUE.equals(transactionTemplate.execute(tx -> {
            if (runRepository.lockById(ref.claim().runId()).isEmpty()) return false;
            return recoveryClaims.finish(ref, State.UNCERTAIN);
        }));
    }

    /** Only a definite pool rejection permits ENTERED to become a cancellation tombstone. */
    public int closeRecoveryAborted(RecoveryAttemptRef ref, boolean rejected, Consumer<Void> committed) {
        return transactionTemplate.execute(tx -> {
            if (runRepository.lockById(ref.claim().runId()).isEmpty()) return 0;
            boolean changed = rejected ? recoveryClaims.rejectEntered(ref) : recoveryClaims.abortUnentered(ref);
            if (!changed) return 0;
            var member = ref.member();
            int updated = nodeRunRepository.closeResumeAbortedAttempt(member.nodeRunId(), ref.claim().runId(),
                    member.nodeKey(), member.attempt(), "resume_aborted: 恢复在执行此节点前中止",
                    LocalDateTime.now(), 0L);
            if (updated != 1) throw new IllegalStateException("recovery abort conflict: " + member.nodeRunId());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() { committed.accept(null); }
            });
            return updated;
        });
    }

    private static void requireMatchingRef(WorkflowNodeRun row, RecoveryAttemptRef ref) {
        var member = ref.member();
        if (!java.util.Objects.equals(row.getRunId(), ref.claim().runId())
                || !java.util.Objects.equals(row.getId(), member.nodeRunId())
                || !java.util.Objects.equals(row.getNodeKey(), member.nodeKey())
                || !java.util.Objects.equals(row.getAttempt(), member.attempt())) {
            throw new IllegalArgumentException("recovery attempt identity mismatch");
        }
    }

    /**
     * Close a resume claim that was never accepted by the execution pool.
     * This deliberately does not use finishAttempt: its stale branch represents
     * a late executor result and cannot retain the resume-specific reason.
     */
    public int closeResumeAborted(String runId, String nodeKey, String attemptId, int attempt,
                                  String errorMessage, Consumer<Void> committed) {
        return transactionTemplate.execute(status -> {
            var run = runRepository.lockById(runId).orElse(null);
            if (run == null || !("cancelled".equals(run.getStatus())
                    || "failed".equals(run.getStatus()) || "timeout".equals(run.getStatus()))) {
                return 0;
            }
            LocalDateTime now = LocalDateTime.now();
            int updated = nodeRunRepository.closeResumeAbortedAttempt(
                    attemptId, runId, nodeKey, attempt, errorMessage, now, 0L);
            if (updated == 1) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        committed.accept(null);
                    }
                });
            }
            return updated;
        });
    }

    /** Group the attempt's terminal fields to avoid a 15-parameter call. */
    public record AttemptResult(String status, String inputJson, String outputJson, String outputSha256,
                                String previewSha256,
                                String rawParams, String artifactIds, String errorMessage, String warningMessage,
                                String agentVersions, String taskId, Long approvalId, boolean cancelDelivered,
                                Long durationMs) {

        public static AttemptResult.Builder builder() {
            return new AttemptResult.Builder();
        }

        public static final class Builder {
            private String status;
            private String inputJson;
            private String outputJson;
            private String outputSha256;
            private String previewSha256;
            private String rawParams;
            private String artifactIds;
            private String errorMessage;
            private String warningMessage;
            private String agentVersions;
            private String taskId;
            private Long approvalId;
            private boolean cancelDelivered;
            private Long durationMs;

            public Builder status(String status) {
                this.status = status;
                return this;
            }

            /** Rendered parameters and rawParams declarations filled in on the nodeRun row by the executor (MF-13). */
            public Builder inputJson(String inputJson) {
                this.inputJson = inputJson;
                return this;
            }

            public Builder outputJson(String outputJson) {
                this.outputJson = outputJson;
                return this;
            }

            public Builder outputSha256(String outputSha256) {
                this.outputSha256 = outputSha256;
                return this;
            }

            public Builder previewSha256(String previewSha256) {
                this.previewSha256 = previewSha256;
                return this;
            }

            public Builder rawParams(String rawParams) {
                this.rawParams = rawParams;
                return this;
            }

            public Builder artifactIds(String artifactIds) {
                this.artifactIds = artifactIds;
                return this;
            }

            public Builder errorMessage(String errorMessage) {
                this.errorMessage = errorMessage;
                return this;
            }

            public Builder warningMessage(String warningMessage) {
                this.warningMessage = warningMessage;
                return this;
            }

            public Builder agentVersions(String agentVersions) {
                this.agentVersions = agentVersions;
                return this;
            }

            public Builder taskId(String taskId) {
                this.taskId = taskId;
                return this;
            }

            public Builder approvalId(Long approvalId) {
                this.approvalId = approvalId;
                return this;
            }

            public Builder cancelDelivered(boolean cancelDelivered) {
                this.cancelDelivered = cancelDelivered;
                return this;
            }

            public Builder durationMs(Long durationMs) {
                this.durationMs = durationMs;
                return this;
            }

            public AttemptResult build() {
                return new AttemptResult(status, inputJson, outputJson, outputSha256, previewSha256,
                        rawParams, artifactIds, errorMessage, warningMessage, agentVersions, taskId,
                        approvalId, cancelDelivered, durationMs);
            }
        }
    }

    private static String newNodeRunId() {
        return "wnr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
