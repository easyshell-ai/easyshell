package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.AiTeamTopic;
import com.easyshell.server.ai.team.entity.TeamTypes.TopicState;
import com.easyshell.server.ai.team.service.ModelTeamQualificationProvider;
import com.easyshell.server.ai.team.service.TeamFailure;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Objects;
import java.util.Set;

/** Read-only capability projection. Never admits work, registers identities or constructs a model. */
public final class RuntimeModelTeamQualificationProvider implements ModelTeamQualificationProvider {
    private static final Set<String> PUBLIC_REASONS = Set.of("TEAM_EXECUTION_DISABLED", "GLOBAL_TEAM_REQUIRED",
            "COORDINATOR_INELIGIBLE", "REGISTRATION_UNAVAILABLE", "TEMPLATE_UNAVAILABLE",
            "FIXED_CONFIGURATION_UNAVAILABLE", "TOKEN_COUNTER_UNAVAILABLE", "CREDENTIAL_VERSION_UNAVAILABLE",
            "MODEL_CATALOG_UNAVAILABLE");
    private final EntityManager em;
    private final TeamRuntimePolicy policy;
    private final TransactionTemplate reads;
    private final ConsultationRuntimePolicy consultation;
    private final RuntimeConsultationExecutionPolicy consultationEligibility;
    private final BoundReadFactsPolicy bound;

    public RuntimeModelTeamQualificationProvider(EntityManager em, TeamRuntimePolicy policy,
                                                 PlatformTransactionManager transactions) {
        this(em, policy, transactions, new ConsultationRuntimePolicy(policy), null);
    }
    public RuntimeModelTeamQualificationProvider(EntityManager em, TeamRuntimePolicy policy,
            PlatformTransactionManager transactions, ConsultationRuntimePolicy consultation,
            RuntimeConsultationExecutionPolicy consultationEligibility) {
        this(em, policy, transactions, consultation, consultationEligibility, null);
    }
    public RuntimeModelTeamQualificationProvider(EntityManager em, TeamRuntimePolicy policy,
            PlatformTransactionManager transactions, ConsultationRuntimePolicy consultation,
            RuntimeConsultationExecutionPolicy consultationEligibility, BoundReadFactsPolicy bound) {
        this.em = Objects.requireNonNull(em); this.policy = Objects.requireNonNull(policy);
        this.consultation = Objects.requireNonNull(consultation); this.consultationEligibility = consultationEligibility;
        this.bound = bound;
        reads = new TransactionTemplate(Objects.requireNonNull(transactions)); reads.setReadOnly(true);
    }
    @Override public Qualification qualify(String sessionId, long actualUserId) {
        if (!policy.enabled()) return unavailable("TEAM_EXECUTION_DISABLED");
        if (sessionId == null || sessionId.isBlank() || actualUserId <= 0) return unavailable("MODEL_QUALIFICATION_UNAVAILABLE");
        try {
            return reads.execute(status -> qualifyInTransaction(sessionId, actualUserId));
        } catch (TeamFailure rejected) {
            return unavailable(PUBLIC_REASONS.contains(rejected.getMessage()) ? rejected.getMessage() : "MODEL_QUALIFICATION_UNAVAILABLE");
        } catch (RuntimeException unavailable) {
            // Do not expose SQL, authentication/provider errors, identifiers or raw exception messages.
            return unavailable("MODEL_QUALIFICATION_UNAVAILABLE");
        }
    }
    private Qualification qualifyInTransaction(String sessionId, long userId) {
        var session = em.find(AiChatSession.class, sessionId);
        if (session == null) return unavailable("SESSION_NOT_FOUND");
        if (session.getResourceAgentId() != null) {
            if (bound == null) return unavailable("BOUND_READ_DISABLED");
            bound.requireReadOnlyHint(session);
        }
        if (session.getArchivedAt() != null) return unavailable("SESSION_ARCHIVED");
        if (session.getTeamEnabledAt() == null || !Integer.valueOf(1).equals(session.getTeamSchemaVersion())) {
            return unavailable("TEAM_NOT_ENABLED");
        }
        if (session.getCoordinatorParticipantId() == null) return unavailable("COORDINATOR_INELIGIBLE");
        // Session-level projection checks an OPEN topic owned by its actual coordinator. Per-topic
        // execution eligibility is still checked authoritatively at admission, not granted by this hint.
        var topics = em.createQuery("select t from AiTeamTopic t where t.sessionId = :session "
                        + "and t.coordinatorParticipantId = :coordinator and t.state = :open order by t.id", AiTeamTopic.class)
                .setParameter("session", sessionId).setParameter("coordinator", session.getCoordinatorParticipantId())
                .setParameter("open", TopicState.OPEN).setMaxResults(1).getResultList();
        if (topics.isEmpty()) return unavailable("TOPIC_NOT_OPEN");
        policy.requireCoordinator(session, topics.get(0), userId);
        if (session.getRuntimeMode() == com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode.CONSULTATION_V1) {
            if (!consultation.enabled()) return unavailable("TEAM_CONSULTATION_DISABLED");
            if (consultationEligibility == null) return unavailable("CONSULTATION_POLICY_UNAVAILABLE");
            consultationEligibility.requireSession(sessionId, session.getCoordinatorParticipantId(), userId, topics.get(0).getId());
        }
        return new Qualification(true, "MODEL_CONVERSATION_AVAILABLE");
    }
    private static Qualification unavailable(String reason) { return new Qualification(false, reason); }
}
