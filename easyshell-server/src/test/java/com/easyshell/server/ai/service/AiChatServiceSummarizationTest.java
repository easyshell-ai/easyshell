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
        when(sessions.findAll()).thenReturn(List.of(
                bound,
                com.easyshell.server.ai.security.AiLegacySessionWriterTest.fenced("group"),
                com.easyshell.server.ai.security.AiLegacySessionWriterTest.fenced("schema"),
                com.easyshell.server.ai.security.AiLegacySessionWriterTest.fenced("archived"),
                session("own", 1L, 3, false), session("other", 2L, 5, false),
                session("missing-owner", null, 5, false), session("short", 1L, 2, false),
                session("no-count", 1L, null, false), session("done", 1L, 5, true)));

        assertThat(service.triggerAllSessionSummarization(1L)).isEqualTo(2);
        verify(summarizer).summarizeSession("own", 1L);
        verify(summarizer).summarizeSession("other", 2L);
        verifyNoMoreInteractions(summarizer);
        verify(sessions).findAll();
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

    @Test void singleTriggerAllowsCrossUserAttributionButRejectsBoundSession() {
        AiChatSession ordinary = session("other", 2L, 5, false);
        when(sessions.findById("other")).thenReturn(java.util.Optional.of(ordinary));
        service.triggerSessionSummarization("other", 1L);
        verify(summarizer).summarizeSession("other", 2L);
        ordinary.setResourceAgentId("resource-1");
        assertThatThrownBy(() -> service.triggerSessionSummarization("other", 1L))
                .isInstanceOf(BusinessException.class);
        verifyNoMoreInteractions(summarizer);
    }
}
