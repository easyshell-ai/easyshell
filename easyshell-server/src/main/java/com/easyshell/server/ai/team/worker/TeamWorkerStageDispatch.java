package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase;
import com.easyshell.server.ai.team.execution.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.List;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/** No registration or parsing: state owns raw planning outcome, REPLY, summary and all transitions. */
@Slf4j
public final class TeamWorkerStageDispatch {
    private final TeamExecutionService execution;
    private final TeamConsultationService consultation;
    private final TeamExpertCommitContext experts;

    public TeamWorkerStageDispatch(TeamExecutionService execution, TeamConsultationService consultation,
                                  TeamExpertCommitContext experts) {
        this.execution = Objects.requireNonNull(execution);
        this.consultation = Objects.requireNonNull(consultation);
        this.experts = Objects.requireNonNull(experts);
    }

    public void commit(ModelPermit permit, Lease lease, ModelResult result) {
        outsideTransaction();
        var command = new CommitResult(permit.call(), lease, permit.callRevision(), result);
        if (permit.phase() == ModelPhase.SINGLE) { execution.commitResult(command); return; }
        var source = new StageSource(permit.phase(), permit.inputRef(), permit.sourcePlanningCallId(), permit.sourceDecisionDigest());
        try { switch (permit.phase()) {
            case PLANNING -> consultation.commitCoordinatorOutcome(new CommitCoordinatorOutcome(permit.call(), lease,
                    permit.callRevision(), lease.workRevision(), source, result));
            case SUMMARY -> consultation.commitSummaryResult(command);
            case EXPERT -> {
                var evidence = experts.load(permit);
                consultation.commitExpertResult(new CommitExpertResult(evidence.root(), permit.rootCancellationGeneration(),
                        evidence.slot(), evidence.consultationCallId(), source, command, evidence.rootAdmission()));
            }
            default -> throw new IllegalStateException("UNSUPPORTED_MODEL_PHASE");
        } } catch (RuntimeException failure) {
            log.warn("TEAM_STAGE_COMMIT_FAILED phase={} exception={}", permit.phase(), failure.getClass().getSimpleName());
            throw failure;
        }
    }

    public void advanceRoots(TeamRootAdvanceCandidates candidates, int limit) {
        outsideTransaction();
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("INVALID_ADVANCE_LIMIT");
        List<AdvanceRoot> roots = List.copyOf(candidates.readyRoots(limit));
        if (roots.size() > limit) throw new IllegalStateException("UNBOUNDED_ADVANCE_CANDIDATES");
        for (var root : roots) {
            try { consultation.advanceRoot(root); }
            catch (RuntimeException staleOrUnavailable) { /* Later DB scan retries; never resend MODEL. */ }
        }
    }

    private static void outsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("TEAM_STAGE_DISPATCH_TRANSACTION_FORBIDDEN");
    }
}
