package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.service.TeamDigests;
import com.easyshell.server.ai.team.service.TeamFailure;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import java.time.LocalDateTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TeamExecutionQueriesTest {
    private final EntityManager em = mock(EntityManager.class);
    private final UserRepository users = mock(UserRepository.class);
    private final TeamDigests digests = mock(TeamDigests.class);
    private final TeamExecutionQueries queries = new TeamExecutionQueries(em, new LiteUserAccess(users), digests,
            new ObjectMapper().findAndRegisterModules());
    private final UsernamePasswordAuthenticationToken b = new UsernamePasswordAuthenticationToken(2L, null, List.of());

    private void fixture() {
        var user = new User(); user.setId(2L); user.setStatus(1); when(users.findById(2L)).thenReturn(Optional.of(user));
        var s = new AiChatSession(); s.setId("s"); s.setUserId(1L); s.setArchivedAt(LocalDateTime.now());
        when(em.find(AiChatSession.class, "s")).thenReturn(s);
        var t = new AiTeamTopic(); t.setSessionId("s"); when(em.find(AiTeamTopic.class, "t")).thenReturn(t);
        var w = new AiTeamWorkItem(); w.setId("w"); w.setSessionId("s"); w.setTopicId("t"); w.setRevision(9007199254740993L);
        w.setScopeSnapshotJson("secret scope"); when(em.find(AiTeamWorkItem.class, "w")).thenReturn(w);
    }

    @Test void validBReadsArchivedAWorkWithoutLiveQualificationOrScopeLeak() throws Exception {
        fixture(); var view = queries.work("s", "w", b);
        assertEquals("9007199254740993", view.revision());
        assertFalse(new ObjectMapper().writeValueAsString(view).contains("secret scope"));
    }

    @Test void workViewDistinguishesRootFromExpertChild() {
        fixture();
        var work = em.find(AiTeamWorkItem.class, "w");
        work.setRootWorkItemId("w");
        @SuppressWarnings("unchecked") TypedQuery<String> usage = mock(TypedQuery.class);
        when(em.createQuery(anyString(), eq(String.class))).thenReturn(usage);
        when(usage.setParameter(anyString(), any())).thenReturn(usage);
        when(usage.getResultList()).thenReturn(List.of());
        assertTrue(queries.work("s", "w", b).root());
        work.setRootWorkItemId("root");
        work.setParentWorkItemId("root");
        assertFalse(queries.work("s", "w", b).root());
        assertThrows(TeamFailure.class, () -> queries.cancellationTarget("s", "w", b));
    }

    @Test void overReservationIsBatchedAndScopedToRootSessionTopicAndReportedModelUsage() {
        fixture();
        @SuppressWarnings("unchecked") TypedQuery<AiTeamWorkItem> page = mock(TypedQuery.class);
        @SuppressWarnings("unchecked") TypedQuery<String> usage = mock(TypedQuery.class);
        when(em.createQuery(anyString(), eq(AiTeamWorkItem.class))).thenReturn(page);
        when(em.createQuery(anyString(), eq(String.class))).thenReturn(usage);
        when(page.setParameter(anyString(), any())).thenReturn(page);
        when(page.setMaxResults(anyInt())).thenReturn(page);
        when(usage.setParameter(anyString(), any())).thenReturn(usage);
        var root = new AiTeamWorkItem(); root.setId("root"); root.setRootWorkItemId("root");
        var child = new AiTeamWorkItem(); child.setId("child"); child.setRootWorkItemId("root"); child.setParentWorkItemId("root");
        var other = new AiTeamWorkItem(); other.setId("other"); other.setRootWorkItemId("other");
        when(page.getResultList()).thenReturn(List.of(root, child, other));
        when(usage.getResultList()).thenReturn(List.of("root"));
        var result = queries.works("s", "t", 10, null, b);
        assertTrue(result.items().get(0).usageOverReservation());
        assertFalse(result.items().get(1).usageOverReservation());
        assertFalse(result.items().get(2).usageOverReservation());
        var jpql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(em).createQuery(jpql.capture(), eq(String.class));
        assertTrue(jpql.getValue().contains("child.sessionId=root.sessionId"));
        assertTrue(jpql.getValue().contains("child.topicId=root.topicId"));
        assertTrue(jpql.getValue().contains("c.topicId=child.topicId"));
        assertTrue(jpql.getValue().contains("c.settledTokens>c.reservedTokens"));
        verify(usage).setParameter("roots", List.of("root", "other"));
        verify(usage).setParameter("s", "s");
        verify(usage).setParameter("kind", TeamTypes.CallKind.MODEL);
        verify(usage).setParameter("usage", TeamTypes.UsageStatus.REPORTED);
    }

    @Test void anonymousDisabledAndAgentCredentialCannotRead() {
        fixture();
        assertThrows(RuntimeException.class, () -> queries.work("s", "w", null));
        assertThrows(RuntimeException.class, () -> queries.work("s", "w", new UsernamePasswordAuthenticationToken("agent", null, List.of())));
        var disabled = new User(); disabled.setId(2L); disabled.setStatus(0); when(users.findById(2L)).thenReturn(Optional.of(disabled));
        assertThrows(RuntimeException.class, () -> queries.work("s", "w", b));
    }

    @Test void wrongSessionAndNestedRunRelationsFailClosed() {
        fixture();
        var other = new AiTeamWorkItem(); other.setSessionId("other"); when(em.find(AiTeamWorkItem.class, "bad")).thenReturn(other);
        assertThrows(RuntimeException.class, () -> queries.work("s", "bad", b));
        var r = new AiTeamRun(); r.setSessionId("s"); r.setWorkItemId("different"); when(em.find(AiTeamRun.class, "r")).thenReturn(r);
        assertThrows(RuntimeException.class, () -> queries.run("s", "w", "r", b));
    }

    @Test void paginationIsBoundedAndCursorCannotMoveToAnotherSessionOrTopic() {
        fixture();
        @SuppressWarnings("unchecked") TypedQuery<AiTeamWorkItem> q = mock(TypedQuery.class);
        when(em.createQuery(anyString(), eq(AiTeamWorkItem.class))).thenReturn(q);
        when(q.setParameter(anyString(), any())).thenReturn(q); when(q.setMaxResults(anyInt())).thenReturn(q);
        var first = new AiTeamWorkItem(); first.setId("w1"); first.setCreatedAt(LocalDateTime.now().minusSeconds(2));
        var second = new AiTeamWorkItem(); second.setId("w2"); second.setCreatedAt(LocalDateTime.now().minusSeconds(1));
        when(q.getResultList()).thenReturn(List.of(first, second));
        when(digests.request(eq("EXECUTION_CURSOR"), anyString(), anyString(), eq(1))).thenAnswer(i -> "signature-" + i.getArgument(1));
        var page = queries.works("s", "t", 1, null, b);
        assertEquals(1, page.items().size()); assertTrue(page.hasMore()); verify(q).setMaxResults(2);
        assertThrows(RuntimeException.class, () -> queries.works("s", null, 1, page.nextCursor(), b));
        assertThrows(RuntimeException.class, () -> queries.works("s", "t", 101, null, b));
        assertThrows(RuntimeException.class, () -> queries.works("s", "t", 1, page.nextCursor() + "tampered", b));
        when(digests.request(eq("EXECUTION_CURSOR"), eq("s"), anyString(), eq(1)))
                .thenThrow(new com.easyshell.server.ai.team.service.TeamFailure(503, "IDEMPOTENCY_UNAVAILABLE"));
        var unavailable = assertThrows(com.easyshell.server.ai.team.service.TeamFailure.class,
                () -> queries.works("s", "t", 1, page.nextCursor(), b));
        assertEquals(503, unavailable.getCode());
        assertEquals("IDEMPOTENCY_UNAVAILABLE", unavailable.getMessage());
    }
}
