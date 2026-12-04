package com.easyshell.server.ai.service;

import com.easyshell.server.ai.memory.SessionSummarizer;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AiChatServiceSummarizationTest {
    @Mock private AiChatSessionRepository sessions;
    @Mock private SessionSummarizer summarizer;
    @Mock private com.easyshell.server.security.LiteUserAccess liteUsers;
    @Mock private AiChatRuns chatRuns;
    @Mock private com.easyshell.server.ai.context.SessionMutationLease sessionMutationLease;
    @InjectMocks private AiChatService service;
    @org.junit.jupiter.api.BeforeEach void injectLiveIdentityPolicy() {
        org.springframework.test.util.ReflectionTestUtils.setField(service,"liteUsers",liteUsers);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"sessionAccess",
                new com.easyshell.server.ai.security.AiSessionAccess(sessions, liteUsers));
    }

    private static AiChatSession session(String id, Long userId, Integer count, boolean summarized) {
        AiChatSession session = new AiChatSession();
        session.setId(id);
        session.setUserId(userId);
        session.setMessageCount(count);
        session.setSummaryGenerated(summarized);
        return session;
    }

    @Test void queuesAndCountsOnlyEligibleOwnedSessions() {
        AiChatSession bound = session("bound", 1L, 5, false);
        bound.setResourceAgentId("resource-1");
        AiChatSession archived = session("archived", 1L, 5, false);
        archived.setArchivedAt(java.time.LocalDateTime.now());
        when(sessions.findSummarizationCandidatesAfter(eq(""),
                org.mockito.ArgumentMatchers.any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(List.of(
                        bound,
                        archived,
                        session("own", 1L, 3, false), session("other", 2L, 5, false),
                        session("missing-owner", null, 5, false), session("short", 1L, 2, false),
                        session("no-count", 1L, null, false), session("done", 1L, 5, true)));

        assertThat(service.triggerAllSessionSummarization(1L)).isEqualTo(1);
        verify(summarizer).summarizeSession("own", 1L);
        verifyNoMoreInteractions(summarizer);
        verify(sessions, never()).findAll();
        verify(sessions, times(2)).findSummarizationCandidatesAfter(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(org.springframework.data.domain.Pageable.class));
    }

    @Test void manualTriggerPagesCandidatesByKeysetCursor() {
        var firstPage = List.of(session("a", 1L, 3, false), session("b", 1L, 3, false));
        var secondPage = List.of(session("c", 1L, 3, false));
        when(sessions.findSummarizationCandidatesAfter(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(firstPage, secondPage, List.of());

        assertThat(service.triggerAllSessionSummarization(1L)).isEqualTo(3);

        var cursors = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(sessions, times(3)).findSummarizationCandidatesAfter(cursors.capture(),
                org.mockito.ArgumentMatchers.any(org.springframework.data.domain.Pageable.class));
        assertThat(cursors.getAllValues()).containsExactly("", "b", "c");
        verify(summarizer).summarizeSession("a", 1L);
        verify(summarizer).summarizeSession("b", 1L);
        verify(summarizer).summarizeSession("c", 1L);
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
        var child = session("child", 1L, 5, false); child.setParentSessionId("parent");
        var archived = session("archived", 1L, 5, false); archived.setArchivedAt(java.time.LocalDateTime.now());
        var bound = session("bound", 1L, 5, false); bound.setResourceAgentId("resource");
        when(sessions.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(
                child, archived, bound, session("current", 1L, 5, false),
                session("leased", 1L, 5, false), session("unknown", 1L, 5, false),
                session("failed", 1L, 5, false), session("stopping", 1L, 5, false),
                session("latest-complete", 1L, 5, false), session("older-complete", 1L, 5, false)));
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
        verifyNoMoreInteractions(summarizer);
        verify(chatRuns, never()).latest("older-complete");
    }
}
