package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.team.execution.TeamExecutionService;
import com.easyshell.server.ai.team.model.TeamModelAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/** Inert B1 skeleton: no Spring annotation, scheduler, executor, queue or provider registration.
 * Future wiring calls executionTick on a single execution lane and maintenanceTick independently.
 * Both entry points must start outside any transaction. Never invoke from SSE or an HTTP subscription.
 */
@Slf4j
public final class BoundedTeamWorker {
    public enum TickResult { DISABLED, BUSY, IDLE, CLAIM_LOST, PROCESSED, FAILED }
    private final TeamWorkerOptions options;
    private final TeamExecutionService execution;
    private final TeamModelAdapter model;
    private final TrustedRequestResolver resolver;
    private final TeamWorkerCandidates candidates;
    private final TeamWorkerResultMapper mapper;
    private final CancellationExecutor cancellations;
    private com.easyshell.server.ai.team.execution.TeamConsultationService consultation;
    private TeamWorkerStageDispatch stages;
    private TeamRootAdvanceCandidates advancing;
    private TeamConsultationExpiryCandidates consultationExpiry;
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final AtomicReference<Active> slot = new AtomicReference<>();
    private final AtomicBoolean maintaining = new AtomicBoolean();

    public BoundedTeamWorker(TeamWorkerOptions options, TeamExecutionService execution, TeamModelAdapter model,
                             TrustedRequestResolver resolver, TeamWorkerCandidates candidates,
                             TeamWorkerResultMapper mapper) {
        this(options, execution, model, resolver, candidates, mapper, cancellation -> false);
    }

    /** Production wiring supplies bounded non-caller cancellation; six-argument construction only
     * closes admission on stop and does not attempt callback cancellation.
     */
    public BoundedTeamWorker(TeamWorkerOptions options, TeamExecutionService execution, TeamModelAdapter model,
                             TrustedRequestResolver resolver, TeamWorkerCandidates candidates,
                             TeamWorkerResultMapper mapper, CancellationExecutor cancellations) {
        this.options = Objects.requireNonNull(options); this.execution = Objects.requireNonNull(execution);
        this.model = Objects.requireNonNull(model); this.resolver = Objects.requireNonNull(resolver);
        this.candidates = Objects.requireNonNull(candidates); this.mapper = Objects.requireNonNull(mapper);
        this.cancellations = Objects.requireNonNull(cancellations);
    }

