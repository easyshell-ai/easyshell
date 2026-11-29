package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiSessionAccessTest {
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AiSessionAccess access = new AiSessionAccess(sessions, users);

    private AiChatSession stored(String binding) {
        AiChatSession session = new AiChatSession();
        session.setId("s");
        session.setUserId(1L);
        session.setResourceAgentId(binding);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        return session;
    }

    @Test void childHistoryRemainsSharedButUserWritesAreDeniedWithoutChangingTrustedEligibility() {
        AiChatSession child = stored(null);
        child.setParentSessionId("parent");
        assertThat(access.requireReadable("s", 2L)).isSameAs(child);
        assertThatThrownBy(() -> access.requireChat("s", null, 2L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> access.requireRunnable("s", 2L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        assertThat(access.requireBackgroundRunnable("s")).isSameAs(child);
        assertThat(AiSessionAccess.isLegacyWritable(child)).isTrue();
        verify(sessions, never()).save(any());
    }

    @Test void cancellationChecksRealAccountAndStoredChildWithoutRequiringCurrentExecutionEligibility() {
        var accounts = mock(com.easyshell.server.repository.UserRepository.class);
        var policy = new AiSessionAccess(sessions, new LiteUserAccess(accounts));
        var child = stored("retired-resource"); child.setParentSessionId("parent");
        child.setArchivedAt(java.time.LocalDateTime.now());
        var actor = new com.easyshell.server.model.entity.User(); actor.setId(2L); actor.setStatus(1);
        when(accounts.findById(2L)).thenReturn(Optional.of(actor));
        assertThat(policy.requireCancellation("s", 2L)).isSameAs(child);
        assertThatThrownBy(() -> policy.requireRunnable("s", 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> policy.requireCancellation("missing", 2L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
        actor.setStatus(0);
        clearInvocations(sessions);
        assertThatThrownBy(() -> policy.requireCancellation("s", 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> policy.requireCancellation("s", 3L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> policy.requireCancellation("s", null)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(sessions);
    }

    @Test void omittedBindingStillLoadsDatabaseAndDeniesAllRunning() {
        AiChatSession bound = stored("resource-1");
        assertThat(access.requireReadable("s", 2L)).isSameAs(bound);
        assertThatThrownBy(() -> access.requireChat("s", null, 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChat("s", "resource-1", 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireRunnable("s", 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireBackgroundRunnable("s")).isInstanceOf(BusinessException.class);
    }

    @Test void existingUnboundSessionCannotBeReboundAndBoundCannotBeReplaced() {
        AiChatSession ordinary = stored(null);
        assertThat(access.requireChat("s", null, 2L)).isSameAs(ordinary);
        assertThatThrownBy(() -> access.requireChat("s", "resource-2", 2L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        ordinary.setResourceAgentId("resource-1");
        assertThatThrownBy(() -> access.requireChat("s", "resource-2", 2L)).isInstanceOf(BusinessException.class);
        assertThat(ordinary.getResourceAgentId()).isEqualTo("resource-1");
        verify(sessions, never()).save(any());
    }

    @Test void invalidAccountFailsBeforeDatabaseRead() {
        doThrow(new BusinessException(401, "Inactive")).when(users).requireActive(2L);
        assertThatThrownBy(() -> access.requireReadable("s", 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChat("s", null, 2L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(sessions);
    }

    @Test void missingSessionAndNewBoundConversationFailClosed() {
        assertThatThrownBy(() -> access.requireBackgroundRunnable("missing")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChat(null, "resource-1", 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChat(null, " ", 2L)).isInstanceOf(BusinessException.class);
        assertThat(access.requireChat(null, null, 2L)).isNull();
        verify(sessions, never()).save(any());
    }

    @Test void bindingCannotBeClearedOrReplacedInEntity() {
        AiChatSession bound = stored("resource-1");
        bound.setResourceAgentId("resource-1");
        assertThatThrownBy(() -> bound.setResourceAgentId(null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> bound.setResourceAgentId("resource-2")).isInstanceOf(IllegalStateException.class);
    }

    @Test void realAccountPolicyAllowsOtherActiveUserAndRejectsDisabledOrAbsentAccount() {
        var accounts = mock(com.easyshell.server.repository.UserRepository.class);
        var policy = new AiSessionAccess(sessions, new LiteUserAccess(accounts));
        AiChatSession bound = stored("resource-1");
        var active = new com.easyshell.server.model.entity.User();
        active.setId(2L);
        active.setStatus(1);
        when(accounts.findById(2L)).thenReturn(Optional.of(active));
        assertThat(policy.requireReadable("s", 2L)).isSameAs(bound);
        active.setStatus(0);
        assertThatThrownBy(() -> policy.requireReadable("s", 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> policy.requireReadable("s", 3L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> policy.requireReadable("s", null)).isInstanceOf(BusinessException.class);
    }
}
