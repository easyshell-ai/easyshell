package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ResourceSessionServiceTest {
    private final ResourceAgentService resources = mock(ResourceAgentService.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final UserRepository accounts = mock(UserRepository.class);
    private final LiteUserAccess users = new LiteUserAccess(accounts);
    private final ResourceSessionService service = new ResourceSessionService(resources, sessions, users,
            new AiSessionAccess(sessions, users));
    private final Authentication auth = new UsernamePasswordAuthenticationToken(2L, null,
            List.of(new SimpleGrantedAuthority("ROLE_USER")));

    @BeforeEach void setUp() {
        User user = new User(); user.setId(2L); user.setStatus(1);
        when(accounts.findById(2L)).thenReturn(Optional.of(user));
    }

    private ResourceAgentResolution identity(ResourceQualification.ResourceState state, boolean scope) {
        return new ResourceAgentResolution("ra", ResourceType.CLUSTER, "7", 0, "cluster", "resource-cluster",
                new ResourceQualification(true, state, false, false, ResourceQualification.Reason.TEMPLATE_UNAVAILABLE),
                scope ? Optional.of(new ResourceScope("ra", ResourceType.CLUSTER, "7", 0, 2L, "ip", List.of(), 1L))
                        : Optional.empty());
    }

    private void current(ResourceAgentResolution identity) {
        doAnswer(call -> call.<java.util.function.Function<ResourceAgentResolution, Object>>getArgument(3)
                .apply(identity)).when(resources).withCurrentResource(eq("ra"), eq(auth), eq("ip"), any());
    }

    @Test void emptyClusterAndMissingTemplateCanCreateEmptyBoundTopic() {
        current(identity(ResourceQualification.ResourceState.ACTIVE, true));
        when(sessions.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        var result = service.create("ra", "Topic", auth, "ip");
        assertThat(result.session().getResourceAgentId()).isEqualTo("ra");
        assertThat(result.session().getMessageCount()).isZero();
        assertThat(result.resourceAgent().qualification().conversationAvailable()).isFalse();
        assertThat(result.resourceAgent().qualification().executionAvailable()).isFalse();
        verify(sessions).saveAndFlush(argThat(session -> session.getUserId().equals(2L)
                && session.getResourceAgentId().equals("ra") && session.getTitle().equals("Topic")));
        verify(resources, never()).read(anyString(), any(), any());
    }

    @Test void archivedAndUnavailableCannotCreateRows() {
        for (var state : ResourceQualification.ResourceState.values()) {
            current(identity(state, false));
            assertThatThrownBy(() -> service.create("ra", "Topic", auth, "ip")).isInstanceOf(BusinessException.class);
        }
        verify(sessions, never()).save(any());
        verify(sessions, never()).saveAndFlush(any());
    }

    @Test void callbackBoundaryRefusalNeverPersistsAndFlushFailurePropagates() {
        when(resources.withCurrentResource(eq("ra"), eq(auth), eq("ip"), any()))
                .thenThrow(new BusinessException(409, "Current resource unavailable"));
        assertThatThrownBy(() -> service.create("ra", "Topic", auth, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(sessions);
        current(identity(ResourceQualification.ResourceState.ACTIVE, true));
        var failure = new org.springframework.dao.DataIntegrityViolationException("synthetic persistence failure");
        when(sessions.saveAndFlush(any())).thenThrow(failure);
        assertThatThrownBy(() -> service.create("ra", "Topic", auth, "ip")).isSameAs(failure);
        verify(resources, never()).read(anyString(), any(), any());
    }

    @Test void historyListsAndLoadsOtherUsersArchivedBinding() {
        AiChatSession session = new AiChatSession();
        session.setId("s"); session.setUserId(1L); session.setResourceAgentId("ra");
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        when(sessions.findByResourceAgentIdOrderByUpdatedAtDesc("ra")).thenReturn(List.of(session));
        when(resources.read("ra", auth, "ip")).thenReturn(identity(ResourceQualification.ResourceState.ARCHIVED, false));
        assertThat(service.list("ra", auth, "ip")).singleElement()
                .satisfies(view -> assertThat(view.getId()).isEqualTo("s"));
        var detail = service.detail("s", auth, "ip");
        assertThat(detail.session().getResourceAgentId()).isEqualTo("ra");
        assertThat(detail.resourceAgent().qualification().resourceState()).isEqualTo(ResourceQualification.ResourceState.ARCHIVED);
    }

    @Test void ordinaryHistoryNeedsNoResourceIdentity() {
        AiChatSession session = new AiChatSession(); session.setId("s"); session.setUserId(1L);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        assertThat(service.detail("s", auth, "ip").resourceAgent()).isNull();
        verifyNoInteractions(resources);
    }

    @Test void singleChatListExcludesGroupsAndBothTeamMarkersButKeepsArchivedOtherUserHistory() {
        AiChatSession direct = new AiChatSession(); direct.setId("direct"); direct.setUserId(1L);
        direct.setResourceAgentId("ra"); direct.setArchivedAt(java.time.LocalDateTime.now());
        AiChatSession group = new AiChatSession(); group.setId("group"); group.setResourceAgentId("ra");
        group.setMode(com.easyshell.server.ai.team.entity.TeamTypes.SessionMode.GROUP);
        AiChatSession schema = new AiChatSession(); schema.setId("schema"); schema.setResourceAgentId("ra");
        schema.setTeamSchemaVersion(1);
        AiChatSession enabled = new AiChatSession(); enabled.setId("enabled"); enabled.setResourceAgentId("ra");
        enabled.setTeamEnabledAt(java.time.LocalDateTime.now());
        when(sessions.findByResourceAgentIdOrderByUpdatedAtDesc("ra")).thenReturn(List.of(group, direct, schema, enabled));
        when(resources.read("ra", auth, "ip")).thenReturn(identity(ResourceQualification.ResourceState.ARCHIVED, false));
        assertThat(service.list("ra", auth, "ip")).extracting(view -> view.getId()).containsExactly("direct");
        // Listing is a presentation boundary; explicit historical reads retain Lite cross-user access.
        for (AiChatSession session : List.of(group, direct, schema, enabled)) {
            session.setUserId(1L);
            when(sessions.findById(session.getId())).thenReturn(Optional.of(session));
            assertThat(service.detail(session.getId(), auth, "ip").session().getId()).isEqualTo(session.getId());
        }
    }

    @Test void invalidInputsAndDisabledAccountsCannotPersist() {
        assertThatThrownBy(() -> service.create("ra", " ", auth, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.create(" ", "Topic", auth, "ip")).isInstanceOf(BusinessException.class);
        when(accounts.findById(2L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.create("ra", "Topic", auth, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.list("ra", auth, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.detail("s", auth, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(resources, sessions);
    }
}