    public TickResult executionTick() {
        if (!options.enabled() || stopping.get()) return TickResult.DISABLED;
        outsideTransaction();
        var active = new Active();
        if (!slot.compareAndSet(null, active)) return TickResult.BUSY;
        try {
            if (stopping.get()) return TickResult.DISABLED;
            var queued = bounded(candidates.queued(1), 1);
            if (queued.isEmpty()) return TickResult.IDLE;
            var candidate = queued.get(0);
            if (stopping.get()) return TickResult.DISABLED;
            active.consultation = candidate.consultation();
            if (active.consultation && (consultation == null || consultationExpiry == null)) return TickResult.FAILED;
            var claim = new Claim(candidate.work(), candidate.revision(), options.workerId(), options.leaseDuration());
            var claimed = active.consultation ? consultation.claim(claim) : execution.claim(claim);
            if (claimed.isEmpty()) return TickResult.CLAIM_LOST;
            var preparationLease = claimed.get();
            synchronized (active) { active.lease = preparationLease; }
            ModelPermit permit;
            int attempts = 0;
            while (true) {
                TrustedRequestResolver.Prepared prepared = null;
                RuntimeException preparationFailure = null;
                try { prepared = Objects.requireNonNull(resolver.prepare(preparationLease)); }
                catch (RuntimeException failure) { preparationFailure = failure; }
                attempts++;
                synchronized (active) {
                    if (active.stopped || stopping.get()) return TickResult.FAILED;
                    var current = active.lease;
                    if (!preparationLease.equals(current)) {
                        if (!active.consultation || attempts >= 2 || current == null
                                || !preparationLease.run().equals(current.run())
                                || !preparationLease.ownerId().equals(current.ownerId())
                                || preparationLease.fence() != current.fence()) return TickResult.FAILED;
                        preparationLease = current;
                        continue;
                    }
                    if (preparationFailure == null) {
                        var admission = new AdmitCall(preparationLease, prepared.modelConfigurationRef(),
                        prepared.inputRef(), prepared.inputDigest(), prepared.reservedTokens(), prepared.maxOutputTokens(), prepared.budgetMode());
                        permit = active.consultation ? consultation.admitCall(admission) : execution.admitCall(admission);
                        if ((permit.phase() != com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.SINGLE) != active.consultation)
                            throw new IllegalStateException("MODEL_PHASE_ROUTE_MISMATCH");
                        active.lease = permit.lease();
                        break;
                    }
                }
                // Service rechecks the exact lease and absence of a MODEL call under the root lock.
                failPreparationIfDefinitive(active, preparationLease, preparationFailure);
                throw preparationFailure;
            }
            // After admission ANY local failure can be ambiguous. Never repeat admission or provider send.
            ModelResult result;
            try {
                var request = Objects.requireNonNull(resolver.resolve(permit));
                if (request.maxOutputTokens() > permit.maxOutputTokens()) {
                    throw new IllegalStateException("MODEL_OUTPUT_CAP_EXCEEDS_PERMIT");
                }
                synchronized (active) {
                    if (active.stopped || stopping.get()) return TickResult.FAILED;
                }
                outsideTransaction();
                var response = active.run.call(() -> model.generate(request, active.run));
                log.info("TEAM_WORKER_MODEL_RESULT phase={} status={} usageKnown={} mayHaveSent={}",
                        permit.phase(), response.status(), response.usage().known(), response.requestMayHaveBeenSent());
                result = Objects.requireNonNull(mapper.map(permit, response));
                log.info("TEAM_WORKER_MAPPED_RESULT phase={} kind={}", permit.phase(), result.getClass().getSimpleName());
            } catch (RuntimeException failure) {
                result = new Uncertain("MODEL_OUTCOME_UNRESOLVED");
            }
            synchronized (active) {
                if (active.stopped || stopping.get()) return TickResult.FAILED;
                if (active.consultation) stages.commit(permit, active.lease, result);
                else execution.commitResult(new CommitResult(permit.call(), active.lease, permit.callRevision(), result));
            }
            return TickResult.PROCESSED;
        } catch (RuntimeException failure) {
            // No immediate retry/settlement fallback. Durable RUNNING state converges through expiry.
            log.warn("TEAM_WORKER_PHASE_FAILED phase={} result={} exception={}",
                    active.consultation ? "CONSULTATION" : "SINGLE",
                    active.run.isCancelled() ? "CANCELLED" : "UNRESOLVED",
                    failure.getClass().getSimpleName());
            return TickResult.FAILED;
        } finally {
            active.run.finishScheduling();
            active.run.quiescence().whenComplete((ignored, failure) -> slot.compareAndSet(active, null));
        }
    }

    /** Short independent scheduler tick: no model call and no wait for the execution lane. */
    public TickResult maintenanceTick() {
        if (!options.enabled() || stopping.get()) return TickResult.DISABLED;
        outsideTransaction();
        if (!maintaining.compareAndSet(false, true)) return TickResult.BUSY;
        try {
            var active = slot.get();
            if (active != null) {
                boolean cancel = false;
                synchronized (active) {
                    if (active.lease != null && !active.stopped && !stopping.get()) {
                        try {
                            if (candidates.observe(active.lease) != TeamWorkerCandidates.Observation.CURRENT) {
                                active.stopped = true;
                            } else {
                                var renewal = new Renew(active.lease, options.leaseDuration());
                                active.lease = active.consultation ? consultation.renew(renewal) : execution.renew(renewal);
                            }
                        } catch (RuntimeException failure) { active.stopped = true; }
                        cancel = active.stopped;
                    }
                }
                // Cancellation hooks must not hold the lease/commit monitor; local slot remains owned.
                if (cancel || active.stopped) requestCancellation(active);
            }
            if (stopping.get()) return TickResult.DISABLED;
            if (consultationExpiry != null) {
                for (var expiry : bounded(consultationExpiry.expired(options.scanLimit()), options.scanLimit())) {
                    if (stopping.get()) break;
                    try { consultation.expireOrCancel(expiry); }
                    catch (RuntimeException stale) { /* Next bounded DB scan rechecks evidence. */ }
                }
            }
            if (!stopping.get() && stages != null) stages.advanceRoots(advancing, options.scanLimit());
            for (var candidate : bounded(candidates.expired(options.scanLimit()), options.scanLimit())) {
                if (stopping.get()) break;
                try {
                    execution.expireOrCancel(new ExpireOrCancel(candidate.work(), candidate.revision(),
                            candidate.reason(), new ExpiryScan(options.workerId())));
                } catch (RuntimeException race) {
                    // A stale read is not authority. Other bounded candidates may still converge.
                }
            }
            return TickResult.PROCESSED;
        } catch (RuntimeException failure) {
            return TickResult.FAILED;
        } finally { maintaining.set(false); }
    }

