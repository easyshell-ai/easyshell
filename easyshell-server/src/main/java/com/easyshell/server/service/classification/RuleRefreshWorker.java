package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.facts.HostFactsProbe;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.Collection;
import java.util.Set;
import java.util.Map;

import static com.easyshell.server.service.classification.RuleModels.*;

@Service
public class RuleRefreshWorker {
    private static final Logger log = LoggerFactory.getLogger(RuleRefreshWorker.class);
    private static final int SCHEDULE_LIMIT = 16;
    private static final int BATCH_LIMIT = 8;
    // At the default five-second cadence, 40 starts per turn can cover 1,000
    // hosts in 25 turns, leaving over two minutes of the five-minute probe window.
    static final int NEW_PROBE_LIMIT = 40;
    static final int RECEIPT_LIMIT = 64;
    private static final String BUSY = "RULE_BUSY";
    private static final String FACTS_BUSY = "FACTS_BUSY";
    private static final String FACTS_DEADLINE_EXPIRED = "FACTS_DEADLINE_EXPIRED";
    private static final String TIMELY_RECEIPT_PENDING = "TIMELY_RECEIPT_PENDING";
    private static final String EXECUTOR_UNAVAILABLE = "RULE_EXECUTOR_UNAVAILABLE";
    private static final String TAG_MISSING = "RULE_TAG_MISSING";

    private final RuleRepository rules;
    private final RuleRefreshQueue queue;
    private final AgentConnectionProbe connections;
    private final HostFactsService facts;
    private final RuleMembershipCommitter committer;
    private final RuleShellService shell;
    private final TransactionTemplate transactions;

