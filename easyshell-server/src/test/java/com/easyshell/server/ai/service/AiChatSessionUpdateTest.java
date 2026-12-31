package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatSessionCreateRequest;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.dto.AiChatSessionUpdateRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiChatSessionUpdateTest {
    private AiChatService service;
    private AiChatSessionRepository sessions;
    private AiChatRuns runs;
    private LiteUserAccess users;
    private AuditLogService audit;
    private AiSessionWorkspaceService sessionWorkspaces;
    private final AiChatSession session = new AiChatSession();
    private final SessionMutationLease leases = new SessionMutationLease();

    @BeforeEach void setup() {
        service = mock(AiChatService.class, CALLS_REAL_METHODS);
        sessions = mock(AiChatSessionRepository.class);
        runs = mock(AiChatRuns.class);
        users = mock(LiteUserAccess.class);
        audit = mock(AuditLogService.class);
        sessionWorkspaces = mock(AiSessionWorkspaceService.class);
        ReflectionTestUtils.setField(service, "sessionRepository", sessions);
        ReflectionTestUtils.setField(service, "jdbc", mock(org.springframework.jdbc.core.JdbcTemplate.class));
        var business = mock(ChatBusinessProjection.class);
        when(business.read("session-1")).thenReturn(ChatBusinessProjection.View.NONE);
        ReflectionTestUtils.setField(service, "business", business);
        ReflectionTestUtils.setField(service, "sessionAccess", new AiSessionAccess(sessions, users));
        ReflectionTestUtils.setField(service, "chatRuns", runs);
        ReflectionTestUtils.setField(service, "sessionMutationLease", leases);
        ReflectionTestUtils.setField(service, "liteUsers", users);
        ReflectionTestUtils.setField(service, "auditLogService", audit);
        ReflectionTestUtils.setField(service, "sessionWorkspaces", sessionWorkspaces);
        var user = new User();
        user.setId(1L);
        user.setUsername("operator");
        when(users.requireActive(1L)).thenReturn(user);
        session.setId("session-1");
        session.setUserId(1L);
        session.setTitle("Old title");
        session.setProvider("default");
        when(sessions.findByIdForUpdate("session-1")).thenReturn(Optional.of(session));
        when(sessions.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
    }

    private AiChatSessionUpdateRequest request(String title, Boolean archived) {
        var request = new AiChatSessionUpdateRequest();
        request.setTitle(title);
        request.setArchived(archived);
        return request;
    }

    @Test void createsEmptySessionWithoutStartingARun() {
        when(sessions.save(any())).thenAnswer(call -> call.getArgument(0));
        doAnswer(call -> {
            ((AiChatSession) call.getArgument(0)).setWorkspaceClusterId(3L);
            return null;
        }).when(sessionWorkspaces).initializeRoot(any(), eq(3L), eq(1L));
        var request = new AiChatSessionCreateRequest();
        request.setTitle("  安全调查  ");
        request.setWorkspaceClusterId(3L);

        var result = service.createEmptySession(1L, request);

        assertThat(result.getId()).startsWith("chat_");
        assertThat(result.getTitle()).isEqualTo("安全调查");
        assertThat(result.getWorkspaceClusterId()).isEqualTo(3L);
        assertThat(result.getMessageCount()).isZero();
        verify(sessionWorkspaces).initializeRoot(any(), eq(3L), eq(1L));
        verifyNoInteractions(runs);
    }

    @Test void renameUpdatesTitleAndAuditsWithoutChangingContext() {
        var result = service.updateSession("session-1", request("  New title  ", null), 1L, "ip");
        assertThat(result.getTitle()).isEqualTo("New title");
        assertThat(session.getTitle()).isEqualTo("New title");
        verify(audit).logSync(eq(1L), eq("operator"), eq("AI_CHAT_SESSION_RENAME"),
                eq("ai_chat_session"), eq("session-1"), eq("title"), eq("ip"), eq("success"));
    }

    @Test void nonOwnerCannotArchiveOrRestoreASharedTranscript() {
        session.setUserId(2L);
        for (boolean archived : new boolean[]{true, false}) {
            assertThatThrownBy(() -> service.updateSession("session-1", request(null, archived), 1L, "ip"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
        }
        verifyNoInteractions(audit);
    }

    @Test void archiveAndRestoreAreUserVisibleAndAudited() throws Exception {
        var archived = service.updateSession("session-1", request(null, true), 1L, "ip");
        assertThat(archived.getArchivedAt()).isNotNull();
        verify(audit).logSync(eq(1L), eq("operator"), eq("AI_CHAT_SESSION_ARCHIVE"),
                eq("ai_chat_session"), eq("session-1"), isNull(), eq("ip"), eq("success"));

        var restored = service.updateSession("session-1", request(null, false), 1L, "ip");
        assertThat(restored.getArchivedAt()).isNull();
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(restored))
                .contains("\"archivedAt\":null");
        verify(audit).logSync(eq(1L), eq("operator"), eq("AI_CHAT_SESSION_RESTORE"),
                eq("ai_chat_session"), eq("session-1"), isNull(), eq("ip"), eq("success"));
    }

    @Test void unfinishedRunBlocksArchiveButNotRename() {
        when(runs.latest("session-1")).thenReturn(new AiChatRuns.Snapshot(
                "run-1", "session-1", "RUNNING", 1, 2, "", false, List.of(), "PERSISTENT", null,
                false, List.of(), null));
        assertThatThrownBy(() -> service.updateSession("session-1", request(null, true), 1L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(service.updateSession("session-1", request("During run", null), 1L, "ip").getTitle())
                .isEqualTo("During run");
    }

    @Test void admittedFollowUpBlocksArchiveBeforeRunRegistration() {
        try (var ignored = leases.acquire("session-1")) {
            assertThatThrownBy(() -> service.updateSession("session-1", request(null, true), 1L, "ip"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
            assertThat(session.getArchivedAt()).isNull();
            verifyNoInteractions(audit);
        }
        assertThat(service.updateSession("session-1", request(null, true), 1L, "ip").getArchivedAt()).isNotNull();
    }

    @Test void childSessionsStayUserReadOnlyAndInvalidTitlesAreRejected() {
        session.setParentSessionId("parent");
        assertThatThrownBy(() -> service.updateSession("session-1", request("Child", null), 1L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).isEqualTo("Child session is read-only");
                });
        session.setParentSessionId(null);
        assertThatThrownBy(() -> service.updateSession("session-1", request("   ", null), 1L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThatThrownBy(() -> service.updateSession("session-1", request("x".repeat(129), null), 1L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        verifyNoInteractions(audit);
    }

    @Test void missingFieldsAndUnknownSessionsAreRejected() {
        assertThatThrownBy(() -> service.updateSession("session-1", request(null, null), 1L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        when(sessions.findByIdForUpdate("missing")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.updateSession("missing", request("Title", null), 1L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
    }
}
