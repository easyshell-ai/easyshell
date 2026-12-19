package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.memory.SessionSummarizer;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import com.easyshell.server.ai.repository.KnowledgePages;
import java.util.Map;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MemoryControllerTest {
    @Mock private AiSessionSummaryRepository summaries;
    @Mock private KnowledgePages pages;
    @Mock private AiChatService chatService;
    @Mock private SessionSummarizer summarizer;
    @Mock private com.easyshell.server.security.LiteUserAccess users;
    private MemoryController controller;
    private final Authentication owner = auth(1L, "ROLE_USER");
    private final Authentication admin = auth(2L, "ROLE_ADMIN");

    private static Authentication auth(Long id, String role) {
        return new UsernamePasswordAuthenticationToken(id, null, List.of(new SimpleGrantedAuthority(role)));
    }

    private static AiSessionSummary summary(Long id, Long userId, String sessionId) {
        AiSessionSummary summary = new AiSessionSummary();
        summary.setId(id);
        summary.setUserId(userId);
        summary.setSessionId(sessionId);
        return summary;
    }

    private static void forbidden(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(403));
    }

    private static void unauthorized(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(401));
    }

    @BeforeEach void setUp() {
        controller = new MemoryController(summaries, chatService, pages);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"users",users);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"summarizer",summarizer);
    }

    @Test void listUsesDatabasePagingForCurrentUser() {
        AiSessionSummary first = summary(1L, 1L, "a");
        AiSessionSummary second = summary(2L, 1L, "b");
        when(pages.memories(eq(1L), any(Pageable.class), eq(Map.of()))).thenAnswer(invocation -> {
            Pageable pageable = invocation.getArgument(1);
            return new PageImpl<>(List.of(first, second), pageable, 2);
        });
        assertThat(controller.list(1, 10, owner, Map.of()).getData().getContent()).containsExactly(first, second);
        verify(pages).memories(1L, org.springframework.data.domain.PageRequest.of(1, 10), Map.of());
        verify(summaries, never()).findAll(any(Pageable.class));
    }

    @Test void detailAndDeleteRequireOwnerEvenForAdminAndMissingOwner() {
        when(summaries.findByIdAndUserId(1L, 1L)).thenReturn(Optional.of(summary(1L, 1L, "a")));
        when(summaries.findByIdAndUserId(2L, 2L)).thenReturn(Optional.empty());
        assertThat(controller.getById(1L, owner).getCode()).isEqualTo(200);
        Authentication other = auth(2L, "ROLE_USER");
        when(summaries.findByIdAndUserId(1L, 2L)).thenReturn(Optional.empty());
        assertThat(controller.getById(1L,other).getCode()).isNotEqualTo(200);
        assertThat(controller.delete(1L,other).getCode()).isNotEqualTo(200);
        assertThat(controller.getById(2L,admin).getCode()).isNotEqualTo(200);
        verify(summaries, never()).deleteById(anyLong());
    }

    @Test void deletingMemoryDoesNotResetTheSessionForAutomaticRegeneration() {
        when(summaries.findByIdAndUserId(1L, 1L)).thenReturn(Optional.of(summary(1L, 1L, "a")));
        assertThat(controller.delete(1L, owner).getCode()).isEqualTo(200);
        verify(summaries).deleteById(1L);
    }

    @Test void clearOnlyDeletesTheCurrentUsersMemories() {
        AiSessionSummary own = summary(1L, 1L, "a");
        when(summaries.findByUserId(1L)).thenReturn(List.of(own));
        assertThat(controller.clearAll(owner).getCode()).isEqualTo(200);
        verify(summaries).deleteAll(List.of(own));
    }

    @Test void missingOrUnauthenticatedIdentityIsRejectedBeforeAccess() {
        Authentication unauthenticated = new UsernamePasswordAuthenticationToken(1L, null);
        unauthorized(() -> controller.list(0, 20, null, Map.of()));
        unauthorized(() -> controller.getById(1L, unauthenticated));
        unauthorized(() -> controller.delete(1L, null));
        unauthorized(() -> controller.clearAll(null));
        verifyNoInteractions(summaries);
    }

    @Test void disabledOrMissingAccountIsForbidden() {
        doThrow(new BusinessException(403, "Active user account required"))
                .when(users).requireActive(1L);
        forbidden(() -> controller.list(0, 20, owner, Map.of()));
        verifyNoInteractions(summaries);
    }

    @Test void absentMemoryRetainsOriginalResponse() {
        when(summaries.findByIdAndUserId(99L, 1L)).thenReturn(Optional.empty());
        assertThat(controller.getById(99L, owner).getCode()).isNotEqualTo(200);
        assertThat(controller.delete(99L, owner).getCode()).isNotEqualTo(200);
    }

    @Test void triggerSummarizationUsesAuthenticatedUserAndOwnCount() {
        when(chatService.triggerAllSessionSummarization(1L)).thenReturn(2);
        when(chatService.triggerAllSessionSummarization(2L)).thenReturn(0);
        assertThat(controller.triggerSummarization(owner).getData()).isEqualTo("Triggered summarization for 2 sessions");
        assertThat(controller.triggerSummarization(admin).getData()).isEqualTo("Triggered summarization for 0 sessions");
        verify(chatService).triggerAllSessionSummarization(1L);
        verify(chatService).triggerAllSessionSummarization(2L);
    }

    @Test void triggerSummarizationRejectsInvalidIdentity() {
        unauthorized(() -> controller.triggerSummarization(null));
        unauthorized(() -> controller.triggerSummarization(new UsernamePasswordAuthenticationToken(1L, null)));
        unauthorized(() -> controller.triggerSummarization(new UsernamePasswordAuthenticationToken("1", null, List.of())));
        unauthorized(() -> controller.triggerSummarization(auth(0L, "ROLE_USER")));
        unauthorized(() -> controller.triggerSummarization(auth(-1L, "ROLE_USER")));
        verifyNoInteractions(chatService, summaries);
    }

    @Test void reindexUsesTheAuthenticatedUserAndRejectsUnacceptedJobs() {
        unauthorized(() -> controller.rebuildIndex(null));
        verifyNoInteractions(summarizer);
        when(summarizer.rebuildIndex(1L)).thenReturn(true, false);
        assertThat(controller.rebuildIndex(owner).getCode()).isEqualTo(200);
        assertThatThrownBy(() -> controller.rebuildIndex(owner))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(429));
        verify(summarizer, times(2)).rebuildIndex(1L);
        verifyNoMoreInteractions(summarizer);
    }
}
