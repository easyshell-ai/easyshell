package com.easyshell.server.ai.team.worker;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DefaultTeamRootAdvanceCandidatesTest {
    @Test void scansOneBoundedPageAndWrapsAfterShortOrEmptyPage() {
        var em = mock(EntityManager.class);
        @SuppressWarnings("unchecked") var query = (TypedQuery<Object[]>) mock(TypedQuery.class, RETURNS_SELF);
        when(em.createQuery(anyString(), eq(Object[].class))).thenReturn(query);
        when(query.getResultList()).thenReturn(List.of(row("a"), row("b")),
                List.<Object[]>of(row("c")), List.of(row("a"), row("b")), List.of(),
                List.<Object[]>of(row("a")));
        var candidates = new DefaultTeamRootAdvanceCandidates(em, () -> true);
        assertEquals(List.of("a", "b"), ids(candidates.readyRoots(2)));
        assertEquals(List.of("c"), ids(candidates.readyRoots(2)));
        assertEquals(List.of("a", "b"), ids(candidates.readyRoots(2)));
        assertTrue(candidates.readyRoots(2).isEmpty());
        assertEquals(List.of("a"), ids(candidates.readyRoots(2)));
        verify(query, times(5)).setMaxResults(2);
        verify(query, times(2)).setParameter("cursorId", "b");
        verify(query, times(2)).setParameter("cursorUpdatedAt", LocalDateTime.of(2026, 1, 1, 0, 0));
        verify(em, times(5)).createQuery(anyString(), eq(Object[].class));
        verify(em, times(2)).createQuery(argThat(s -> s.contains("w.updatedAt > :cursorUpdatedAt")
                && s.contains("w.id > :cursorId")), eq(Object[].class));
    }

    @Test void disabledAndInvalidLimitsNeverQuery() {
        var em = mock(EntityManager.class);
        var candidates = new DefaultTeamRootAdvanceCandidates(em, () -> false);
        assertTrue(candidates.readyRoots(1).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> candidates.readyRoots(0));
        assertThrows(IllegalArgumentException.class, () -> candidates.readyRoots(101));
        verifyNoInteractions(em);
    }

    private static Object[] row(String id) {
        return new Object[]{"session", "topic", id, 0L, 0L, "decision", LocalDateTime.of(2026, 1, 1, 0, 0)};
    }

    private static List<String> ids(List<com.easyshell.server.ai.team.execution.TeamConsultationContract.AdvanceRoot> rows) {
        return rows.stream().map(row -> row.root().workItemId()).toList();
    }
}