    public boolean occupied() { return slot.get() != null; }

    private void failPreparationIfDefinitive(Active active, Lease lease, RuntimeException failure) {
        if (active.consultation && !active.stopped && !stopping.get()
                && failure instanceof com.easyshell.server.ai.team.service.TeamFailure
                && "BUDGET_EXHAUSTED".equals(failure.getMessage())) {
            consultation.failUnadmitted(lease,
                    com.easyshell.server.ai.team.execution.TeamConsultationService.PreparationFailure.BUDGET_EXHAUSTED);
        }
    }

    /** Nonblocking lifecycle signal, not a join. Already admitted DB/provider operations may finish;
     * no further local admission at the next check, no new ticks/renewals, no early slot release.
     * Config must stop schedules, then bound its own wait and executor shutdown. No DB mutation here.
     */
    public void requestStop() {
        stopping.set(true);
        tryCancelActive();
    }

    /** Nonblocking cancellation submission, including after stop. true means no active run or its
     * cancellation was accepted/already submitted, NOT actual exit or remote termination.
     * false means rejected: config may retry finitely within its single shutdown deadline before
     * shutting down the cancellation executor. Does not open admission, scan or release the slot.
     */
    public boolean tryCancelActive() {
        var active = slot.get();
        return active == null || requestCancellation(active);
    }

    private boolean requestCancellation(Active active) {
        if (!active.cancellationSubmitted.compareAndSet(false, true)) return true;
        try {
            if (cancellations.tryExecute(active.run::cancel)) return true;
        } catch (RuntimeException rejected) { /* Caller must never execute cancellation inline. */ }
        active.cancellationSubmitted.set(false);
        return false;
    }

    private static void outsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("TEAM_WORKER_TRANSACTION_FORBIDDEN");
        }
    }

    private static <T> List<T> bounded(List<T> values, int limit) {
        if (values == null || values.size() > limit) throw new IllegalStateException("UNBOUNDED_CANDIDATES");
        return List.copyOf(values);
    }

    private static final class Active {
        final OrchestrationRun run = new OrchestrationRun();
        final AtomicBoolean cancellationSubmitted = new AtomicBoolean();
        Lease lease;
        volatile boolean stopped;
        boolean consultation;
    }

    /** B3 constructor: all dependencies required; no partial activation or SINGLE fallback. */
    public BoundedTeamWorker(TeamWorkerOptions options, TeamExecutionService execution, TeamModelAdapter model,
            TrustedRequestResolver resolver, TeamWorkerCandidates candidates, TeamWorkerResultMapper mapper,
            CancellationExecutor cancellations, com.easyshell.server.ai.team.execution.TeamConsultationService consultation,
            TeamExpertCommitContext experts, TeamRootAdvanceCandidates advancing) {
        this(options, execution, model, resolver, candidates, mapper, cancellations);
        this.consultation = Objects.requireNonNull(consultation);
        this.stages = new TeamWorkerStageDispatch(execution, consultation, experts);
        this.advancing = Objects.requireNonNull(advancing);
    }

    /** Full B3 lifecycle requires durable system expiration evidence; never substitutes USER cancel. */
    public BoundedTeamWorker(TeamWorkerOptions options, TeamExecutionService execution, TeamModelAdapter model,
            TrustedRequestResolver resolver, TeamWorkerCandidates candidates, TeamWorkerResultMapper mapper,
            CancellationExecutor cancellations, com.easyshell.server.ai.team.execution.TeamConsultationService consultation,
            TeamExpertCommitContext experts, TeamRootAdvanceCandidates advancing, TeamConsultationExpiryCandidates expiry) {
        this(options, execution, model, resolver, candidates, mapper, cancellations, consultation, experts, advancing);
        this.consultationExpiry = Objects.requireNonNull(expiry);
    }
}
