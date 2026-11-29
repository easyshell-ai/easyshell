package com.easyshell.server.ai.team.execution;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import com.easyshell.server.ai.team.model.TeamBudgetMode;

import com.easyshell.server.ai.team.entity.TeamTypes.CallKind;
import com.easyshell.server.ai.team.entity.TeamTypes.ExecutionState;
import com.easyshell.server.ai.team.entity.TeamTypes.ExecutionOutcome;
import com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;

/** Internal application contracts, not JPA mappings or public HTTP write DTOs. */
public final class TeamExecutionTypes {
    private TeamExecutionTypes() {}

    public enum StopReason { CANCEL_REQUESTED, DEADLINE_EXCEEDED, LEASE_EXPIRED, ARCHIVED }
    public enum FailureReason {
        FEATURE_DISABLED, ACTOR_INELIGIBLE, GLOBAL_TEAM_REQUIRED, TEAM_NOT_ENABLED,
        TOPIC_NOT_OPEN, COORDINATOR_INELIGIBLE, RELATION_MISMATCH,
        REVISION_CONFLICT, LEASE_LOST, DEADLINE_EXCEEDED, BUDGET_EXHAUSTED,
        INVALID_TRANSITION, CALL_UNRESOLVED, APPEND_UNAVAILABLE
    }

    /** Constructed from authenticated admission, never from a model/client identity field. */
    public record Initiator(String userId, String sourceIp) {
        public Initiator { required(userId); required(sourceIp); }
    }

    /** All IDs are server allocated; caller-supplied IDs still require locked DB relationship checks. */
    public record WorkRef(String sessionId, String topicId, String workItemId) {
        public WorkRef { required(sessionId); required(topicId); required(workItemId); }
    }

    public record RunRef(WorkRef work, String runId) {
        public RunRef { Objects.requireNonNull(work); required(runId); }
    }

    public record CallRef(RunRef run, String callId) {
        public CallRef { Objects.requireNonNull(run); required(callId); }
    }

    public record Speaker(String participantId, String agentIdentityId) {
        public Speaker { required(participantId); required(agentIdentityId); }
    }

    public sealed interface ModelScope permits NoResourceScope, BoundReadScope {
        String snapshotId();
        int schemaVersion();
        String digest();
        Instant capturedAt();
        String sessionId();
        Initiator initiator();
    }

    /** Explicit global MODEL-only scope. No hosts, discovery, tools, binding or executable scope. */
    public record NoResourceScope(String snapshotId, int schemaVersion, String digest,
                                  Instant capturedAt, String sessionId, Initiator initiator) implements ModelScope {
        public NoResourceScope {
            required(snapshotId); required(digest); required(sessionId);
            if (schemaVersion != 1) throw new IllegalArgumentException("UNSUPPORTED_SCOPE_VERSION");
            Objects.requireNonNull(capturedAt); Objects.requireNonNull(initiator);
        }
    }

    /** References immutable read-profile/capture metadata; contains no facts or credentials. */
    public record BoundReadCaptureRef(int factsSchemaVersion, String captureId, String profile,
                                       String capabilityDigest, String factsDigest) {
        public BoundReadCaptureRef {
            if (factsSchemaVersion != 1) throw new IllegalArgumentException("UNSUPPORTED_FACTS_VERSION");
            required(captureId); required(profile); required(capabilityDigest); required(factsDigest);
            if (!"inventory-stats-cluster-v1".equals(profile)) throw new IllegalArgumentException("UNSUPPORTED_READ_PROFILE");
        }
    }

    /** Frozen identity and complete generation set. Empty hosts still means zero targets. */
    public record BoundReadScope(String snapshotId, int schemaVersion, String digest,
            Instant capturedAt, String sessionId, Initiator initiator,
            String bindingResourceAgentId, ResourceType resourceType, String resourceId,
            long resourceGeneration, long membershipRevision, List<ResourceScope.HostTarget> hosts,
            BoundReadCaptureRef capture) implements ModelScope {
        public BoundReadScope {
            required(snapshotId); required(digest); required(sessionId); Objects.requireNonNull(capturedAt);
            Objects.requireNonNull(initiator); Objects.requireNonNull(capture);
            if (!digest.equals(capture.capabilityDigest())) throw new IllegalArgumentException("BOUND_SCOPE_DIGEST_MISMATCH");
            if (schemaVersion != 2) throw new IllegalArgumentException("UNSUPPORTED_SCOPE_VERSION");
            long userId;
            try { userId = Long.parseLong(initiator.userId()); }
            catch (NumberFormatException invalid) { throw new IllegalArgumentException("INVALID_USER"); }
            // Reuse P1 identity validation and canonical host ordering, without granting its tools.
            var identity = new ResourceScope(bindingResourceAgentId, resourceType, resourceId,
                    resourceGeneration, userId, initiator.sourceIp(), List.copyOf(hosts), membershipRevision);
            if (identity.hosts().size() != hosts.size()) throw new IllegalArgumentException("DUPLICATE_HOST");
            hosts = List.copyOf(identity.hosts());
        }
    }

    /** Root limits; maxTokens is compatibility configuration in ACTUAL_USAGE. Calls/deadline remain finite. */
    public record BudgetLimits(long maxModelCalls, long maxTokens, Instant deadlineAt) {
        public BudgetLimits {
            positive(maxModelCalls); positive(maxTokens); Objects.requireNonNull(deadlineAt);
        }
    }

