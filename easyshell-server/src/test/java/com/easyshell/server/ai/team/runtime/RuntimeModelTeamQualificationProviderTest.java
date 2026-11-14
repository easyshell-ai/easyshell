package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.AiTeamTopic;
import com.easyshell.server.ai.team.service.TeamFailure;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.time.LocalDateTime;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RuntimeModelTeamQualificationProviderTest {
    @Test @SuppressWarnings("unchecked") void boundQualificationRemainsReadOnlyAndUsesOnlyCentralHint() {
        var em = mock(EntityManager.class); var policy = mock(TeamRuntimePolicy.class);
        var manager = mock(PlatformTransactionManager.class);
        when(policy.enabled()).thenReturn(true);
        when(manager.getTransaction(any())).thenAnswer(invocation -> {
            var definition = invocation.getArgument(0, org.springframework.transaction.TransactionDefinition.class);
            assertTrue(definition.isReadOnly());
            return new SimpleTransactionStatus();
        });
        var session = new AiChatSession(); session.setId("s"); session.setResourceAgentId("binding");
        session.setCoordinatorParticipantId("coordinator"); session.setTeamEnabledAt(LocalDateTime.now()); session.setTeamSchemaVersion(1);
        session.setRuntimeMode(com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode.CONSULTATION_V1);
        when(em.find(AiChatSession.class, "s")).thenReturn(session);
        TypedQuery<AiTeamTopic> query = mock(TypedQuery.class);
        when(em.createQuery(anyString(), eq(AiTeamTopic.class))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query); when(query.setMaxResults(1)).thenReturn(query);
        var topic = new AiTeamTopic(); topic.setId("t"); when(query.getResultList()).thenReturn(List.of(topic));
        var resources = mock(com.easyshell.server.ai.team.runtime.facts.BoundFactsPorts.Resources.class);
        var verifier = mock(com.easyshell.server.ai.team.execution.ResourceScopeVerifier.class);
        var consultation = new ConsultationRuntimePolicy(() -> true, true);
        var bound = new BoundReadFactsPolicy(true, consultation, resources, verifier,
                new com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec(new com.fasterxml.jackson.databind.ObjectMapper()));
        var eligibility = mock(RuntimeConsultationExecutionPolicy.class);
        var provider = new RuntimeModelTeamQualificationProvider(em, policy, manager, consultation, eligibility, bound);
        assertTrue(provider.qualify("s", 7).conversationAvailable());
        verify(eligibility).requireSession("s", "coordinator", 7, "t");
        verifyNoInteractions(resources, verifier);
    }
    @Test void disabledReturnsBeforeAnyDatabaseTransaction() {
        var em = mock(EntityManager.class); var policy = mock(TeamRuntimePolicy.class);
        var manager = mock(PlatformTransactionManager.class);
        var result = new RuntimeModelTeamQualificationProvider(em, policy, manager).qualify("session", 7);
        assertFalse(result.conversationAvailable()); assertEquals("TEAM_EXECUTION_DISABLED", result.reason());
        verifyNoInteractions(em, manager);
    }
    @Test @SuppressWarnings("unchecked") void availableRequiresCentralQualificationAndFixedErrorsNeverLeak() {
        var em = mock(EntityManager.class); var policy = mock(TeamRuntimePolicy.class);
        var manager = mock(PlatformTransactionManager.class);
        when(policy.enabled()).thenReturn(true); when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var session = new AiChatSession(); session.setId("session"); session.setCoordinatorParticipantId("speaker");
        session.setTeamEnabledAt(LocalDateTime.now()); session.setTeamSchemaVersion(1);
        when(em.find(AiChatSession.class, "session")).thenReturn(session);
        TypedQuery<AiTeamTopic> query = mock(TypedQuery.class);
        when(em.createQuery(anyString(), eq(AiTeamTopic.class))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query); when(query.setMaxResults(1)).thenReturn(query);
        var topic = new AiTeamTopic(); when(query.getResultList()).thenReturn(List.of(topic));
        var provider = new RuntimeModelTeamQualificationProvider(em, policy, manager);
        assertTrue(provider.qualify("session", 7).conversationAvailable());
        verify(policy).requireCoordinator(session, topic, 7);
        when(policy.requireCoordinator(session, topic, 7)).thenThrow(new TeamFailure(409, "TOKEN_COUNTER_UNAVAILABLE"));
        assertEquals("TOKEN_COUNTER_UNAVAILABLE", provider.qualify("session", 7).reason());
        doThrow(new IllegalStateException("SECRET_SQL_SENTINEL")).when(policy).requireCoordinator(session, topic, 7);
        var failure = provider.qualify("session", 7);
        assertFalse(failure.conversationAvailable()); assertEquals("MODEL_QUALIFICATION_UNAVAILABLE", failure.reason());
    }
}
