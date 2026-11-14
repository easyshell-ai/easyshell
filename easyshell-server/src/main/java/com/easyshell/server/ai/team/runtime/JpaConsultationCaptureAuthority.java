package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;
import java.time.Clock;
import java.time.ZoneOffset;
import java.nio.charset.StandardCharsets;
import com.fasterxml.jackson.databind.ObjectMapper;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;

/** Same-TX ledger checks. No model, mutable latest history, usage revision or alternative C0 parser. */
public final class JpaConsultationCaptureAuthority implements ConsultationCaptureAuthority {
    private final EntityManager em;
    private final ConsultationInputStore inputs;
    private final ConsultationRuntimePolicy policy;
    private final LiteUserAccess users;
    private final TeamCoordinatorDecisionParser decisions;
    private final Clock clock;
    private final BoundReadFactsPolicy bound;
    public JpaConsultationCaptureAuthority(EntityManager em, ConsultationInputStore inputs,
            ConsultationRuntimePolicy policy, LiteUserAccess users, TeamCoordinatorDecisionParser decisions) {
        this(em, inputs, policy, users, decisions, Clock.systemUTC());
    }
    public JpaConsultationCaptureAuthority(EntityManager em, ConsultationInputStore inputs,
            ConsultationRuntimePolicy policy, LiteUserAccess users, TeamCoordinatorDecisionParser decisions, Clock clock) {
        this(em, inputs, policy, users, decisions, clock, null);
    }
    public JpaConsultationCaptureAuthority(EntityManager em, ConsultationInputStore inputs,
            ConsultationRuntimePolicy policy, LiteUserAccess users, TeamCoordinatorDecisionParser decisions, Clock clock, BoundReadFactsPolicy bound) {
        this.em = Objects.requireNonNull(em); this.inputs = Objects.requireNonNull(inputs);
        this.policy = Objects.requireNonNull(policy); this.users = Objects.requireNonNull(users);
        this.decisions = Objects.requireNonNull(decisions);
        this.clock = Objects.requireNonNull(clock);
        this.bound = bound;
    }
    @Override public PlanningSource planning(WorkRef ref, long messageId) {
        var root = root(ref);
        require(root.getState() == ExecutionState.QUEUED && root.getCollaborationStage() == CollaborationStage.PLANNING
                && root.getActiveRunId() == null && root.getLeaseOwnerId() == null && root.getLeaseExpiresAt() == null,
                "INVALID_PLANNING_STATE");
        var source = source(root, messageId, null);
        if (root.getBindingResourceAgentId() != null) {
            return new PlanningSource(source, List.of(new com.easyshell.server.ai.team.model.TeamModelAdapter.Turn(
                    com.easyshell.server.ai.team.model.TeamModelAdapter.Role.USER,
                    em.find(AiChatMessage.class, messageId).getContent())), remaining(root));
        }
        var history = em.createQuery("select m from AiChatMessage m where m.sessionId = :s and m.topicId = :t "
                        + "and m.messageSeq <= :cutoff and m.provenanceType = :user and m.kind = :text order by m.messageSeq desc", AiChatMessage.class)
                .setParameter("s", ref.sessionId()).setParameter("t", ref.topicId()).setParameter("cutoff", source.messageCutoffSeq())
                .setParameter("user", ProvenanceType.USER_SUBMISSION).setParameter("text", MessageKind.TEXT).setMaxResults(100).getResultList();
        var ordered = new ArrayList<>(history); Collections.reverse(ordered);
        // Initial slice freezes verified USER history only; no unverified assistant or process_data.
        var turns = ordered.stream().filter(m -> m.getSenderKind() == ActorKind.USER && m.getSenderUserId() != null
                        && Objects.equals(m.getInitiatorUserId(), m.getSenderUserId()))
                .map(m -> new com.easyshell.server.ai.team.model.TeamModelAdapter.Turn(
                        com.easyshell.server.ai.team.model.TeamModelAdapter.Role.USER, m.getContent())).toList();
        return new PlanningSource(source, turns, remaining(root));
    }
    @Override public ExpertSource expert(ExpertInput command) {
        var root = root(command.root()); var planning = planningInput(command.root());
        var decision = decision(root, planning, command.sourcePlanningCall(), command.initialDecisionDigest());
        var child = child(root, command.child(), command.slot().childSlot());
        String question = command.slot() == TeamConsultationContract.ExpertSlot.RESOURCE ? decision.resourceQuestion() : decision.safetyQuestion();
        require(question.equals(command.question()), "EXPERT_QUESTION_MISMATCH");
        var q = consultation(root, child, command.consultationCallId());
        var request = em.find(AiChatMessage.class, Long.valueOf(command.requestMessageId()));
        require(request != null && request.getKind() == MessageKind.CONSULTATION_REQUEST
                && root.getSessionId().equals(request.getSessionId()) && root.getTopicId().equals(request.getTopicId())
                && q.getId().equals(request.getCallId()), "CONSULTATION_REQUEST_MISMATCH");
        var expert = expertIdentity(root, child);
        require(command.expert().participantId().equals(child.getRecipientParticipantId())
                && command.expert().agentIdentityId().equals(expert.identityId()), "EXPERT_IDENTITY_MISMATCH");
        return new ExpertSource(command.root(), source(root, planning.snapshot().sourceMessageId(), planning.snapshot().messageCutoffSeq()),
                command.slot().childSlot() == 1 ? Expert.OPERATIONS : Expert.SECURITY, child.getRecipientParticipantId(), expert.identityId(),
                question, Math.min(child.getMaxTokens(), ConsultationReservations.expert(child)));
    }
    @Override public SummarySource summary(SummaryInput command) {
        var root = root(command.root()); var planning = planningInput(command.root());
        require(root.getState() == ExecutionState.WAITING_CHILDREN && root.getCollaborationStage() == CollaborationStage.CONSULTING
                && root.getLeaseOwnerId() == null && root.getLeaseExpiresAt() == null, "ROOT_NOT_READY_FOR_SUMMARY");
        var guard = command.advanceGuard();
        require(guard != null && command.root().equals(guard.root())
                && Objects.equals(root.getRevision(), guard.expectedRootRevision())
                && Objects.equals(root.getCancellationGeneration(), guard.expectedCancellationGeneration()), "ROOT_ADVANCE_GUARD_MISMATCH");
        var decision = decision(root, planning, command.sourcePlanningCall(), command.initialDecisionDigest());
        var original = source(root, planning.snapshot().sourceMessageId(), planning.snapshot().messageCutoffSeq());
        var resource = evidence(root, command.resource(), 1, decision.resourceQuestion());
        var safety = evidence(root, command.safety(), 2, decision.safetyQuestion());
        // Source USER and frozen I0 stay unchanged. SUMMARY's evidence cutoff must also cover
        // committed replies; derive it only from validated slots, never from latest conversation.
        long cutoff = original.messageCutoffSeq();
        for (var slot : List.of(resource, safety)) {
            if (slot.reply() == null) continue;
            var message = em.find(AiChatMessage.class, Long.valueOf(slot.reply().messageId()));
            require(message.getMessageSeq() != null && message.getMessageSeq() > original.messageCutoffSeq(), "EXPERT_REPLY_INVALID");
            cutoff = Math.max(cutoff, message.getMessageSeq());
        }
        var session = em.find(AiChatSession.class, root.getSessionId());
        require(session.getLastMessageSeq() >= cutoff, "SUMMARY_CUTOFF_INVALID");
        return new SummarySource(new Source(original.sourceMessageId(), cutoff, original.coordinatorParticipantId(), original.coordinatorIdentityId()),
                resource, safety,
                ConsultationReservations.summary(em.find(AiTeamCall.class, command.sourcePlanningCall().callId()), new ObjectMapper()));
    }
    private Slot evidence(AiTeamWorkItem root, TeamConsultationContract.ExpertEvidence evidence, int number, String question) {
        require(evidence.slot().childSlot() == number, "EXPERT_SLOTS_INVALID");
        var q = em.find(AiTeamCall.class, evidence.consultationCallId());
        require(q != null, "CONSULTATION_CALL_NOT_FOUND");
        var childRef = new WorkRef(root.getSessionId(), root.getTopicId(), q.getWorkItemId());
        var child = child(root, childRef, number); consultation(root, child, q.getId());
        require(child.getState() == ExecutionState.FINISHED && child.getOutcome() != null, "EXPERT_NOT_TERMINAL");
        var registration = expertIdentity(root, child);
        Expert expert = number == 1 ? Expert.OPERATIONS : Expert.SECURITY;
        if (evidence.replyMessageId() != null) {
            require(child.getOutcome() == ExecutionOutcome.COMPLETED && q.getStatus() == CallStatus.SUCCEEDED,
                    "EXPERT_REPLY_NOT_COMPLETED");
            var reply = em.find(AiChatMessage.class, Long.valueOf(evidence.replyMessageId()));
            require(reply != null && reply.getKind() == MessageKind.CONSULTATION_REPLY && reply.getSenderKind() == ActorKind.AGENT
                    && reply.getProvenanceType() == ProvenanceType.AGENT_RUN && root.getSessionId().equals(reply.getSessionId())
                    && root.getTopicId().equals(reply.getTopicId()) && child.getId().equals(reply.getWorkItemId())
                    && child.getRecipientParticipantId().equals(reply.getSenderParticipantId())
                    && registration.identityId().equals(reply.getSenderAgentIdentityId()), "EXPERT_REPLY_INVALID");
            var call = em.find(AiTeamCall.class, reply.getCallId());
            require(call != null && call.getCallKind() == CallKind.MODEL && call.getModelPhase() == ModelPhase.EXPERT
                    && call.getStatus() == CallStatus.SUCCEEDED && child.getId().equals(call.getWorkItemId())
                    && root.getSessionId().equals(call.getSessionId()) && root.getTopicId().equals(call.getTopicId())
                    && Objects.equals(reply.getRunId(), call.getRunId()) && Objects.equals(call.getParentCallId(), q.getId())
                    && Objects.equals(call.getSpeakerParticipantId(), reply.getSenderParticipantId())
                    && Objects.equals(call.getSpeakerAgentIdentityId(), reply.getSenderAgentIdentityId()), "EXPERT_REPLY_INVALID");
            return new Slot(expert, childRef, child.getRecipientParticipantId(), registration.identityId(), question, q.getId(),
                    TerminalOutcome.SUCCEEDED, new Reply(reply.getId().toString(), reply.getRunId(), call.getId(), reply.getContent()), null);
        }
        var missing = evidence.missingReason();
        require(missing != null && switch (missing) {
            case FAILED -> child.getOutcome() == ExecutionOutcome.FAILED;
            case CANCELLED -> child.getOutcome() == ExecutionOutcome.CANCELLED;
            case REMOTE_UNKNOWN -> child.getOutcome() == ExecutionOutcome.UNKNOWN;
        }, "EXPERT_MISSING_REASON_INVALID");
        return new Slot(expert, childRef, child.getRecipientParticipantId(), registration.identityId(), question, q.getId(),
                missing == MissingReason.FAILED ? TerminalOutcome.FAILED : missing == MissingReason.CANCELLED
                        ? TerminalOutcome.CANCELLED : TerminalOutcome.UNKNOWN, null, missing);
    }
    private AiTeamWorkItem root(WorkRef ref) {
        require(TransactionSynchronizationManager.isActualTransactionActive(), "RUNTIME_TRANSACTION_REQUIRED"); policy.requireEnabled();
        if (bound != null) {
            require(!TransactionSynchronizationManager.isCurrentTransactionReadOnly(), "RUNTIME_WRITE_TRANSACTION_REQUIRED");
            em.find(AiChatSession.class, ref.sessionId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            em.find(AiTeamTopic.class, ref.topicId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        }
        var root = em.find(AiTeamWorkItem.class, ref.workItemId());
        require(root != null && ref.sessionId().equals(root.getSessionId()) && ref.topicId().equals(root.getTopicId())
                && root.getId().equals(root.getRootWorkItemId()) && root.getParentWorkItemId() == null
                && root.getExecutionPlan() == ExecutionPlan.ONE_ROUND_TWO_EXPERTS,
                "CONSULTATION_ROOT_REQUIRED");
        users.requireActive(root.getInitiatorUserId());
        var s = em.find(AiChatSession.class, ref.sessionId()); var t = em.find(AiTeamTopic.class, ref.topicId());
        require(s != null && s.getRuntimeMode() == RuntimeMode.CONSULTATION_V1
                && Objects.equals(s.getResourceAgentId(), root.getBindingResourceAgentId())
                && s.getArchivedAt() == null && s.getTeamEnabledAt() != null && t != null && t.getState() == TopicState.OPEN
                && ref.sessionId().equals(t.getSessionId()), "CONSULTATION_SESSION_REQUIRED");
        if (root.getBindingResourceAgentId() != null) {
            require(bound != null, "BOUND_READ_DISABLED"); bound.verifyDocument(root);
        }
        return root;
    }
    private Source source(AiTeamWorkItem root, long messageId, Long cutoff) {
        var m = em.find(AiChatMessage.class, messageId); var s = em.find(AiChatSession.class, root.getSessionId());
        require(m != null && root.getSessionId().equals(m.getSessionId()) && root.getTopicId().equals(m.getTopicId())
                && m.getProvenanceType() == ProvenanceType.USER_SUBMISSION && m.getKind() == MessageKind.TEXT
                && m.getSenderKind() == ActorKind.USER && Objects.equals(m.getSenderUserId(), root.getInitiatorUserId())
                && Objects.equals(m.getInitiatorUserId(), root.getInitiatorUserId())
                && m.getMessageSeq() != null && (cutoff == null ? Objects.equals(m.getMessageSeq(), s.getLastMessageSeq())
                        : Objects.equals(m.getMessageSeq(), cutoff)), "INVALID_SOURCE_MESSAGE");
        require(m.getReceptionOperationId() != null && UUID.nameUUIDFromBytes(("team-root:" + root.getSessionId() + ":"
                + m.getReceptionOperationId()).getBytes(StandardCharsets.UTF_8)).toString().equals(root.getId()), "INVALID_SOURCE_MESSAGE");
        var reception = em.find(AiTeamReceptionOperation.class, m.getReceptionOperationId());
        require(reception != null && root.getSessionId().equals(reception.getSessionId())
                && Objects.equals(root.getInitiatorUserId(), reception.getRequesterUserId())
                && reception.getOperationType() == OperationType.SEND_MESSAGE
                && (cutoff == null ? reception.getStatus() == ReceptionStatus.ACCEPTED
                    && reception.getApplyDeadlineAt() != null && reception.getApplyDeadlineAt().toInstant(ZoneOffset.UTC).isAfter(clock.instant())
                    : reception.getStatus() == ReceptionStatus.APPLIED || reception.getStatus() == ReceptionStatus.ACCEPTED),
                "INVALID_SOURCE_MESSAGE");
        return new Source(messageId, m.getMessageSeq(), root.getCoordinatorParticipantId(), ProfessionalRegistration.IDENTITY_ID);
    }
    private ConsultationInputStore.PhaseInput planningInput(WorkRef ref) {
        return inputs.find(ref, ModelPhase.PLANNING).orElseThrow(() -> failure("PLANNING_INPUT_NOT_FOUND"));
    }
    private TeamConsultationContract.Consult decision(AiTeamWorkItem root, ConsultationInputStore.PhaseInput input,
            com.easyshell.server.ai.team.execution.TeamExecutionTypes.CallRef ref, String digest) {
        require(ref != null && root.getId().equals(ref.run().work().workItemId())
                && root.getSessionId().equals(ref.run().work().sessionId()) && root.getTopicId().equals(ref.run().work().topicId())
                && digest != null && !digest.isBlank(), "PLANNING_SOURCE_MISMATCH");
        var call = em.find(AiTeamCall.class, ref.callId());
        require(call != null && root.getId().equals(call.getWorkItemId()) && root.getSessionId().equals(call.getSessionId())
                && root.getTopicId().equals(call.getTopicId()) && call.getModelPhase() == ModelPhase.PLANNING
                && call.getCallKind() == CallKind.MODEL && call.getStatus() == CallStatus.SUCCEEDED
                && ref.run().runId().equals(call.getRunId())
                && input.snapshot().id().equals(call.getModelInputId()) && digest.equals(call.getDecisionDigest()), "PLANNING_SOURCE_MISMATCH");
        var parsed = decisions.parse(call.getDecisionJson());
        require(parsed.decisionDigest().equals(digest) && parsed.decision() instanceof TeamConsultationContract.Consult, "PLANNING_SOURCE_MISMATCH");
        return (TeamConsultationContract.Consult) parsed.decision();
    }
    private AiTeamWorkItem child(AiTeamWorkItem root, WorkRef ref, int slot) {
        var child = em.find(AiTeamWorkItem.class, ref.workItemId());
        require(child != null && root.getSessionId().equals(ref.sessionId()) && root.getTopicId().equals(ref.topicId())
                && ref.sessionId().equals(child.getSessionId()) && ref.topicId().equals(child.getTopicId())
                && root.getId().equals(child.getParentWorkItemId()) && root.getId().equals(child.getRootWorkItemId())
                && Integer.valueOf(1).equals(child.getDepth()) && Integer.valueOf(slot).equals(child.getChildSlot())
                && Objects.equals(child.getBindingResourceAgentId(), root.getBindingResourceAgentId())
                && Objects.equals(root.getInitiatorUserId(), child.getInitiatorUserId()), "EXPERT_CHILD_REQUIRED");
        if (root.getBindingResourceAgentId() != null) {
            require(bound != null, "BOUND_READ_DISABLED");
            require(bound.verifyDocument(child).capture().equals(bound.verifyDocument(root).capture())
                    && Objects.equals(child.getParentScopeSnapshotId(), root.getScopeSnapshotId())
                    && child.getScopeDigest().equals(root.getScopeDigest()), "BOUND_SCOPE_NOT_FULLY_INHERITED");
        }
        return child;
    }
    private AiTeamCall consultation(AiTeamWorkItem root, AiTeamWorkItem child, String id) {
        var q = em.find(AiTeamCall.class, id);
        require(q != null && q.getCallKind() == CallKind.CONSULTATION && root.getSessionId().equals(q.getSessionId())
                && root.getTopicId().equals(q.getTopicId()) && child.getId().equals(q.getWorkItemId())
                && root.getId().equals(q.getRequesterWorkItemId())
                && child.getRecipientParticipantId().equals(q.getRecipientParticipantId()), "CONSULTATION_CALL_MISMATCH"); return q;
    }
    private ProfessionalRegistration expertIdentity(AiTeamWorkItem root, AiTeamWorkItem child) {
        var r = Integer.valueOf(1).equals(child.getChildSlot()) ? ProfessionalRegistration.operations() : ProfessionalRegistration.security();
        var p = em.find(AiTeamParticipant.class, child.getRecipientParticipantId());
        var i = em.find(AiTeamIdentity.class, r.identityId());
        require(p != null && i != null && root.getSessionId().equals(p.getSessionId()) && p.getKind() == ParticipantKind.AGENT
                && p.getResourceAgentId() == null && r.identityId().equals(p.getAgentIdentityId()) && r.templateRef().equals(p.getTemplateRef())
                && i.getKind() == IdentityKind.PROFESSIONAL && i.getResourceAgentId() == null
                && r.registrationKey().equals(i.getRegistrationKey()) && r.templateRef().equals(i.getTemplateRef()), "EXPERT_IDENTITY_MISMATCH");
        return r;
    }
    private static long remaining(AiTeamWorkItem root) {
        if (root.getBudgetMode() == com.easyshell.server.ai.team.model.TeamBudgetMode.ACTUAL_USAGE) return 0;
        return Math.subtractExact(Math.subtractExact(root.getMaxTokens(), root.getConsumedTokens()), root.getReservedTokens());
    }
}
