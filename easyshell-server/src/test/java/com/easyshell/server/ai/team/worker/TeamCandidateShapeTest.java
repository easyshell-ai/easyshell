package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpirationReason;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Termination hints depend on immutable binding shape, never a live resource qualification. */
class TeamCandidateShapeTest {
    private final EntityManager em=mock(EntityManager.class);
    @SuppressWarnings("unchecked")
    private final TypedQuery<Object[]> query=mock(TypedQuery.class,RETURNS_SELF);
    private final Clock clock=Clock.fixed(Instant.parse("2030-01-01T12:00:00Z"),ZoneOffset.UTC);

    @Test void deadlineProofDoesNotRequireLiveResourceOrParticipant() {
        when(em.createQuery(anyString(),eq(Object[].class))).thenReturn(query);
        when(query.getResultList()).thenReturn(List.<Object[]>of(new Object[]{"session","topic","root",3L,7L}));
        var proof=new DefaultTeamConsultationExpiryCandidates(em,clock,()->true).expired(1).get(0);
        assertEquals(ExpirationReason.DEADLINE_EXCEEDED,proof.reason());
        assertEquals(3L,proof.expectedRootRevision());
        assertEquals(7L,proof.expectedCancellationGeneration());
        assertNull(proof.expiredLease());
        verify(em).createQuery(argThat(sql->binding(sql,"r")
                && !sql.contains("archivedAt") && !sql.contains("Participant")
                && !sql.contains("ResourceAiAgent") && !sql.contains("User")),eq(Object[].class));
    }

    @Test void rootAdvanceRequiresMatchingChildBindingAndCancellationGeneration() {
        when(em.createQuery(anyString(),eq(Object[].class))).thenReturn(query);
        when(query.getResultList()).thenReturn(List.of());
        assertTrue(new DefaultTeamRootAdvanceCandidates(em,()->true,clock).readyRoots(1).isEmpty());
        verify(em).createQuery(argThat(sql->binding(sql,"w")
                && sql.contains("c.rootWorkItemId=w.id and c.depth=1")
                && sql.contains("c.rootCancellationGeneration=w.cancellationGeneration")
                && sql.contains("w.scopeSchemaVersion=c.scopeSchemaVersion")
                && sql.contains("w.bindingResourceAgentId=c.bindingResourceAgentId")),eq(Object[].class));
    }

    @Test void expiredChildProofRetainsExactLeaseAndRootGenerationWithoutLiveGate() {
        when(em.createQuery(anyString(),eq(Object[].class))).thenReturn(query);
        var expired=LocalDateTime.ofInstant(clock.instant().minusSeconds(1),ZoneOffset.UTC);
        when(query.getResultList()).thenReturn(List.of(),List.<Object[]>of(new Object[]{
                "session","topic","root",3L,7L,"child","run","worker",11L,13L,expired}));
        var proof=new DefaultTeamConsultationExpiryCandidates(em,clock,()->true).expired(1).get(0);
        assertEquals(ExpirationReason.LEASE_EXPIRED,proof.reason());
        assertEquals("child",proof.expiredLease().run().work().workItemId());
        assertEquals(11L,proof.expiredLease().fence());
        assertEquals(13L,proof.expiredLease().workRevision());
        assertEquals(7L,proof.expectedCancellationGeneration());
        verify(em).createQuery(argThat(sql->sql.contains("AiTeamRun run") && binding(sql,"r")
                && sql.contains("w.rootCancellationGeneration=r.cancellationGeneration")
                && sql.contains("r.scopeSchemaVersion=w.scopeSchemaVersion")
                && !sql.contains("archivedAt") && !sql.contains("Participant")),eq(Object[].class));
    }

    private static boolean binding(String sql,String work) {
        return sql.contains("s.resourceAgentId is null and "+work+".bindingResourceAgentId is null")
                && sql.contains(work+".scopeSchemaVersion=1")
                && sql.contains("s.resourceAgentId is not null and "+work+".bindingResourceAgentId=s.resourceAgentId")
                && sql.contains(work+".scopeSchemaVersion=2 and "+work+".executionPlan=:consultPlan");
    }
}
