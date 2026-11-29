package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiSessionChatAdmissionTest {
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final UserRepository accounts = mock(UserRepository.class);
    private final ResourceAgentService resources = mock(ResourceAgentService.class);
    private final AiSessionAccess access = new AiSessionAccess(sessions, new LiteUserAccess(accounts), resources);

    @BeforeEach void activeUsers() {
        for (long id : List.of(1L, 2L)) {
            User user = new User(); user.setId(id); user.setStatus(1);
            when(accounts.findById(id)).thenReturn(Optional.of(user));
        }
    }

    private AiChatSession stored(String binding) {
        AiChatSession session = new AiChatSession();
        session.setId("s"); session.setUserId(1L); session.setResourceAgentId(binding);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        return session;
    }

    private ResourceScope scope(Long actor, String ip, List<ResourceScope.HostTarget> hosts) {
        return new ResourceScope("ra", ResourceType.CLUSTER, "7", 0, actor, ip, hosts, 1L);
    }

    private void resolution(boolean ready, ResourceQualification.ResourceState state, Optional<ResourceScope> scope) {
        when(resources.readForUserId("ra", 2L, "ip")).thenReturn(new ResourceAgentResolution("ra",
                ResourceType.CLUSTER, "7", 0, "cluster", "resource-cluster",
                new ResourceQualification(true, state, ready, false,
                        ResourceQualification.Reason.P1_SCOPE_NOT_ENABLED), scope));
    }

    private ChatAdmission.BoundChat admitted(ResourceScope scope) {
        stored("ra");
        resolution(true, ResourceQualification.ResourceState.ACTIVE, Optional.of(scope));
        return (ChatAdmission.BoundChat) access.requireChatContext("s", null, null, 2L, "ip");
    }

    @Test void globalRemainsExplicitAndDoesNotResolveResourceOrOverrideTargets() {
        assertThat(access.requireChatContext(null, null, List.of("h"), 2L, "ip"))
                .isEqualTo(new ChatAdmission.GlobalChat(null));
        AiChatSession session = stored(null);
        var admission = access.requireChatContext("s", null, List.of("h"), 2L, "ip");
        assertThat(admission).isEqualTo(new ChatAdmission.GlobalChat(session));
        assertThat(access.revalidateChatContext(admission, 2L, "ip")).isEqualTo(admission);
        verifyNoInteractions(resources);
    }

    @Test void childAdmissionIsRejectedForGlobalAndBoundSessionsBeforeResourceLookup() {
        for (String binding : new String[] {null, "ra"}) {
            var child = stored(binding);
            child.setParentSessionId("parent");
            assertThat(access.requireReadable("s", 2L)).isSameAs(child);
            assertThatThrownBy(() -> access.requireChatContext("s", binding, null, 2L, "ip"))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        }
        verifyNoInteractions(resources);
    }

    @Test void subscriptionReloadRejectsNewParentForBothAdmissionTypes() {
        stored(null);
        var global = access.requireChatContext("s", null, null, 2L, "ip");
        stored(null).setParentSessionId("parent");
        assertThatThrownBy(() -> access.revalidateChatContext(global, 2L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        var bound = admitted(scope(2L, "ip", List.of()));
        clearInvocations(resources);
        stored("ra").setParentSessionId("parent");
        assertThatThrownBy(() -> access.revalidateChatContext(bound, 2L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        verifyNoInteractions(resources);
    }

    @Test void dbBindingWithoutRequestBindingRoutesOnlyWithMatchingActualActorAndEmptyClusterScope() {
        var frozen = scope(2L, "ip", List.of());
        var admission = admitted(frozen);
        assertThat(admission.session().getUserId()).isEqualTo(1L);
        assertThat(admission.context()).isEqualTo(new AiToolContext(2L, "ip", "s", new AiToolContext.Resource(frozen)));
        assertThat(access.requireChatContext("s", "ra", null, 2L, "ip")).isInstanceOf(ChatAdmission.BoundChat.class);
        verify(resources, times(2)).readForUserId("ra", 2L, "ip");
        assertThatThrownBy(() -> access.requireRunnable("s", 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireBackgroundRunnable("s")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChat("s", null, 2L)).isInstanceOf(BusinessException.class);
    }

    @Test void noNewBindingMismatchMalformedBindingAndAnyBoundTargetsFailBeforeDomain() {
        assertThatThrownBy(() -> access.requireChatContext(null, "ra", null, 2L, "ip")).isInstanceOf(BusinessException.class);
        for (String binding : List.of("", " ", "x".repeat(65))) {
            assertThatThrownBy(() -> access.requireChatContext("s", binding, null, 2L, "ip"))
                    .isInstanceOf(BusinessException.class);
        }
        stored(null);
        assertThatThrownBy(() -> access.requireChatContext("s", "ra", null, 2L, "ip")).isInstanceOf(BusinessException.class);
        stored("ra");
        assertThatThrownBy(() -> access.requireChatContext("s", "other", null, 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChatContext("s", null, List.of("h"), 2L, "ip"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChatContext("s", null, List.of(), 2L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(400));
        verifyNoInteractions(resources);
        verify(sessions, never()).save(any());
    }

    @Test void p1FalseArchivedMissingScopeAndDomainFailureStayClosed() {
        stored("ra");
        var frozen = scope(2L, "ip", List.of());
        resolution(false, ResourceQualification.ResourceState.ACTIVE, Optional.of(frozen));
        assertThatThrownBy(() -> access.requireChatContext("s", null, null, 2L, "ip")).isInstanceOf(BusinessException.class);
        resolution(true, ResourceQualification.ResourceState.ARCHIVED, Optional.of(frozen));
        assertThatThrownBy(() -> access.requireChatContext("s", null, null, 2L, "ip")).isInstanceOf(BusinessException.class);
        resolution(true, ResourceQualification.ResourceState.ACTIVE, Optional.empty());
        assertThatThrownBy(() -> access.requireChatContext("s", null, null, 2L, "ip")).isInstanceOf(BusinessException.class);
        when(resources.readForUserId("ra", 2L, "ip")).thenThrow(new BusinessException(409, "Unavailable"));
        assertThatThrownBy(() -> access.requireChatContext("s", null, null, 2L, "ip")).isInstanceOf(BusinessException.class);
    }

    @Test void resolutionCannotSupplyAnotherActorAddressOrResourceIdentity() {
        stored("ra");
        for (ResourceScope invalid : List.of(scope(1L, "ip", List.of()), scope(2L, "other", List.of()),
                new ResourceScope("other", ResourceType.CLUSTER, "7", 0, 2L, "ip", List.of(), 1L),
                new ResourceScope("ra", ResourceType.CLUSTER, "8", 0, 2L, "ip", List.of(), 1L))) {
            resolution(true, ResourceQualification.ResourceState.ACTIVE, Optional.of(invalid));
            assertThatThrownBy(() -> access.requireChatContext("s", null, null, 2L, "ip"))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test void subscriptionChecksQualificationThenRevalidatesFrozenScopeWithoutAdoptingNewHosts() {
        var frozen = scope(2L, "ip", List.of(new ResourceScope.HostTarget("h", 1)));
        var admission = admitted(frozen);
        clearInvocations(resources);
        when(resources.revalidateReadScope(frozen)).thenReturn(frozen);
        assertThat(access.revalidateChatContext(admission, 2L, "ip")).isEqualTo(admission);
        for (ResourceScope changed : List.of(scope(2L, "ip", List.of()),
                scope(2L, "ip", List.of(new ResourceScope.HostTarget("h", 2))),
                scope(2L, "ip", List.of(new ResourceScope.HostTarget("h", 1), new ResourceScope.HostTarget("new", 1))))) {
            when(resources.revalidateReadScope(frozen)).thenReturn(changed);
            assertThatThrownBy(() -> access.revalidateChatContext(admission, 2L, "ip"))
                    .isInstanceOf(BusinessException.class);
        }
        when(resources.revalidateReadScope(frozen)).thenReturn(null);
        assertThatThrownBy(() -> access.revalidateChatContext(admission, 2L, "ip")).isInstanceOf(BusinessException.class);
        when(resources.revalidateReadScope(frozen)).thenThrow(new BusinessException(409, "Stale"));
        assertThatThrownBy(() -> access.revalidateChatContext(admission, 2L, "ip")).isInstanceOf(BusinessException.class);
        verify(resources, atLeastOnce()).readForUserId("ra", 2L, "ip");
    }

    @Test void subscriptionRejectsChangedBindingMissingSessionActorAndDisabledAccount() {
        var admission = admitted(scope(2L, "ip", List.of()));
        clearInvocations(resources);
        assertThatThrownBy(() -> access.revalidateChatContext(admission, 1L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.revalidateChatContext(admission, 2L, "other")).isInstanceOf(BusinessException.class);
        stored("other");
        assertThatThrownBy(() -> access.revalidateChatContext(admission, 2L, "ip")).isInstanceOf(BusinessException.class);
        when(sessions.findById("s")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> access.revalidateChatContext(admission, 2L, "ip")).isInstanceOf(BusinessException.class);
        when(accounts.findById(2L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> access.revalidateChatContext(admission, 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChatContext("s", null, null, 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChatContext(null, null, null, null, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(resources);
    }

    @Test void disabledStoredAccountIsRejectedBeforeSessionOrDomainLookup() {
        User disabled = new User(); disabled.setId(2L); disabled.setStatus(0);
        when(accounts.findById(2L)).thenReturn(Optional.of(disabled));
        assertThatThrownBy(() -> access.requireChatContext("s", null, null, 2L, "ip"))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(sessions, resources);
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE,false,P1_SCOPE_NOT_ENABLED", "ACTIVE,false,TEMPLATE_UNAVAILABLE",
            "ARCHIVED,false,RESOURCE_ARCHIVED"})
    void subscriptionRequiresCurrentConversationQualificationBeforeFrozenScopeRevalidation(
            ResourceQualification.ResourceState state, boolean ready, ResourceQualification.Reason reason) {
        var frozen = scope(2L, "ip", List.of());
        var admission = admitted(frozen);
        clearInvocations(resources);
        when(resources.readForUserId("ra", 2L, "ip")).thenReturn(new ResourceAgentResolution("ra",
                ResourceType.CLUSTER, "7", 0, "cluster", "resource-cluster",
                new ResourceQualification(true, state, ready, false, reason), Optional.of(frozen)));
        assertThatThrownBy(() -> access.revalidateChatContext(admission, 2L, "ip"))
                .isInstanceOf(BusinessException.class);
        verify(resources).readForUserId("ra", 2L, "ip");
        verify(resources, never()).revalidateReadScope(any());
    }

    @Test void contextTypesCannotConvertResourceScopeToGlobalOrUseAnotherSession() {
        AiChatSession bound = stored("ra");
        assertThatThrownBy(() -> new ChatAdmission.GlobalChat(bound)).isInstanceOf(IllegalArgumentException.class);
        var context = new AiToolContext(2L, "ip", "other-session",
                new AiToolContext.Resource(scope(2L, "ip", List.of())));
        assertThatThrownBy(() -> new ChatAdmission.BoundChat(bound, context)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AiToolContext(1L, "ip", "s",
                new AiToolContext.Resource(scope(2L, "ip", List.of())))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void globalSubscriptionCannotBecomeBoundAndMissingSessionsFailClosed() {
        stored(null);
        var global = access.requireChatContext("s", null, null, 2L, "ip");
        stored("ra");
        assertThatThrownBy(() -> access.revalidateChatContext(global, 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChatContext("missing", null, null, 2L, "ip"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.revalidateChatContext(null, 2L, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(resources);
    }
}
