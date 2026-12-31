package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.ArrayList;
import java.sql.ResultSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkspaceStatusServiceTest {
    private final UserRepository accounts = mock(UserRepository.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ChatTurnService turns = mock(ChatTurnService.class);
    private final WorkspaceStatusService service = new WorkspaceStatusService(new LiteUserAccess(accounts), sessions, jdbc, turns);
    private final Authentication auth = new UsernamePasswordAuthenticationToken(9L, null, List.of());

    @BeforeEach void active() {
        User user = new User();
        user.setStatus(1);
        when(accounts.findById(9L)).thenReturn(Optional.of(user));
        when(turns.latestBySession()).thenReturn(Map.of());
    }

    @Test void rejectsAnonymousAgentAndDisabledBeforeReadingAnything() {
        assertThrows(BusinessException.class, () -> service.snapshot(null));
        assertThrows(BusinessException.class, () -> service.snapshot(
                new UsernamePasswordAuthenticationToken("agent", null, List.of())));
        when(accounts.findById(9L)).thenReturn(Optional.empty());
        assertThrows(BusinessException.class, () -> service.snapshot(auth));
        verifyNoInteractions(sessions, jdbc);
    }

    @Test void projectsAllUsersAndProjectsAndAggregatesUnfinalizedFailureWithoutMessages() {
        var root = session("root", null, 1L);
        var child = session("child", "root", 2L);
        var nested = session("nested", "child", 2L);
        var other = session("other", null, 3L);
        when(sessions.findAll()).thenReturn(List.of(root, child, nested, other));
        when(jdbc.query(eq(WorkspaceStatusService.RUN_FACTS), org.mockito.ArgumentMatchers.<RowMapper<WorkspaceStatusService.RunFact>>any()))
                .thenReturn(List.of(fact("root", "COMPLETED", true), fact("child", "FAILED", false),
                        fact("nested", "STOPPING", false), fact("other", "FAILED", true)));
        var snapshot = service.snapshot(auth);
        var projected = snapshot.sessions().get(0);
        assertEquals("COMPLETED", projected.runStatus());
        assertTrue(projected.active());
        assertEquals(2, projected.activeDescendantCount());
        assertEquals("STOPPING", projected.aggregateRunStatus());
        assertFalse(snapshot.sessions().get(snapshot.sessions().size() - 1).active());
        assertEquals("FAILED", snapshot.sessions().get(snapshot.sessions().size() - 1).runStatus());
        verify(sessions).findAll();
        verify(jdbc, times(1)).query(eq(WorkspaceStatusService.RUN_FACTS), any(RowMapper.class));
        verifyNoMoreInteractions(sessions, jdbc);
    }

    @Test void missingRunIsIdleAndReadFailureIsNotAnEmptySuccessfulSnapshot() {
        when(sessions.findAll()).thenReturn(List.of(session("idle", null, null)));
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<WorkspaceStatusService.RunFact>>any())).thenReturn(List.of());
        assertEquals("IDLE", service.snapshot(auth).sessions().get(0).runStatus());
        when(sessions.findAll()).thenThrow(new IllegalStateException("unavailable"));
        assertThrows(IllegalStateException.class, () -> service.snapshot(auth));
    }

    @Test void mapsFinalizationFromFinishedWithoutReadingPresentationJson() throws Exception {
        var row = mock(ResultSet.class);
        when(row.getString("session_id")).thenReturn("session");
        when(row.getString("run_id")).thenReturn("run");
        when(row.getString("status")).thenReturn("FAILED");
        when(row.getBoolean("finished")).thenReturn(false);
        when(row.getLong("latest_sequence")).thenReturn(9L);
        when(row.getObject("created_at", java.time.LocalDateTime.class)).thenReturn(java.time.LocalDateTime.parse("2026-11-17T10:00:00"));
        var fact = WorkspaceStatusService.RUN_MAPPER.mapRow(row, 0);
        assertNotNull(fact);
        assertFalse(fact.finalized());
        assertEquals("FAILED", fact.status());
        verify(row).getString("session_id");
        verify(row).getString("run_id");
        verify(row).getString("status");
        verify(row).getBoolean("finished");
        verify(row).getBoolean("pending_ask");
        verify(row).getLong("latest_sequence");
        verify(row).getObject("created_at", java.time.LocalDateTime.class);
        verifyNoMoreInteractions(row);
    }

    @Test void sqlUsesTheRecoveryRepositoryOrderingIncludingTimestampTieBreaker() {
        assertTrue(WorkspaceStatusService.RUN_FACTS.contains(
                "ORDER BY x.finished ASC, x.created_at DESC, x.run_order DESC LIMIT 1"));
        assertFalse(WorkspaceStatusService.RUN_FACTS.contains("events_json"));
        assertFalse(WorkspaceStatusService.RUN_FACTS.contains("content"));
    }

    @Test void projectsEverySessionInADeepChainAttachedToACycleWithoutDoubleCounting() {
        var catalog = new ArrayList<AiChatSession>();
        catalog.add(session("s0", "s1", null));
        for (int i = 1; i <= 50_000; i++) catalog.add(session("s" + i, "s" + (i - 1), null));
        when(sessions.findAll()).thenReturn(catalog);
        when(jdbc.query(eq(WorkspaceStatusService.RUN_FACTS), org.mockito.ArgumentMatchers.<RowMapper<WorkspaceStatusService.RunFact>>any()))
                .thenReturn(List.of(fact("s0", "RUNNING", false), fact("s1", "STOPPING", false),
                        fact("s50000", "INTERRUPTED", false)));

        var statuses = service.snapshot(auth).sessions();
        assertEquals(50_001, statuses.size());
        for (int i = 0; i < statuses.size(); i++) {
            var status = statuses.get(i);
            assertEquals(i < 2 ? 2 : i < 50_000 ? 1 : 0, status.activeDescendantCount());
            assertEquals("INTERRUPTED", status.aggregateRunStatus());
        }
    }

    @Test void cycleDoesNotCountSelfAsAnActiveDescendantOrDuplicateActivity() {
        when(sessions.findAll()).thenReturn(List.of(session("a", "b", null), session("b", "a", null)));
        when(jdbc.query(eq(WorkspaceStatusService.RUN_FACTS), org.mockito.ArgumentMatchers.<RowMapper<WorkspaceStatusService.RunFact>>any()))
                .thenReturn(List.of(fact("a", "RUNNING", false), fact("b", "FAILED", false)));
        var snapshot = service.snapshot(auth);
        assertEquals(1, snapshot.sessions().get(0).activeDescendantCount());
        assertEquals(1, snapshot.sessions().get(snapshot.sessions().size() - 1).activeDescendantCount());
        assertTrue(snapshot.sessions().stream().allMatch(status -> "RUNNING".equals(status.aggregateRunStatus())));
    }

    @Test void turnOverridesStaleWaitingRunAndKeepsResumeAttemptInRunning() {
        var root = session("root", null, 1L);
        var child = session("child", "root", 2L);
        when(sessions.findAll()).thenReturn(List.of(root, child));
        when(jdbc.query(eq(WorkspaceStatusService.RUN_FACTS), org.mockito.ArgumentMatchers.<RowMapper<WorkspaceStatusService.RunFact>>any()))
                .thenReturn(List.of(fact("root", "WAITING_INPUT", false), fact("child", "RUNNING", false)));
        when(turns.latestBySession()).thenReturn(Map.of(
                "root", turn("root", "FAILED"),
                "child", turn("child", "RESUMING")));

        var snapshot = service.snapshot(auth);
        var rootStatus = snapshot.sessions().get(0);
        var childStatus = snapshot.sessions().get(1);

        assertEquals("FAILED", rootStatus.runStatus());
        assertTrue(rootStatus.active()); // an active descendant keeps the parent row active
        assertTrue(rootStatus.finalized());
        assertEquals("RUNNING", rootStatus.aggregateRunStatus());
        assertEquals("RUNNING", childStatus.runStatus());
        assertTrue(childStatus.active());
        assertEquals("RUNNING", childStatus.aggregateRunStatus());
    }

    @Test void waitingApprovalAndQuestionAreProjectedAsWaitingInput() {
        when(sessions.findAll()).thenReturn(List.of(session("approval", null, 1L), session("question", null, 2L)));
        when(jdbc.query(eq(WorkspaceStatusService.RUN_FACTS), org.mockito.ArgumentMatchers.<RowMapper<WorkspaceStatusService.RunFact>>any()))
                .thenReturn(List.of());
        when(turns.latestBySession()).thenReturn(Map.of(
                "approval", turn("approval", "WAITING_APPROVAL"),
                "question", turn("question", "WAITING_QUESTION")));

        var snapshot = service.snapshot(auth);
        assertEquals("WAITING_INPUT", snapshot.sessions().get(0).runStatus());
        assertEquals("WAITING_INPUT", snapshot.sessions().get(1).runStatus());
        assertTrue(snapshot.sessions().get(0).active());
        assertFalse(snapshot.sessions().get(0).finalized());
    }

    private static WorkspaceStatusService.RunFact fact(String id, String status, boolean finalized) {
        return new WorkspaceStatusService.RunFact(id, "run-" + id, status, finalized, 3,
                java.time.LocalDateTime.parse("2026-11-17T10:00:00"), false);
    }

    private static ChatTurnService.Turn turn(String sessionId, String status) {
        return new ChatTurnService.Turn("turn-" + sessionId, sessionId, 9L, status,
                "RUNNING".equals(status) ? "run-" + sessionId : null, null, null,
                null, java.time.LocalDateTime.parse("2026-11-17T10:00:00"),
                java.time.LocalDateTime.parse("2026-11-17T10:00:00"), null);
    }

    private static AiChatSession session(String id, String parent, Long project) {
        var session = new AiChatSession();
        session.setId(id);
        session.setParentSessionId(parent);
        session.setWorkspaceClusterId(project);
        session.setUserId(77L); // A different creator does not restrict Lite reads.
        return session;
    }
}
