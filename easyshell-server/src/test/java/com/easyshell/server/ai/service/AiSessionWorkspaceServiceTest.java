package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiSessionWorkspaceServiceTest {
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private final UserRepository accounts = mock(UserRepository.class);
    private final AiSessionWorkspaceService service = new AiSessionWorkspaceService(
            sessions, clusters, new LiteUserAccess(accounts));

    private void active(Long id) {
        var user = new User();
        user.setId(id);
        user.setStatus(1);
        when(accounts.findById(id)).thenReturn(Optional.of(user));
    }

    @Test void anyActiveAccountCanCreateClusterWorkspaceWithoutResourceAuthority() {
        active(2L);
        when(clusters.existsById(41L)).thenReturn(true);
        var session = new AiChatSession();
        session.setUserId(1L);
        service.initializeRoot(session, 41L, 2L);
        assertThat(session.getWorkspaceClusterId()).isEqualTo(41L);
        assertThat(session.getResourceAgentId()).isNull();
        verifyNoInteractions(sessions);
    }

    @Test void globalCreationDoesNotRequireACluster() {
        active(2L);
        var session = new AiChatSession();
        service.initializeRoot(session, null, 2L);
        assertThat(session.getWorkspaceClusterId()).isNull();
        verifyNoInteractions(clusters);
    }

    @Test void invalidOrMissingClusterIsRejected() {
        active(2L);
        assertThatThrownBy(() -> service.initializeRoot(new AiChatSession(), -1L, 2L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("Invalid workspaceClusterId");
        assertThatThrownBy(() -> service.initializeRoot(new AiChatSession(), 99L, 2L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("not found");
    }

    @Test void anonymousMissingAndDisabledAccountsCannotUseWorkspaceOperations() {
        var disabled = new User();
        disabled.setStatus(0);
        when(accounts.findById(3L)).thenReturn(Optional.of(disabled));
        for (Long id : new Long[]{null, 3L, 99L}) {
            assertThatThrownBy(() -> service.initializeRoot(new AiChatSession(), 41L, id))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.listWorkspace(null, id)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.requireCompatible(new AiChatSession(), null, id))
                    .isInstanceOf(BusinessException.class);
        }
        verifyNoInteractions(sessions, clusters);
    }

    @Test void deletedClusterHistoryIsVisibleAcrossUsersAndRetainsWorkspace() {
        active(2L);
        var session = new AiChatSession();
        session.setUserId(1L);
        session.setWorkspaceClusterId(41L);
        when(sessions.findByWorkspaceClusterIdOrderByUpdatedAtDesc(41L)).thenReturn(List.of(session));
        assertThat(service.listWorkspace(41L, 2L)).containsExactly(session);
        service.requireCompatible(session, 41L, 2L);
        service.requireCompatible(session, null, 2L);
        assertThat(session.getWorkspaceClusterId()).isEqualTo(41L);
        verifyNoInteractions(clusters);
    }

    @Test void globalHistoryUsesNullQueryAndExistingSessionsCannotBeMoved() {
        active(2L);
        var global = new AiChatSession();
        global.setId("global");
        when(sessions.existsById("global")).thenReturn(true);
        when(sessions.findByWorkspaceClusterIdOrderByUpdatedAtDesc(null)).thenReturn(List.of(global));
        assertThat(service.listWorkspace(null, 2L)).containsExactly(global);
        assertThatThrownBy(() -> service.requireCompatible(global, 41L, 2L))
                .hasMessageContaining("cannot be changed");
        assertThatThrownBy(() -> service.initializeRoot(global, 41L, 2L))
                .hasMessageContaining("cannot be changed");
        assertThat(global.getWorkspaceClusterId()).isNull();
        verifyNoInteractions(clusters);
    }

    @Test void descendantsInheritExactHistoricalWorkspaceIncludingGlobal() {
        for (Long workspace : new Long[]{null, 41L}) {
            var parent = new AiChatSession();
            parent.setId("parent");
            parent.setWorkspaceClusterId(workspace);
            var child = new AiChatSession();
            child.setId("child");
            child.setParentSessionId("parent");
            service.inheritFromParent(child, parent);
            var grandchild = new AiChatSession();
            grandchild.setParentSessionId("child");
            service.inheritFromParent(grandchild, child);
            assertThat(child.getWorkspaceClusterId()).isEqualTo(workspace);
            assertThat(grandchild.getWorkspaceClusterId()).isEqualTo(workspace);
            assertThat(child.getResourceAgentId()).isNull();
        }
        verifyNoInteractions(clusters, accounts);
    }

    @Test void childCannotChooseDifferentWorkspaceOrUseRootInitialization() {
        active(2L);
        var parent = new AiChatSession();
        parent.setId("parent");
        parent.setWorkspaceClusterId(41L);
        var child = new AiChatSession();
        child.setParentSessionId("other");
        assertThatThrownBy(() -> service.inheritFromParent(child, parent)).hasMessageContaining("parent");
        child.setParentSessionId("parent");
        child.setWorkspaceClusterId(42L);
        assertThatThrownBy(() -> service.inheritFromParent(child, parent)).hasMessageContaining("cannot be changed");
        assertThatThrownBy(() -> service.initializeRoot(child, 42L, 2L)).hasMessageContaining("inherited");
        verifyNoInteractions(clusters);
    }

    @Test void workspaceRequestCoexistsWithAgentAttachmentsAndExplicitTargets() {
        var request = new AiChatRequest();
        request.setWorkspaceClusterId(41L);
        request.setAgentKey("expert");
        request.setAttachmentIds(List.of("attachment"));
        request.setTargetAgentIds(List.of("host"));
        assertThat(request.getWorkspaceClusterId()).isEqualTo(41L);
        assertThat(request.getAgentKey()).isEqualTo("expert");
        assertThat(request.getAttachmentIds()).containsExactly("attachment");
        assertThat(request.getTargetAgentIds()).containsExactly("host");
    }
}