    public RuleRefreshWorker(RuleRepository rules, RuleRefreshQueue queue, AgentConnectionProbe connections,
                             HostFactsService facts, RuleMembershipCommitter committer,
                             PlatformTransactionManager manager, RuleShellService shell) {
        this.rules = rules;
        this.queue = queue;
        this.connections = connections;
        this.facts = facts;
        this.committer = committer;
        this.shell = shell;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Scheduled(initialDelayString = "${easyshell.cluster-rules.worker-delay-ms:5000}",
            fixedDelayString = "${easyshell.cluster-rules.worker-delay-ms:5000}")
    @Transactional(propagation = Propagation.NEVER)
    public void tick() {
        Instant now = RuleRefreshQueue.now();
        for (long clusterId : queue.due(now, SCHEDULE_LIMIT)) {
            try {
                transactions.executeWithoutResult(status -> queue.schedule(clusterId));
            } catch (RuntimeException failure) {
                if (retryable(failure)) log.debug("Deferred scheduled refresh for cluster {}", clusterId, failure);
                else log.warn("Could not schedule rule refresh for cluster {}", clusterId, failure);
            }
        }
        for (var key : queue.ready(now, BATCH_LIMIT)) {
            run(key);
        }
    }

    private void run(RuleRefreshQueue.BatchKey key) {
        Batch lease = null;
        try {
            lease = transactions.execute(status -> queue.claim(key));
            if (lease == null) return;
            if (lease.status() == BatchStatus.SYNCING) {
                synchronize(lease);
                Batch syncing = lease;
                Batch applying = transactions.execute(status -> queue.applying(syncing));
                if (applying == null) return;
                lease = applying;
            }
            // No transaction or row lock from the worker spans this call. The committer
            // owns the membership transaction and rereads the version, epoch and lease.
            committer.apply(lease.clusterId(), lease.id(), lease.leaseToken());
        } catch (RuntimeException failure) {
            if (retryable(failure)) {
                log.debug("Deferred rule refresh batch {}", key.id(), failure);
            } else {
                String reason = failure instanceof BusinessException business ? business.getErrorCode() : null;
                handleFailure(key, lease, reason, failure);
            }
        } finally {
            if (lease != null) release(lease);
        }
    }

    private void synchronize(Batch lease) {
        var version = rules.findVersion(lease.clusterId(), lease.ruleVersion());
        if (version == null) throw new IllegalStateException("Missing immutable rule version");
        Set<Long> tagIds = RuleEvaluator.tagIds(version.rule());
        for (String agentId : queue.unboundTargets(lease, NEW_PROBE_LIMIT)) {
            if (!lease.leaseUntil().isAfter(RuleRefreshQueue.now())) return;
            processTarget(lease, agentId, version, tagIds, null);
        }
        if (version.storedFactsOnly()) return;
        for (var target : queue.readyReceipts(lease, RuleRefreshQueue.now(), RECEIPT_LIMIT)) {
            if (!lease.leaseUntil().isAfter(RuleRefreshQueue.now())) return;
            // Collection owns the host lock and must use its own transactions. Never call it
            // inside the target transaction or under the worker's parent/identity locks.
            HostFactsService.BatchCollection result;
            try {
                result = facts.collectBatchProbe(target.agentId(), target.generation(), target.runId(),
                        lease.queuedAt(), lease.deadlineAt());
            } catch (RuntimeException failure) {
                handleTargetContention(lease, target.agentId(), null, failure);
                continue;
            }
            processTarget(lease, target.agentId(), version, tagIds, result);
        }
    }

    private void processTarget(Batch lease, String agentId, Version version, Set<Long> tagIds,
                               HostFactsService.BatchCollection result) {
        try {
            transactions.executeWithoutResult(status -> synchronizeTarget(lease, agentId, version, tagIds, result));
        } catch (RuntimeException failure) {
            handleTargetContention(lease, agentId, result, failure);
        }
    }

    private void handleTargetContention(Batch lease, String agentId, HostFactsService.BatchCollection result,
                                        RuntimeException failure) {
        if (!targetBusy(failure)) throw failure;
        try {
            transactions.executeWithoutResult(status -> {
                var batch = queue.fenced(lease);
                if (batch == null) return;
                var target = queue.target(lease.id(), agentId);
                if (target == null) return;
                Instant now = RuleRefreshQueue.now();
                boolean timelyReceipt = result == HostFactsService.BatchCollection.COLLECTED
                        || result == HostFactsService.BatchCollection.RETRY;
                if (!batch.deadlineAt().isAfter(now) && !(timelyReceipt && withinGrace(batch, now))) {
                    // The target remains fenced by the parent. No identity is needed to say
                    // that evidence could not be read; the committer independently revalidates it.
                    record(target, unknown("DEADLINE_EXPIRED"));
                } else {
                    queue.deferTarget(target, now);
                }
            });
        } catch (DataAccessException contention) {
            if (!RuleService.transientLock(contention)) throw contention;
            log.debug("Could not move busy target {} to the back of batch {}", agentId, lease.id(), contention);
        }
    }

    private void synchronizeTarget(Batch lease, String agentId, Version version, Set<Long> tagIds,
                                   HostFactsService.BatchCollection result) {
        var batch = queue.fenced(lease);
        if (batch == null) return;
        var target = queue.target(batch.id(), agentId);
        if (target == null) return;
        if (!queue.tagsExist(tagIds)) {
            throw new BusinessException(409, TAG_MISSING, "Rule tag no longer exists");
        }

        var tags = queue.hostTags(agentId, tagIds);
        var now = RuleRefreshQueue.now();
        if (!batch.leaseUntil().isAfter(now)) return;
        RuleNode rule = version.rule();
        Collection<String> tagNames = RuleEvaluator.readsTagNames(rule) ? queue.hostTagNames(agentId) : Set.of();
        var fromTags = RuleEvaluator.evaluate(rule, agentId, target.generation(), null, tags, tagNames, now);
        if (version.storedFactsOnly() || fromTags.decision() != Decision.UNKNOWN) {
            // Stored-facts rules evaluate the current facts in the locked membership commit.
            record(target, fromTags);
            return;
        }

        var checks = RuleEvaluator.shellChecks(rule);
        Map<String, RuleShellService.Run> runs = checks.isEmpty() ? Map.of()
                : shell.batchRuns(batch, agentId, target.generation());
        var fromShell = RuleEvaluator.evaluate(rule, agentId, target.generation(), null, tags, tagNames, now,
                check -> RuleShellService.evidence(check, runs, now));
        if (fromShell.decision() != Decision.UNKNOWN) {
            record(target, fromShell);
            return;
        }

        if (target.runId() != null) {
            if (result == HostFactsService.BatchCollection.RETRY && withinGrace(batch, now)) {
                queue.deferTarget(target, now);
            } else {
                readProbe(batch, target, rule, tags, tagNames, runs);
            }
            return;
        }
        if (!batch.deadlineAt().isAfter(now)) {
            record(target, unknown("DEADLINE_EXPIRED"));
            return;
        }

        // The parent is already held. Each short transaction binds one target, so its
        // identity set is already ordered; the actor lock must never precede this lock.
        if (!queue.lockCurrentTargetIdentity(target)) {
            record(target, unknown("CLUSTER_CANDIDATE_CHANGED"));
            return;
        }
        if (!queue.executorActive(batch.executorId())) {
            throw new BusinessException(403, EXECUTOR_UNAVAILABLE, "Rule executor is unavailable");
        }
        var beforeBind = RuleRefreshQueue.now();
        if (!batch.leaseUntil().isAfter(beforeBind)) return;
        if (!batch.deadlineAt().isAfter(beforeBind)) {
            record(target, unknown("DEADLINE_EXPIRED"));
            return;
        }
        if (!checks.isEmpty()) {
            if (!shell.canDispatch(agentId)) {
                record(target, unknown("AGENT_NOT_CONNECTED"));
                return;
            }
            shell.startMissing(batch, target, checks, runs, beforeBind);
            Instant afterShell = RuleRefreshQueue.now();
            if (!batch.leaseUntil().isAfter(afterShell) || !batch.deadlineAt().isAfter(afterShell)) throw RuleService.busy();
            if (runs.values().stream().anyMatch(run -> run.received() == null && run.deadline().isAfter(beforeBind))) {
                queue.deferTarget(target, beforeBind);
                return;
            }
            if (RuleEvaluator.requiredSections(rule).isEmpty()) {
                record(target, fromShell);
                return;
            }
        }
        var probe = RuleEvaluator.requiredSections(rule).contains(HostFactsProbe.CAPACITY)
                ? facts.bindBatchProbe(agentId, target.generation(), batch.executorId(), batch.queuedAt(), batch.deadlineAt(),
                        () -> connections.isConnected(agentId), true)
                : facts.bindBatchProbe(agentId, target.generation(), batch.executorId(), batch.queuedAt(), batch.deadlineAt(),
                        () -> connections.isConnected(agentId));
        // The facts call may have written a new probe. Roll it back if the lease expired
        // while waiting for its rows so that it cannot be sent without a valid binding.
        if (!batch.leaseUntil().isAfter(RuleRefreshQueue.now())) throw RuleService.busy();
        if (probe == null) {
            record(target, unknown("AGENT_NOT_CONNECTED"));
            return;
        }
        queue.bind(target, probe.runId());
    }

    private void readProbe(Batch batch, Target target, RuleNode rule, Set<Long> tags, Collection<String> tagNames,
                           Map<String, RuleShellService.Run> runs) {
        var probe = facts.readBatchProbe(target.agentId(), target.generation(), target.runId(),
                batch.queuedAt(), batch.deadlineAt());
        Instant now = RuleRefreshQueue.now();
        if (!batch.leaseUntil().isAfter(now)) return;
        boolean expired = !batch.deadlineAt().isAfter(now);
        if (probe == null) {
            record(target, unknown("EVIDENCE_UNAVAILABLE"));
            return;
        }
        String status = probe.status();
        boolean timelyPending = TIMELY_RECEIPT_PENDING.equals(probe.reason());
        if (timelyPending && withinGrace(batch, now)) {
            queue.deferTarget(target, now);
            return;
        }
        if (!expired && ("PENDING".equals(status)
                || "UNKNOWN".equals(status) && !"DEADLINE_EXPIRED".equals(probe.reason()))) {
            queue.deferTarget(target, now);
            return;
        }

        var view = new HostFactsView(target.agentId(), target.generation(), null, probe.sections().entrySet().stream()
                .map(entry -> new HostFactsView.Section(entry.getKey(), "COMPLETE", entry.getValue().observedAt(),
                        probe.reference().startedAt(), null, entry.getValue().facts()))
                .toList());
        var verdict = RuleEvaluator.evaluate(rule, target.agentId(), target.generation(), view, tags, tagNames, now,
                check -> RuleShellService.evidence(check, runs, now));
        if (verdict.decision() == Decision.UNKNOWN && probe.sections().isEmpty()) {
            if (timelyPending) verdict = unknown("DEADLINE_EXPIRED");
            else if (probe.reason() != null) verdict = unknown(probe.reason());
            else if (expired) verdict = unknown("DEADLINE_EXPIRED");
        }
        record(target, verdict);
    }

    private void record(Target target, Evidence verdict) {
        Impact impact = switch (verdict.decision()) {
            case MATCH -> target.memberBefore() ? Impact.RETAIN : Impact.ADD;
            case MISS -> target.memberBefore() ? target.pinned() ? Impact.RETAIN : Impact.REMOVE : null;
            case UNKNOWN -> Impact.UNKNOWN;
        };
        queue.record(target, verdict, impact, rules.encode(verdict));
    }

    private void handleFailure(RuleRefreshQueue.BatchKey key, Batch lease, String reason, RuntimeException failure) {
        if (BUSY.equals(reason)) return;
        boolean needsAttention = EXECUTOR_UNAVAILABLE.equals(reason) || TAG_MISSING.equals(reason)
                || "RULE_FIELDS_INVALID".equals(reason);
        if (!needsAttention) log.warn("Rule refresh batch {} failed", key.id(), failure);
        if (lease == null) return;
        String code = needsAttention ? reason : "RULE_REFRESH_FAILED";
        try {
            transactions.executeWithoutResult(status -> queue.fail(lease, code, needsAttention));
        } catch (RuntimeException unavailable) {
            log.warn("Could not persist failure for rule refresh batch {}; the batch will be retried",
                    lease.id(), unavailable);
        }
    }

    private void release(Batch lease) {
        try {
            transactions.executeWithoutResult(status -> queue.yield(lease));
        } catch (RuntimeException failure) {
            if (retryable(failure)) log.debug("Rule refresh lease will expire for batch {}", lease.id(), failure);
            else log.warn("Could not release rule refresh lease for batch {}", lease.id(), failure);
        }
    }

    private static boolean retryable(RuntimeException failure) {
        if (failure instanceof DataAccessException dataFailure
                && (RuleService.transientLock(dataFailure)
                    || dataFailure instanceof TransientDataAccessResourceException
                    || dataFailure instanceof RecoverableDataAccessException)) return true;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLTransientConnectionException || cause instanceof SQLRecoverableException
                    || (cause instanceof SQLException sql && sql.getSQLState() != null
                        && sql.getSQLState().startsWith("08"))) return true;
        }
        return false;
    }

    private static boolean targetBusy(RuntimeException failure) {
        if (failure instanceof BusinessException error) {
            return BUSY.equals(error.getErrorCode()) || FACTS_BUSY.equals(error.getErrorCode())
                    || FACTS_DEADLINE_EXPIRED.equals(error.getErrorCode())
                    || FACTS_DEADLINE_EXPIRED.equals(error.getMessage());
        }
        return failure instanceof DataAccessException data && RuleService.transientLock(data);
    }

    private static boolean withinGrace(Batch batch, Instant now) {
        return now.isBefore(batch.deadlineAt().plus(HostFactsService.BATCH_COLLECTION_GRACE));
    }

    private static Evidence unknown(String reason) {
        return new Evidence(Decision.UNKNOWN, reason, null, null);
    }
}
