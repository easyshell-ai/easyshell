package com.easyshell.server.ai.team.execution;

import java.util.List;
import java.util.Objects;
import com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase;
import com.easyshell.server.ai.team.entity.TeamTypes.MissingReason;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;

/** B3 internal contract. Not controller DTOs, schema enums, executable scope or a second ledger. */
public final class TeamConsultationContract {
    private TeamConsultationContract() {}
    public static final int MAX_ANSWER_CHARS = 16000;
    public static final int MAX_QUESTION_CHARS = 4000;
    public static final int MAX_DECISION_BYTES = 32768;
    public static final int MAX_QUESTION_BYTES = 12000;

    public enum ExpertSlot {
        RESOURCE(1), SAFETY(2);
        private final int childSlot;
        ExpertSlot(int childSlot) { this.childSlot = childSlot; }
        public int childSlot() { return childSlot; }
    }
    public enum AdvanceStatus { WAITING, SUMMARY_QUEUED, ALREADY_ADVANCED, FINISHED }

    public sealed interface Decision permits Direct, Consult {}
    public record Direct(String answer) implements Decision {
        public Direct { bounded(answer, MAX_ANSWER_CHARS, MAX_DECISION_BYTES); }
    }
    /** Both fixed questions are mandatory. No identity, scope, facts or tool fields are accepted. */
    public record Consult(String resourceQuestion, String safetyQuestion) implements Decision {
        public Consult {
            bounded(resourceQuestion, MAX_QUESTION_CHARS, MAX_QUESTION_BYTES);
            bounded(safetyQuestion, MAX_QUESTION_CHARS, MAX_QUESTION_BYTES);
        }
    }

    /** Server-loaded immutable execution source, never copied from model JSON. */
    public record StageSource(ModelPhase phase, String inputSnapshotId,
                              String sourcePlanningCallId, String sourceDecisionDigest) {
        public StageSource {
            Objects.requireNonNull(phase); required(inputSnapshotId);
            if (phase == ModelPhase.SINGLE) throw new IllegalArgumentException("CONSULTATION_PHASE_REQUIRED");
            if (phase == ModelPhase.PLANNING) {
                if (sourcePlanningCallId != null || sourceDecisionDigest != null) throw new IllegalArgumentException("INVALID_PLANNING_SOURCE");
            } else {
                required(sourcePlanningCallId); required(sourceDecisionDigest);
            }
        }
    }
    public sealed interface DecisionUsage permits ReportedUsage, UnknownUsage {}
    public record ReportedUsage(Usage usage) implements DecisionUsage {
        public ReportedUsage {
            Objects.requireNonNull(usage);
            if (!usage.providerReported()) throw new IllegalArgumentException("TRUSTED_USAGE_REQUIRED");
        }
    }
    public record UnknownUsage() implements DecisionUsage {}

    /** Parser-generated digest is recomputed/verified by the transaction service before CAS. */
    public record ParsedDecision(Decision decision, String decisionDigest) {
        public ParsedDecision { Objects.requireNonNull(decision); required(decisionDigest); }
    }
    public record CommitCoordinatorDecision(CallRef initialCall, Lease lease, long expectedCallRevision,
            long expectedRootRevision, StageSource source, ParsedDecision decision, DecisionUsage usage) {
        public CommitCoordinatorDecision {
            Objects.requireNonNull(initialCall); Objects.requireNonNull(lease); nonNegative(expectedCallRevision);
            nonNegative(expectedRootRevision); Objects.requireNonNull(source); Objects.requireNonNull(decision);
            Objects.requireNonNull(usage);
            if (!initialCall.run().equals(lease.run()) || source.phase() != ModelPhase.PLANNING)
                throw new IllegalArgumentException("RELATION_MISMATCH");
        }
    }
    /** Raw successful MODEL text or explicit transport outcome; state authority parses planning JSON. */
    public record CommitCoordinatorOutcome(CallRef initialCall, Lease lease, long expectedCallRevision,
            long expectedRootRevision, StageSource source, ModelResult modelResult) {
        public CommitCoordinatorOutcome {
            Objects.requireNonNull(initialCall); Objects.requireNonNull(lease); Objects.requireNonNull(source);
            Objects.requireNonNull(modelResult); nonNegative(expectedCallRevision); nonNegative(expectedRootRevision);
            if (!initialCall.run().equals(lease.run()) || source.phase() != ModelPhase.PLANNING)
                throw new IllegalArgumentException("RELATION_MISMATCH");
        }
    }

