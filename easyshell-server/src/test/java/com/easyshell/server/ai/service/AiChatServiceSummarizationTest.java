package com.easyshell.server.ai.service;

import com.easyshell.server.ai.memory.SessionSummarizer;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AiChatServiceSummarizationTest {
    @Mock private AiChatSessionRepository sessions;
    @Mock private SessionSummarizer summarizer;
    @Mock private AgenticConfigService config;
    @Mock private com.easyshell.server.security.LiteUserAccess liteUsers;
    @Mock private AiChatRuns chatRuns;
    @Mock private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Mock private com.easyshell.server.ai.context.SessionMutationLease sessionMutationLease;
    @InjectMocks private AiChatService service;
    @org.junit.jupiter.api.BeforeEach void injectLiveIdentityPolicy() {
        org.springframework.test.util.ReflectionTestUtils.setField(service,"liteUsers",liteUsers);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"sessionAccess",
                new com.easyshell.server.ai.security.AiSessionAccess(sessions, liteUsers));
    }

    private void enableMemory() {
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(3);
    }

    private static AiChatSession session(String id, Long userId, Integer count, boolean summarized) {
        AiChatSession session = new AiChatSession();
        session.setId(id);
        session.setUserId(userId);
        session.setMessageCount(count);
        session.setSummaryGenerated(summarized);
        return session;
    }

    @Test void aGenerationTranscriptIsNeverQueuedForMemory() {
        enableMemory();
        var root = session("generation", 1L, 5, false);
        when(sessions.findById(root.getId())).thenReturn(Optional.of(root));
        when(summarizer.needsSummary(root)).thenReturn(true);
        when(jdbc.queryForList(anyString(), eq(String.class), eq(root.getId()))).thenReturn(List.of(root.getId()));
        service.triggerSessionSummarization(root.getId(), 1L);
        verify(summarizer, never()).summarizeSession(anyString(), anyLong());
    }

    @Test void queuesAndCountsOnlyEligibleOwnedSessions() {
        enableMemory();
        AiChatSession bound = session("bound", 1L, 5, false);
        bound.setResourceAgentId("resource-1");
        AiChatSession archived = session("archived", 1L, 5, false);
        archived.setArchivedAt(java.time.LocalDateTime.now());
        var child = session("child", 1L, 5, false);
        child.setParentSessionId("parent");
        var own = session("own", 1L, 3, false);
        var done = session("done", 1L, 5, true);
        var candidates = List.of(bound, archived, child, own, session("other", 2L, 5, false),
                session("missing-owner", null, 5, false), session("short", 1L, 2, false),
                session("no-count", 1L, null, false), done);
        var ids = candidates.stream().map(AiChatSession::getId).sorted().toList();
        when(sessions.findExperienceCandidatesAfter(eq(1L), eq(3), anyString(), any()))
                .thenReturn(ids, List.of());
        when(sessions.findAllById(ids)).thenReturn(candidates);
        when(summarizer.needsSummary(any())).thenAnswer(call -> call.getArgument(0) == own);

        assertThat(service.triggerAllSessionSummarization(1L)).isEqualTo(1);
        verify(summarizer).summarizeSession("own", 1L);
        verify(summarizer).needsSummary(own);
        verify(summarizer).needsSummary(done);
        verify(summarizer).changedAfter(1L, "", 200);
        verifyNoMoreInteractions(summarizer);
        verify(sessions, never()).findAll();
    }

    @Test void bulkTriggerPagesBothOwnerStreamsWithIndependentCursorsAndDeduplicates() {
        enableMemory();
        var firstPage = List.of(session("a", 1L, 3, false), session("b", 1L, 3, false));
        var page = PageRequest.of(0, 200);
        when(sessions.findExperienceCandidatesAfter(eq(1L), eq(3), anyString(), eq(page)))
                .thenReturn(List.of("a", "b"), List.of("c"), List.of());
        when(summarizer.changedAfter(eq(1L), anyString(), eq(200)))
                .thenReturn(List.of("b", "d"), List.of("e"), List.of());
        when(sessions.findAllById(List.of("a", "b"))).thenReturn(firstPage);
        when(sessions.findAllById(List.of("c"))).thenReturn(List.of(session("c", 1L, 3, false)));
        when(sessions.findAllById(List.of("d"))).thenReturn(List.of(session("d", 1L, 5, true)));
        when(sessions.findAllById(List.of("e"))).thenReturn(List.of(session("e", 2L, 5, true)));
        when(summarizer.needsSummary(any())).thenReturn(true);
        assertThat(service.triggerAllSessionSummarization(1L)).isEqualTo(4);

        var cursors = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(sessions, times(3)).findExperienceCandidatesAfter(eq(1L), eq(3), cursors.capture(), eq(page));
        assertThat(cursors.getAllValues()).containsExactly("", "b", "c");
        var refresh = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(summarizer, times(3)).changedAfter(eq(1L), refresh.capture(), eq(200));
        assertThat(refresh.getAllValues()).containsExactly("", "d", "e");
        verify(summarizer).summarizeSession("a", 1L);
        verify(summarizer).summarizeSession("b", 1L);
        verify(summarizer).summarizeSession("c", 1L);
        verify(summarizer).summarizeSession("d", 1L);
        verify(summarizer, never()).summarizeSession(eq("e"), anyLong());
    }

    @Test void rejectsInvalidUserBeforeQuerying() {
        for (Long userId : new Long[]{null, 0L, -1L}) {
            doThrow(new BusinessException(401,"Active account required")).when(liteUsers).requireActive(userId);
            assertThatThrownBy(() -> service.triggerAllSessionSummarization(userId))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getCode()).isEqualTo(401));
        }
        verifyNoInteractions(sessions, summarizer);
    }

    @Test void singleTriggerRejectsCrossUserAndBoundSessions() {
        AiChatSession ordinary = session("other", 2L, 5, false);
        when(sessions.findById("other")).thenReturn(java.util.Optional.of(ordinary));
        assertThatThrownBy(() -> service.triggerSessionSummarization("other", 1L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        ordinary.setUserId(1L);
        ordinary.setResourceAgentId("resource-1");
        assertThatThrownBy(() -> service.triggerSessionSummarization("other", 1L))
                .isInstanceOf(BusinessException.class);
        verifyNoMoreInteractions(summarizer);
    }

    @Test void automaticSummarySelectsOnlyMostRecentCompletedEligibleRoot() {
        enableMemory();
        var child = session("child", 1L, 5, false); child.setParentSessionId("parent");
        var archived = session("archived", 1L, 5, false); archived.setArchivedAt(java.time.LocalDateTime.now());
        var bound = session("bound", 1L, 5, false); bound.setResourceAgentId("resource");
        when(sessions.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(
                child, archived, bound, session("current", 1L, 5, false), session("other", 2L, 5, true),
                session("leased", 1L, 5, false), session("unknown", 1L, 5, false),
                session("failed", 1L, 5, false), session("stopping", 1L, 5, false),
                session("latest-complete", 1L, 5, true), session("older-complete", 1L, 5, false)));
        when(summarizer.needsSummary(any())).thenReturn(true);
        when(sessionMutationLease.isHeld(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(call -> "leased".equals(call.getArgument(0)));
        var completed = new AiChatRuns.Snapshot("c", "latest-complete", "COMPLETED",
                1, 0, "", false, List.of(), "PERSISTENT");
        var failed = new AiChatRuns.Snapshot("f", "failed", "FAILED",
                1, 0, "", false, List.of(), "PERSISTENT", null, true, List.of(), "failure");
        var stopping = new AiChatRuns.Snapshot("s", "stopping", "STOPPING",
                1, 0, "", false, List.of(), "PERSISTENT");
        // One strict stub covers the candidate scan, including absent/unknown runs.
        // Separate exact-argument stubs make Mockito treat earlier candidates as mismatches.
        when(chatRuns.latest(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> switch (
                call.getArgument(0, String.class)) {
            case "failed" -> failed;
            case "stopping" -> stopping;
            case "latest-complete" -> completed;
            default -> null;
        });
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "triggerPreviousSessionSummarization", 1L, "current");
        verify(summarizer).summarizeSession("latest-complete", 1L);
        verify(summarizer, times(1)).summarizeSession(anyString(), anyLong());
        verify(summarizer, never()).needsSummary(argThat(s -> !Long.valueOf(1L).equals(s.getUserId())));
        verify(chatRuns, never()).latest("older-complete");
    }

    @Test void manualRefreshRechecksChangesAndIgnoresLiveWaitAndFailedRuns() {
        enableMemory();
        var source = session("changed", 1L, 6, true);
        when(sessions.findById("changed")).thenReturn(Optional.of(source));
        when(summarizer.needsSummary(source)).thenReturn(false, true);
        var failed = new AiChatRuns.Snapshot("failed", "changed", "FAILED",
                1, 0, "", false, List.of(), "PERSISTENT", null, true, List.of(), "failure");
        var completed = new AiChatRuns.Snapshot("ok", "changed", "COMPLETED",
                1, 0, "", false, List.of(), "PERSISTENT");
        when(chatRuns.latest("changed")).thenReturn(failed, completed);
        var continuations = mock(AiChatContinuationService.class);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        when(continuations.findActiveBySession("changed")).thenReturn(mock(AiChatContinuationService.Row.class), null);
        for (int i = 0; i < 3; i++) service.triggerSessionSummarization("changed", 1L);
        verify(summarizer, never()).summarizeSession(anyString(), anyLong());
        service.triggerSessionSummarization("changed", 1L);
        verify(summarizer).summarizeSession("changed", 1L);
        verify(sessions, never()).save(any());
    }

    @Test void failedSubmissionDoesNotMarkOrConsumeTheCandidate() {
        enableMemory();
        var source = session("retry", 1L, 6, false);
        when(sessions.findById("retry")).thenReturn(Optional.of(source));
        when(summarizer.needsSummary(source)).thenReturn(true);
        doThrow(new org.springframework.core.task.TaskRejectedException("busy")).doNothing()
                .when(summarizer).summarizeSession("retry", 1L);
        assertThatThrownBy(() -> service.triggerSessionSummarization("retry", 1L))
                .isInstanceOf(org.springframework.core.task.TaskRejectedException.class);
        assertThat(source.getSummaryGenerated()).isFalse();
        service.triggerSessionSummarization("retry", 1L);
        verify(summarizer, times(2)).summarizeSession("retry", 1L);
        verify(sessions, never()).save(any());
    }
}
