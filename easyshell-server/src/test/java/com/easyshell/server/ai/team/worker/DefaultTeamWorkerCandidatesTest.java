package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.AiTeamTopic;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DefaultTeamWorkerCandidatesTest {
    private final EntityManager em = mock(EntityManager.class);
    @SuppressWarnings("unchecked")
    private final TypedQuery<Object[]> query = mock(TypedQuery.class, RETURNS_SELF);
    private final DefaultTeamWorkerCandidates.Qualification policy =
            mock(DefaultTeamWorkerCandidates.Qualification.class);
    private final AiChatSession session = new AiChatSession();
    private final AiTeamTopic topic = new AiTeamTopic();
    private final DefaultTeamWorkerCandidates candidates = new DefaultTeamWorkerCandidates(em,
            Clock.fixed(Instant.parse("2026-11-14T00:00:00Z"), ZoneOffset.UTC), policy);

    @Test void invalidFirstCandidateDoesNotBlockEligibleSecondForSingleSlot() {
        ready(List.<Object[]>of(row("invalid", 1), row("valid", 2), row("unused", 3)));
        when(policy.eligible(session, topic, 2)).thenReturn(true);
        assertEquals(List.of(new TeamWorkerCandidates.Queued(new WorkRef("session", "topic", "valid"), 0)),
                candidates.queued(1));
        verify(query).setMaxResults(100);
        verify(policy, never()).eligible(session, topic, 3);
        verify(em, times(1)).createQuery(anyString(), eq(Object[].class));
    }

    @Test void evenOverReturningQueryCannotExceedScanWindow() {
        ready(IntStream.rangeClosed(1, 101).mapToObj(i -> row("work-" + i, i)).toList());
        when(policy.eligible(session, topic, 101)).thenReturn(true);
        assertTrue(candidates.queued(1).isEmpty());
        verify(policy, times(100)).eligible(eq(session), eq(topic), anyLong());
        verify(policy, never()).eligible(session, topic, 101);
        verify(em, times(1)).createQuery(anyString(), eq(Object[].class));
    }

    @Test void databaseQueryFiltersBasicActorAndCoordinatorQualificationBeforeWindow() {
        ready(List.of());
        candidates.queued(1);
        verify(em).createQuery(argThat(sql -> sql.contains("u.status = 1")
                && sql.contains("p.id = t.coordinatorParticipantId")
                && sql.contains("p.templateRef is not null")
                && sql.contains("i.state = :activeIdentity")
                && sql.contains("order by w.createdAt asc, w.id asc")), eq(Object[].class));
    }

    @Test void disabledDoesNotQueryAndLimitsAreValidated() {
        assertTrue(candidates.queued(1).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> candidates.queued(101));
        verifyNoInteractions(em);
    }

    @Test void consultationPolicyInvalidHeadDoesNotHideLaterValidWorkInsideWindow() {
        var first=row("invalid-consult",1);
        var second=row("valid-consult",2);
        var invalid=new com.easyshell.server.ai.team.entity.AiTeamWorkItem();
        var valid=new com.easyshell.server.ai.team.entity.AiTeamWorkItem();
        first[7]=com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.ONE_ROUND_TWO_EXPERTS;
        second[7]=com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.ONE_ROUND_TWO_EXPERTS;
        first[8]=invalid; second[8]=valid;
        ready(List.of(first,second));
        when(policy.eligible(eq(session),eq(topic),anyLong())).thenReturn(true);
        when(policy.consultationEligible(session,topic,valid,2)).thenReturn(true);
        var selected=candidates.queued(1);
        assertEquals("valid-consult",selected.get(0).work().workItemId());
        assertTrue(selected.get(0).consultation());
        verify(query).setMaxResults(100);
        verify(policy, never()).eligible(eq(session),eq(topic),anyLong());
    }

    @Test void unavailableQualificationHeadDoesNotBlockLaterEligibleSession() {
        ready(List.<Object[]>of(row("unavailable",1),row("valid",2)));
        when(policy.eligible(session,topic,1)).thenThrow(new IllegalStateException("unavailable"));
        when(policy.eligible(session,topic,2)).thenReturn(true);
        assertEquals("valid",candidates.queued(1).get(0).work().workItemId());
        verify(query).setMaxResults(100);
    }

    @Test void advancesFromLastExaminedRowAndWrapsAfterEnd() {
        var first = IntStream.rangeClosed(1, 100).mapToObj(i -> row(String.format("%03d", i), i)).toList();
        when(policy.enabled()).thenReturn(true);
        when(em.createQuery(anyString(), eq(Object[].class))).thenReturn(query);
        when(query.getResultList()).thenReturn(first, List.<Object[]>of(row("101", 101), row("102", 102)), List.of());
        when(policy.eligible(session, topic, 102)).thenReturn(true);
        assertTrue(candidates.queued(1).isEmpty());
        assertEquals("102", candidates.queued(1).get(0).work().workItemId());
        verify(query).setParameter("cursorId", "100");
        verify(query).setParameter("cursorCreatedAt", LocalDateTime.of(2026, 1, 1, 0, 0));
        assertTrue(candidates.queued(1).isEmpty());
        verify(em, times(2)).createQuery(argThat(sql -> !sql.contains(":cursorId")), eq(Object[].class));
    }

    @Test void candidateRemainsAvailableAfterLostClaim() {
        ready(List.<Object[]>of(row("only", 1)));
        when(policy.eligible(session, topic, 1)).thenReturn(true);
        assertEquals("only", candidates.queued(1).get(0).work().workItemId());
        assertEquals("only", candidates.queued(1).get(0).work().workItemId());
    }

    private void ready(List<Object[]> rows) {
        when(policy.enabled()).thenReturn(true);
        when(em.createQuery(anyString(), eq(Object[].class))).thenReturn(query);
        when(query.getResultList()).thenReturn(rows);
    }

    private Object[] row(String id, long actor) {
        return new Object[]{"session", "topic", id, 0L, session, topic, actor,
                com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.SINGLE_MODEL,
                new com.easyshell.server.ai.team.entity.AiTeamWorkItem(), LocalDateTime.of(2026, 1, 1, 0, 0)};
    }
}
