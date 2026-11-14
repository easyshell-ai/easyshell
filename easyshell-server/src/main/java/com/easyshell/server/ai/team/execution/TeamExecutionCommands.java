package com.easyshell.server.ai.team.execution;

import java.time.Duration;
import java.util.Objects;
import com.easyshell.server.ai.team.model.TeamBudgetMode;

import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/** Trusted internal inputs. No HTTP binding, client-authored scope, status or provenance. */
public final class TeamExecutionCommands {
    private TeamExecutionCommands() {}

    /** Joins the USER append/APPLIED transaction; deduplicates by the committed source message. */
    public record AdmitWork(String sessionId, String topicId, String sourceMessageId,
                            String receptionOperationId, long expectedTopicRevision,
                            Initiator initiator, BudgetLimits requestedLimits, TeamBudgetMode budgetMode) {
        public AdmitWork(String sessionId, String topicId, String sourceMessageId,
                String receptionOperationId, long expectedTopicRevision, Initiator initiator, BudgetLimits requestedLimits) {
            this(sessionId, topicId, sourceMessageId, receptionOperationId, expectedTopicRevision,
                    initiator, requestedLimits, TeamBudgetMode.STRICT);
        }
        public AdmitWork {
            required(sessionId); required(topicId); required(sourceMessageId); required(receptionOperationId);
            nonNegative(expectedTopicRevision); Objects.requireNonNull(initiator);
            Objects.requireNonNull(requestedLimits);
            Objects.requireNonNull(budgetMode);
        }
    }

    /** Polling uses stable work IDs; an empty claim result means refresh, not an execution error. */
    public record Claim(WorkRef work, long expectedWorkRevision, String workerId, Duration leaseDuration) {
        public Claim {
            Objects.requireNonNull(work); nonNegative(expectedWorkRevision); required(workerId);
            positiveDuration(leaseDuration);
        }
    }

    public record Renew(Lease lease, Duration leaseDuration) {
        public Renew { Objects.requireNonNull(lease); positiveDuration(leaseDuration); }
    }

    /** Backend-built input reference; service checks digest, model allowlist, scope and bounded input. */
    public record AdmitCall(Lease lease, String modelConfigurationRef, String inputRef,
                            String inputDigest, long reservedTokens, long maxOutputTokens, TeamBudgetMode budgetMode) {
        public AdmitCall(Lease lease, String modelConfigurationRef, String inputRef,
                String inputDigest, long reservedTokens, long maxOutputTokens) {
            this(lease, modelConfigurationRef, inputRef, inputDigest, reservedTokens, maxOutputTokens, TeamBudgetMode.STRICT);
        }
        public AdmitCall {
            Objects.requireNonNull(lease); required(modelConfigurationRef); required(inputRef); required(inputDigest);
            reservation(reservedTokens, budgetMode); positive(maxOutputTokens);
            if (budgetMode == TeamBudgetMode.STRICT && maxOutputTokens > reservedTokens) throw new IllegalArgumentException("INVALID_RESERVATION");
        }
    }

    public sealed interface ModelResult permits Answer, AnswerUnknownUsage, KnownFailure, NotSentFailure, Uncertain {}

    /** Bounded but not yet trusted display text: shared append must use SensitiveDataFilter. */
    public record Answer(String content, Usage usage) implements ModelResult {
        public Answer { required(content); requireReported(usage); }
    }

    /** Definitive answer, unknown token consumption: consume the call, retain token reservation. */
    public record AnswerUnknownUsage(String content) implements ModelResult {
        public AnswerUnknownUsage { required(content); }
    }

    /** Only a known provider outcome, never a transport timeout/ambiguous send failure. */
    public record KnownFailure(String reasonCode, Usage usage) implements ModelResult {
        public KnownFailure { required(reasonCode); requireReported(usage); }
    }

    /**
     * Trusted adapter proved requestMayHaveBeenSent=false, including underlying retry paths.
     * Never infer this from exception class, timeout or HTTP status. Reason must be a fixed code.
     */
    public record NotSentFailure(String reasonCode) implements ModelResult {
        public NotSentFailure { required(reasonCode); }
    }

    /** No usage=0 shortcut and no reservation release when actual provider consumption is unknown. */
    public record Uncertain(String reasonCode) implements ModelResult {
        public Uncertain { required(reasonCode); }
    }

    /** Use the latest renewed lease; the original admission fence stays in the persisted Call. */
    public record CommitResult(CallRef call, Lease lease, long expectedCallRevision, ModelResult result) {
        public CommitResult {
            Objects.requireNonNull(call); Objects.requireNonNull(lease); nonNegative(expectedCallRevision);
            Objects.requireNonNull(result);
            if (!call.run().equals(lease.run())) throw new IllegalArgumentException("RELATION_MISMATCH");
        }
    }

    /** Trusted provider observation only. No lease needed after completion; DB revisions fence it. */
    public record ReconcileUsage(CallRef call, long expectedCallRevision, long expectedUsageRevision,
                                  Usage usage) {
        public ReconcileUsage {
            Objects.requireNonNull(call); nonNegative(expectedCallRevision); nonNegative(expectedUsageRevision);
            requireReported(usage);
        }
    }

    public sealed interface StopAuthority permits UserCancellation, ExpiryScan {}
    public record UserCancellation(Initiator initiator) implements StopAuthority {
        public UserCancellation { Objects.requireNonNull(initiator); }
    }
    /** Internal scheduler identity; service uses its own clock and DB state to prove expiry. */
    public record ExpiryScan(String workerId) implements StopAuthority {
        public ExpiryScan { required(workerId); }
    }

    public record ExpireOrCancel(WorkRef work, long expectedWorkRevision, StopReason reason,
                                 StopAuthority authority) {
        public ExpireOrCancel {
            Objects.requireNonNull(work); nonNegative(expectedWorkRevision);
            Objects.requireNonNull(reason); Objects.requireNonNull(authority);
            if ((reason == StopReason.CANCEL_REQUESTED) != (authority instanceof UserCancellation)) {
                throw new IllegalArgumentException("INVALID_STOP_AUTHORITY");
            }
        }
    }

    private static void positiveDuration(Duration duration) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException("INVALID_LEASE_DURATION");
        }
    }

    private static void requireReported(Usage usage) {
        Objects.requireNonNull(usage);
        if (!usage.providerReported()) throw new IllegalArgumentException("TRUSTED_USAGE_REQUIRED");
    }
}
