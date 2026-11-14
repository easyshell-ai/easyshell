package com.easyshell.server.ai.team.execution;

import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/**
 * B3 transaction authority over V8 mappings. No no-op implementation.
 * Fresh methods reject ambient transactions. No provider work in transactions. Lock order is
 * session -> topic -> root -> children by stable ID -> run/call -> transcript evidence.
 * Every child admission/write checks root generation/cancellation AND child lease/fence.
 */
public interface TeamConsultationService {
    /** Worker entrance: raw MODEL output parsed centrally; invalid JSON is fenced terminal failure. */
    DecisionResult commitCoordinatorOutcome(CommitCoordinatorOutcome command);
    /**
     * Sole C0 decision commit entrance. Recompute digest; CAS root stage/revisions and Call fence.
     * Same source C0/digest returns persisted result even after lease release; different digest conflicts.
     * DIRECT commits answer. CONSULT atomically creates EXACTLY RESOURCE+SAFETY children, queued
     * Runs/active pointers, Q calls with root admission generation, REQUESTs, fixed inputs and budget
     * envelopes including summary; finishes C0 Run, root WAITING_CHILDREN with no active run/lease.
     * No externally callable second createConsultations entrance and no model-authored allowedFacts.
     */
    DecisionResult commitCoordinatorDecision(CommitCoordinatorDecision command);

    /** Claim must reuse child prebuilt QUEUED Run, never allocate another attempt. */
    Lease claimExpert(TeamExecutionCommands.Claim command, long expectedRootGeneration, StageSource source);

    /** Database-routed B3 claim: discovers root/child and phase; worker does not guess source IDs. */
    java.util.Optional<Lease> claim(TeamExecutionCommands.Claim command);
    Lease renew(TeamExecutionCommands.Renew command);
    enum PreparationFailure { BUDGET_EXHAUSTED, PREPARATION_FAILED }
    /** Terminal failure only if the current leased run has no admitted MODEL call. */
    WorkView failUnadmitted(Lease lease, PreparationFailure reason);
    ModelPermit admitCall(TeamExecutionCommands.AdmitCall command);
    WorkView commitSummaryResult(TeamExecutionCommands.CommitResult command);

    /** Atomically MODEL result/REPLY/Q settlement/child finish. No fabricated reply for remote UNKNOWN. */
    WorkView commitExpertResult(CommitExpertResult command);

    /** Freeze two-slot evidence+summary input/plan; CAS root QUEUED for a new summary Run. No old lease. */
    AdvanceResult advanceRoot(AdvanceRoot command);

    /** Fence whole tree under root lock; actual cancelling USER actor, no provider cancellation claim. */
    WorkView cancelTree(CancelTree command);
    WorkView expireOrCancel(SystemExpiration command);
    WorkView reconcileUsage(ReconcileConsultationUsage command);
}
