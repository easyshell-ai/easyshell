package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpertSlot;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import jakarta.persistence.EntityManager;
import java.util.Objects;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;

/** Real state-service policy: three controlled seats/configs plus explicit finite child/summary envelopes. */
public final class RuntimeConsultationExecutionPolicy implements Policy {
    private final EntityManager em;
    private final TeamRuntimePolicy model;
    private final ConsultationRuntimePolicy consultation;
    private final RuntimeTeamRosterProvider roster;
    private final Envelopes limits;
    private final BoundReadFactsPolicy bound;
    public RuntimeConsultationExecutionPolicy(EntityManager em, TeamRuntimePolicy model, ConsultationRuntimePolicy consultation,
            RuntimeTeamRosterProvider roster, Envelopes limits) {
        this(em, model, consultation, roster, limits, null);
    }
    public RuntimeConsultationExecutionPolicy(EntityManager em, TeamRuntimePolicy model, ConsultationRuntimePolicy consultation,
            RuntimeTeamRosterProvider roster, Envelopes limits, BoundReadFactsPolicy bound) {
        this.em = Objects.requireNonNull(em); this.model = Objects.requireNonNull(model);
        this.consultation = Objects.requireNonNull(consultation); this.roster = Objects.requireNonNull(roster);
        this.limits = Objects.requireNonNull(limits);
        this.bound = bound;
    }
    @Override public void requireEligible(WorkRef ref, long user) {
        // The real resource verifier is writable, same-TX authority. Scheduling uses the explicit hint below.
        lockSessionTopic(ref);
        var root = root(ref);
        require(Objects.equals(root.getInitiatorUserId(), user), "ACTOR_INELIGIBLE");
        requireSession(ref.sessionId(), root.getCoordinatorParticipantId(), user, root.getTopicId());
        if (root.getBindingResourceAgentId() != null) { require(bound != null, "BOUND_READ_DISABLED"); bound.verifyDocument(root); }
    }
    public void requireEligibleHint(WorkRef ref, long user) {
        var root = root(ref);
        require(Objects.equals(root.getInitiatorUserId(), user), "ACTOR_INELIGIBLE");
        requireSession(ref.sessionId(), root.getCoordinatorParticipantId(), user, root.getTopicId());
    }
    public Speaker expertHint(WorkRef ref, ExpertSlot slot) {
        var root = root(ref); requireEligibleHint(ref, root.getInitiatorUserId());
        require(slot != null, "EXPERT_IDENTITY_MISMATCH");
        return seat(ref.sessionId(), slot == ExpertSlot.RESOURCE ? ProfessionalRegistration.operations() : ProfessionalRegistration.security());
    }
    private void lockSessionTopic(WorkRef ref) {
        var session = em.find(AiChatSession.class, ref.sessionId());
        if (session != null && session.getResourceAgentId() != null) {
            require(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                    && !org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly(),
                    "RUNTIME_WRITE_TRANSACTION_REQUIRED");
            em.find(AiChatSession.class, ref.sessionId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            em.find(AiTeamTopic.class, ref.topicId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        }
    }
    /** Read-only session capability path, shared by the public qualification projection. */
    public void requireSession(String sessionId, String coordinator, long user, String topicId) {
        consultation.requireEnabled();
        var session = em.find(AiChatSession.class, sessionId); var topic = em.find(AiTeamTopic.class, topicId);
        require(session != null && session.getRuntimeMode() == RuntimeMode.CONSULTATION_V1, "CONSULTATION_SESSION_REQUIRED");
        var speaker = model.requireCoordinator(session, topic, user);
        require(speaker.participantId().equals(coordinator), "COORDINATOR_INELIGIBLE");
        roster.requireRoster(RuntimeMode.CONSULTATION_V1); // all three templates/configs/counters/credential versions.
        seat(sessionId, ProfessionalRegistration.operations()); seat(sessionId, ProfessionalRegistration.security());
    }
    @Override public Speaker expert(WorkRef ref, ExpertSlot slot) {
        var root = root(ref); requireEligible(ref, root.getInitiatorUserId());
        require(slot != null, "EXPERT_IDENTITY_MISMATCH");
        return seat(ref.sessionId(), slot == ExpertSlot.RESOURCE ? ProfessionalRegistration.operations() : ProfessionalRegistration.security());
    }
    @Override public Envelopes envelopes(WorkRef ref) {
        var root = root(ref); requireEligible(ref, root.getInitiatorUserId());
        if (root.getBudgetMode() == com.easyshell.server.ai.team.model.TeamBudgetMode.ACTUAL_USAGE) return new Envelopes(0, 0, 0);
        require(limits.resourceTokens() > 0 && limits.safetyTokens() > 0 && limits.summaryTokens() > 0, "INVALID_RESERVATION");
        long total = Math.addExact(Math.addExact(limits.resourceTokens(), limits.safetyTokens()), limits.summaryTokens());
        require(total <= Math.subtractExact(Math.subtractExact(root.getMaxTokens(), root.getConsumedTokens()), root.getReservedTokens()),
                "BUDGET_EXHAUSTED");
        return limits;
    }
    private Speaker seat(String sessionId, ProfessionalRegistration registration) {
        var seats = em.createQuery("select p from AiTeamParticipant p where p.sessionId = :s and p.agentIdentityId = :i "
                        + "and p.state = :active", AiTeamParticipant.class)
                .setParameter("s", sessionId).setParameter("i", registration.identityId()).setParameter("active", ParticipantState.ACTIVE)
                .setMaxResults(2).getResultList();
        require(seats.size() == 1, "EXPERT_IDENTITY_MISMATCH"); var p = seats.get(0);
        var i = em.find(AiTeamIdentity.class, registration.identityId());
        require(p.getKind() == ParticipantKind.AGENT && p.getAgentIdentityKind() == IdentityKind.PROFESSIONAL
                && p.getResourceAgentId() == null && registration.templateRef().equals(p.getTemplateRef())
                && i != null && i.getKind() == IdentityKind.PROFESSIONAL && i.getState() == IdentityState.ACTIVE
                && i.getResourceAgentId() == null && registration.registrationKey().equals(i.getRegistrationKey())
                && registration.templateRef().equals(i.getTemplateRef()), "EXPERT_IDENTITY_MISMATCH");
        return new Speaker(p.getId(), i.getId());
    }
    private AiTeamWorkItem root(WorkRef ref) {
        consultation.requireEnabled();
        var root = em.find(AiTeamWorkItem.class, ref.workItemId());
        require(root != null && ref.sessionId().equals(root.getSessionId()) && ref.topicId().equals(root.getTopicId())
                && root.getId().equals(root.getRootWorkItemId()) && root.getParentWorkItemId() == null
                && root.getExecutionPlan() == ExecutionPlan.ONE_ROUND_TWO_EXPERTS
                && Long.valueOf(0).equals(root.getMaxToolCalls()), "CONSULTATION_ROOT_REQUIRED"); return root;
    }
}