    /** STRICT reserves bounded input plus maximum output; explicit ACTUAL_USAGE reserves zero tokens. */
    public record Reservation(String reservationId, long tokens, TeamBudgetMode budgetMode) {
        public Reservation(String reservationId, long tokens) { this(reservationId, tokens, TeamBudgetMode.STRICT); }
        public Reservation { required(reservationId); reservation(tokens, budgetMode); }
    }

    /** UNKNOWN keeps its reservation; it cannot be represented as a settled zero usage. */
    public record Usage(long inputTokens, long outputTokens, boolean providerReported) {
        public Usage { nonNegative(inputTokens); nonNegative(outputTokens); Math.addExact(inputTokens, outputTokens); }
    }

    /** Current write capability: checked against DB owner/fence/expiry, not trusted as a bearer token. */
    public record Lease(RunRef run, String ownerId, long fence, long workRevision, Instant expiresAt) {
        public Lease {
            Objects.requireNonNull(run); required(ownerId); positive(fence);
            nonNegative(workRevision); Objects.requireNonNull(expiresAt);
        }
    }

    public record WorkView(WorkRef ref, ExecutionState state, ExecutionOutcome outcome, long revision,
                           String activeRunId, List<String> unresolvedCallIds) {
        public WorkView {
            Objects.requireNonNull(ref); Objects.requireNonNull(state); nonNegative(revision);
            if ((state == ExecutionState.FINISHED) != (outcome != null)) {
                throw new IllegalArgumentException("OUTCOME_REQUIRES_FINISHED");
            }
            unresolvedCallIds = List.copyOf(unresolvedCallIds);
        }
    }

    /** Returned only after RUNNING admission commits. Must never be reused to resend a request. */
    public record ModelPermit(CallRef call, Speaker speaker, ModelScope scope, Lease lease,
                              long callRevision, Reservation reservation, String modelConfigurationRef,
                              String inputRef, String inputDigest, long maxOutputTokens, Instant deadlineAt,
                              ModelPhase phase, String sourcePlanningCallId, String sourceDecisionDigest,
                              long rootCancellationGeneration, TeamBudgetMode budgetMode) {
        public ModelPermit(CallRef call, Speaker speaker, ModelScope scope, Lease lease,
                long callRevision, Reservation reservation, String modelConfigurationRef,
                String inputRef, String inputDigest, long maxOutputTokens, Instant deadlineAt,
                ModelPhase phase, String sourcePlanningCallId, String sourceDecisionDigest,
                long rootCancellationGeneration) {
            this(call, speaker, scope, lease, callRevision, reservation, modelConfigurationRef,
                    inputRef, inputDigest, maxOutputTokens, deadlineAt, phase, sourcePlanningCallId,
                    sourceDecisionDigest, rootCancellationGeneration, TeamBudgetMode.STRICT);
        }
        /** ROOT_ONLY compatibility: no consultation source is invented for historical SINGLE. */
        public ModelPermit(CallRef call, Speaker speaker, NoResourceScope scope, Lease lease,
                long callRevision, Reservation reservation, String modelConfigurationRef,
                String inputRef, String inputDigest, long maxOutputTokens, Instant deadlineAt) {
            this(call, speaker, scope, lease, callRevision, reservation, modelConfigurationRef,
                    inputRef, inputDigest, maxOutputTokens, deadlineAt, ModelPhase.SINGLE, null, null, 0);
        }
        public ModelPermit {
            Objects.requireNonNull(call); Objects.requireNonNull(speaker); Objects.requireNonNull(scope);
            Objects.requireNonNull(lease); Objects.requireNonNull(reservation); nonNegative(callRevision);
            required(modelConfigurationRef); required(inputRef); required(inputDigest);
            positive(maxOutputTokens); Objects.requireNonNull(deadlineAt);
            Objects.requireNonNull(phase); nonNegative(rootCancellationGeneration);
            if (phase == ModelPhase.EXPERT || phase == ModelPhase.SUMMARY) {
                required(sourcePlanningCallId); required(sourceDecisionDigest);
            } else if (sourcePlanningCallId != null || sourceDecisionDigest != null) {
                throw new IllegalArgumentException("INVALID_PHASE_SOURCE");
            }
            if (!call.run().equals(lease.run()) || !call.run().work().sessionId().equals(scope.sessionId())) {
                throw new IllegalArgumentException("RELATION_MISMATCH");
            }
            if (Objects.requireNonNull(budgetMode) != reservation.budgetMode()
                    || (budgetMode == TeamBudgetMode.STRICT && maxOutputTokens > reservation.tokens())) {
                throw new IllegalArgumentException("INVALID_RESERVATION");
            }
        }
        public CallKind kind() { return CallKind.MODEL; }
    }

    static void required(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("REQUIRED_VALUE");
    }
    static void reservation(long tokens, TeamBudgetMode mode) {
        Objects.requireNonNull(mode);
        if (mode == TeamBudgetMode.STRICT) positive(tokens);
        else if (tokens != 0) throw new IllegalArgumentException("INVALID_RESERVATION");
    }
    static void nonNegative(long value) {
        if (value < 0) throw new IllegalArgumentException("NEGATIVE_VALUE");
    }
    static void positive(long value) {
        if (value <= 0) throw new IllegalArgumentException("POSITIVE_VALUE_REQUIRED");
    }
}
