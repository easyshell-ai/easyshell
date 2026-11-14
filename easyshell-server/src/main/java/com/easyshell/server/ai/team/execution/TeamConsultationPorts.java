package com.easyshell.server.ai.team.execution;

import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/** Required cross-owner ports, no defaults/beans. V8 implementation owns all ledger transitions. */
public final class TeamConsultationPorts {
    private TeamConsultationPorts() {}

    /** Runtime builds immutable, sanitized snapshots inside caller transaction, no model/network work. */
    public interface Inputs {
        String createExpertInput(ExpertInput command);
        String createSummaryInput(SummaryInput command);
    }
    /** Trusted registration/config policy; MODEL_ONLY with no resource capability for all slots. */
    public interface Policy {
        void requireEligible(WorkRef root, long initiatorUserId);
        Speaker expert(WorkRef root, ExpertSlot slot);
        /** Token reservations: strictly positive in STRICT; explicitly zero in ACTUAL_USAGE. */
        Envelopes envelopes(WorkRef root);
    }
    public record Envelopes(long resourceTokens, long safetyTokens, long summaryTokens) {
        public Envelopes {
            TeamExecutionTypes.nonNegative(resourceTokens); TeamExecutionTypes.nonNegative(safetyTokens);
            TeamExecutionTypes.nonNegative(summaryTokens);
            Math.addExact(Math.addExact(resourceTokens, safetyTokens), summaryTokens);
        }
    }
    public record ExpertInput(WorkRef root, WorkRef child, ExpertSlot slot, Speaker expert,
            String consultationCallId, String requestMessageId, String question,
            String initialDecisionDigest, StageSource initialSource, CallRef sourcePlanningCall) {}
    public record SummaryInput(WorkRef root, String initialDecisionDigest,
            ExpertEvidence resource, ExpertEvidence safety, StageSource initialSource,
            CallRef sourcePlanningCall, RootAdvanceGuard advanceGuard) {}

    /** Historical C0 authority. Never replaced with the root's current lease or fence. */
    public record RootAdmissionRef(RunRef planningRun, long fence, long cancellationGeneration) {
        public RootAdmissionRef {
            java.util.Objects.requireNonNull(planningRun); TeamExecutionTypes.positive(fence);
            TeamExecutionTypes.nonNegative(cancellationGeneration);
        }
    }
    /** Original advance command CAS expectations; summary creation requires no root lease. */
    public record RootAdvanceGuard(WorkRef root, long expectedRootRevision, long expectedCancellationGeneration) {
        public RootAdvanceGuard {
            java.util.Objects.requireNonNull(root); TeamExecutionTypes.nonNegative(expectedRootRevision);
            TeamExecutionTypes.nonNegative(expectedCancellationGeneration);
        }
    }

    /** Shared appender owner bridge: derive authors from ledgers, never these strings/model fields. */
    public interface Transcript {
        String appendRequest(ConsultationMessage command);
        String appendReply(ConsultationReply command);
    }
    public record ConsultationMessage(WorkRef root, WorkRef child, CallRef consultationCall,
            long expectedQRevision, ExpertSlot slot, String question, Lease rootLease,
            long rootCancellationGeneration) {}
    public record ConsultationReply(CallRef modelCall, String consultationCallId,
            String requestMessageId, String content, long expectedExpertCallRevision,
            RootAdmissionRef rootAdmission, Lease childLease) {}
}