    public record SlotRefs(ExpertSlot slot, WorkRef child, String runId, String consultationCallId,
                           String requestMessageId, String inputSnapshotId) {
        public SlotRefs {
            Objects.requireNonNull(slot); Objects.requireNonNull(child); required(runId);
            required(consultationCallId); required(requestMessageId); required(inputSnapshotId);
        }
    }
    public sealed interface DecisionResult permits DirectResult, ConsultationBatch, PlanningFailureResult {}
    public record PlanningFailureResult(WorkView root, String reason) implements DecisionResult {}
    public record DirectResult(WorkView root, String answerMessageId, String decisionDigest) implements DecisionResult {}
    public record ConsultationBatch(WorkView root, String decisionDigest,
                                     SlotRefs resource, SlotRefs safety) implements DecisionResult {
        public ConsultationBatch {
            Objects.requireNonNull(root); required(decisionDigest);
            Objects.requireNonNull(resource); Objects.requireNonNull(safety);
            if (resource.slot() != ExpertSlot.RESOURCE || safety.slot() != ExpertSlot.SAFETY
                    || resource.child().equals(safety.child())) throw new IllegalArgumentException("INVALID_EXPERT_SLOTS");
        }
    }
    /** Child MODEL fence is in lease; root admission generation is independent of child fence. */
    public record CommitExpertResult(WorkRef root, long rootGeneration, ExpertSlot slot,
            String consultationCallId, StageSource source, CommitResult modelResult,
            TeamConsultationPorts.RootAdmissionRef rootAdmission) {
        public CommitExpertResult {
            Objects.requireNonNull(root); nonNegative(rootGeneration); Objects.requireNonNull(slot);
            required(consultationCallId); Objects.requireNonNull(source); Objects.requireNonNull(modelResult);
            Objects.requireNonNull(rootAdmission);
            if (!root.equals(rootAdmission.planningRun().work()) || rootGeneration != rootAdmission.cancellationGeneration())
                throw new IllegalArgumentException("RELATION_MISMATCH");
            if (source.phase() != ModelPhase.EXPERT || !root.sessionId().equals(modelResult.call().run().work().sessionId())
                    || !root.topicId().equals(modelResult.call().run().work().topicId())) throw new IllegalArgumentException("RELATION_MISMATCH");
        }
    }
    public record ExpertEvidence(ExpertSlot slot, String consultationCallId, String replyMessageId,
                                  MissingReason missingReason) {
        public ExpertEvidence {
            Objects.requireNonNull(slot); required(consultationCallId);
            if ((replyMessageId == null) == (missingReason == null)) throw new IllegalArgumentException("INVALID_EVIDENCE");
            if (replyMessageId != null) required(replyMessageId);
        }
    }
    /** No old lease: advancement is a fresh short transaction over committed fixed-slot facts. */
    public record AdvanceRoot(WorkRef root, long expectedRootRevision,
                               long expectedRootGeneration, String initialDecisionDigest) {
        public AdvanceRoot {
            Objects.requireNonNull(root); nonNegative(expectedRootRevision);
            nonNegative(expectedRootGeneration); required(initialDecisionDigest);
        }
    }
    public record AdvanceResult(AdvanceStatus status, WorkView root, StageSource summarySource,
                                  List<ExpertEvidence> evidence) {
        public AdvanceResult { Objects.requireNonNull(status); Objects.requireNonNull(root); evidence = List.copyOf(evidence); }
    }
    public record CancelTree(WorkRef root, long expectedRootRevision, long expectedRootGeneration,
                              UserCancellation authority) {
        public CancelTree {
            Objects.requireNonNull(root); nonNegative(expectedRootRevision); nonNegative(expectedRootGeneration);
            Objects.requireNonNull(authority);
        }
    }
    public enum ExpirationReason { DEADLINE_EXCEEDED, LEASE_EXPIRED }
    /** Scheduler-only; persisted evidence and server clock authorize the transition, not this DTO. */
    public record SystemExpiration(WorkRef root, long expectedRootRevision,
            long expectedCancellationGeneration, ExpirationReason reason, Lease expiredLease) {
        public SystemExpiration {
            Objects.requireNonNull(root); nonNegative(expectedRootRevision); nonNegative(expectedCancellationGeneration);
            Objects.requireNonNull(reason);
            if ((reason == ExpirationReason.LEASE_EXPIRED) != (expiredLease != null))
                throw new IllegalArgumentException("INVALID_EXPIRATION_EVIDENCE");
        }
    }
    public record ReconcileConsultationUsage(CallRef modelCall, long expectedCallRevision,
            long expectedUsageRevision, long expectedSettlementRevision, Usage usage) {
        public ReconcileConsultationUsage {
            Objects.requireNonNull(modelCall); nonNegative(expectedCallRevision); nonNegative(expectedUsageRevision);
            nonNegative(expectedSettlementRevision); Objects.requireNonNull(usage);
            if (!usage.providerReported()) throw new IllegalArgumentException("TRUSTED_USAGE_REQUIRED");
        }
    }

    static void bounded(String value, int max, int maxBytes) {
        required(value);
        for (int i = 0; i < value.length(); i++) {
            char unit = value.charAt(i);
            if (Character.isHighSurrogate(unit)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i)))
                    throw new IllegalArgumentException("INVALID_UNICODE");
            } else if (Character.isLowSurrogate(unit)) {
                throw new IllegalArgumentException("INVALID_UNICODE");
            }
        }
        if (value.length() > max || value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > maxBytes)
            throw new IllegalArgumentException("DECISION_TOO_LARGE");
    }
}
