package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.vo.TeamViews;
import com.easyshell.server.ai.resource.ResourceScope;
import java.util.List;

/** Internal server API. Caller owns the transaction and session-first database lock protocol. */
public interface TeamTranscriptAppender {
    AppendResult append(MessageAppend command);
    /** Internal pre-ledger check; implementations must explicitly support bound append. */
    default void verifyBoundWork(String sessionId, String topicId, String workItemId) {
        throw new TeamFailure(409, "BOUND_VERIFIER_UNAVAILABLE");
    }
    EventReceipt appendEvent(EventAppend command);

    record Target(String sessionId, String topicId) {}
    sealed interface MessageBody permits UserText, AgentResult, ConsultationRequest, ConsultationReply {}
    record ConsultationRequest(String content) implements MessageBody {}
    record ConsultationReply(String content) implements MessageBody {}
    record UserText(String content) implements MessageBody {}
    record AgentResult(String content) implements MessageBody {}
    sealed interface MessageProvenance permits UserSubmission, AgentRun, ConsultationRequestSource, ConsultationReplySource {}
    record RootAdmission(String rootWorkItemId, String rootRunId, long rootAdmissionFence,
                         long rootCancellationGeneration) {}
    record ConsultationRequestSource(RootAdmission root, String childWorkItemId, String childRunId,
            String consultationCallId, long expectedConsultationRevision, String rootLeaseOwnerId) implements MessageProvenance {}
    record ConsultationReplySource(RootAdmission root, String childWorkItemId, String childRunId,
            String consultationCallId, String expertCallId, long expertAdmissionFence,
            long expectedExpertCallRevision, String expertLeaseOwnerId) implements MessageProvenance {}
    /** Server-only admission context; the one-argument form remains the global-team form. */
    record UserSubmission(String receptionOperationId, TeamAdmissionContext context) implements MessageProvenance {
        public UserSubmission(String receptionOperationId) { this(receptionOperationId, new TeamAdmissionContext.Global()); }
    }
    record AgentRun(String workItemId, String runId, String callId, long admissionFence,
                    long expectedCallRevision, String leaseOwnerId) implements MessageProvenance {}
    record Address(String participantId) {}
    record MessageAppend(Target target, MessageBody body, MessageProvenance provenance,
                         List<Address> addresses, String replyToMessageId) {
        public MessageAppend { addresses = List.copyOf(addresses); }
    }
    record AppendResult(String messageId, String messageSeq, EventReceipt messageCreated) {}
    record EventReceipt(String eventId, String eventSeq) {}
    sealed interface EventActorSource permits ReceptionActor, ActiveUserActor, SessionServiceActor, LedgerActor,
            UserLifecycleActor, SystemLifecycleActor {}
    record LedgerActor(String workItemId, String runId, String callId) implements EventActorSource {}
    record UserLifecycleActor(LedgerActor ledger, long userId) implements EventActorSource {}
    record SystemLifecycleActor(LedgerActor ledger) implements EventActorSource {}
    record ReceptionActor(String receptionOperationId) implements EventActorSource {}
    /** Server-only lifecycle event source, resolved against the active account; never a controller DTO. */
    record ActiveUserActor(Long userId) implements EventActorSource {}
    record SessionServiceActor() implements EventActorSource {}
    sealed interface TranscriptEvent permits ReceptionChanged, ParticipantChanged, TopicChanged, WorkItemChanged, RunChanged, CallChanged {}
    record WorkItemChanged(String workItemId) implements TranscriptEvent {}
    record RunChanged(String workItemId, String runId) implements TranscriptEvent {}
    record CallChanged(String workItemId, String runId, String callId) implements TranscriptEvent {}
    record ReceptionChanged(String receptionOperationId) implements TranscriptEvent {}
    record ParticipantChanged(String participantId) implements TranscriptEvent {}
    record TopicChanged(String topicId) implements TranscriptEvent {}
    record EventAppend(String sessionId, EventActorSource actorSource, TranscriptEvent payload) {}
}
