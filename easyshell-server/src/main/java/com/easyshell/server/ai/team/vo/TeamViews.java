package com.easyshell.server.ai.team.vo;

import com.easyshell.server.ai.team.entity.TeamTypes.*;

import java.time.Instant;
import java.util.List;

/** IDs, revisions and sequence numbers cross the API boundary as opaque strings. */
public final class TeamViews {
    private TeamViews() {}

    public record Qualification(boolean historyReadable, boolean messageStoreAvailable,
                                boolean conversationAvailable, boolean executionAvailable, String reason,
                                com.easyshell.server.ai.team.model.TeamBudgetMode budgetMode) {
        public Qualification(boolean historyReadable, boolean messageStoreAvailable,
                             boolean conversationAvailable, boolean executionAvailable, String reason) {
            this(historyReadable, messageStoreAvailable, conversationAvailable, executionAvailable, reason, null);
        }
    }
    public record Session(String id, String title, SessionMode mode, String resourceAgentId,
                          String coordinatorParticipantId, String revision, Instant archivedAt,
                          Qualification qualification) {}
    public record Participant(String id, String sessionId, ParticipantKind kind, String userId,
                              String agentIdentityId, ParticipantRole role, ParticipantState state,
                              String displayNameSnapshot, Instant joinedAt, Instant leftAt, String revision) {}
    public record Topic(String id, String sessionId, String title, String coordinatorParticipantId,
                        TopicState state, String revision) {}
    public record Actor(ActorKind kind, String userId, String participantId, String agentIdentityId,
                        Producer producer, String displayNameSnapshot) {}
    public record Provenance(ProvenanceType type, String receptionOperationId,
                             String eventId, Producer producer, String legacyMessageId,
                             String workItemId, String runId, String callId) {
        public Provenance(ProvenanceType type, String receptionOperationId, String eventId,
                          Producer producer, String legacyMessageId) {
            this(type, receptionOperationId, eventId, producer, legacyMessageId, null, null, null);
        }
    }
    public record Mention(String participantId, MentionPurpose purpose) {}
    public record Message(String id, String sessionId, String messageSeq, String topicId,
                          Actor sender, MessageKind kind, String content, List<Mention> mentions,
                          String replyToMessageId, Instant createdAt, Provenance provenance) {
        public Message { mentions = List.copyOf(mentions); }
    }
    public record Error(String reason, boolean retryable) {}
    public record Result(String sessionId, String messageId, String topicId, String participantId,
                         List<String> workItemIds) {
        public Result { workItemIds = List.copyOf(workItemIds); }
    }
    public record Reception(String receptionOperationId, String sessionId, String requesterUserId,
                            OperationType operationType, ReceptionStatus status, Instant createdAt,
                            Instant updatedAt, Instant idempotencyExpiresAt, Result result, Error error) {}
    public record Page<T>(List<T> items, String nextCursor, boolean hasMore, String snapshotCursor) {
        public Page { items = List.copyOf(items); }
    }
    public record Event(int schemaVersion, String eventId, String sessionId, String seq,
                        Instant occurredAt, String type, String topicId, Actor actor, EventPayload payload) {}
    public sealed interface EventPayload permits MessageCreated, ReceptionChanged, ParticipantChanged, TopicChanged,
            WorkItemChanged, RunChanged, CallChanged {}
    public record WorkItemChanged(String workItemId, String topicId, String activeRunId, String revision,
                                  ExecutionState state, ExecutionOutcome outcome, String initiatorUserId,
                                  String executionOwnerId) implements EventPayload {}
    public record RunChanged(String workItemId, String runId, String topicId, int attempt, String revision,
                             ExecutionState state, ExecutionOutcome outcome) implements EventPayload {}
    public record CallChanged(String workItemId, String runId, String callId, String topicId, String revision,
                              CallKind callKind, CallStatus status, String speakerParticipantId,
                              String speakerAgentIdentityId, UsageStatus usageStatus, SettlementState settlementState,
                              String settledModelCalls, String settledTokens, String reservedTokens) implements EventPayload {}
    public record MessageCreated(String messageId, String messageSeq) implements EventPayload {}
    public record ReceptionChanged(String receptionOperationId, ReceptionStatus status,
                                   Result result, Error error) implements EventPayload {}
    public record ParticipantChanged(String participantId, String revision,
                                     ParticipantState state) implements EventPayload {}
    public record TopicChanged(String topicId, String revision, TopicState state) implements EventPayload {}
}
