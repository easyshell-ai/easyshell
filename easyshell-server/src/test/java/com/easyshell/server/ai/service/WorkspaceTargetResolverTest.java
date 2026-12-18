package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkspaceTargetResolverTest {
    @Test void globalExplicitEmptyIsBoundAndCannotMoveWorkspace() {
        var session = session(); session.setWorkspaceClusterId(null);
        var capture = resolver.capture(session, List.of(), 2L, "ip");
        assertThat(capture.context().scope()).isInstanceOf(AiToolContext.Hosts.class);
        assertThat(capture.hasHosts()).isFalse();
        verifyNoInteractions(resources);
        session.setWorkspaceClusterId(41L);
        assertThatThrownBy(() -> resolver.revalidate(session, capture)).isInstanceOf(BusinessException.class);
    }

    @Test void globalCrossClusterHostsFreezeIndependentProofsAndRejectGenerationChange() {
        var session = session(); session.setWorkspaceClusterId(null);
        var ids = List.of("a", "b");
        var proofs = ids.stream().map(id -> new ResourceScope("ra-" + id, ResourceType.HOST, id, 3, 2L, "ip",
                List.of(new ResourceScope.HostTarget(id, 3)))).toList();
        when(resources.resolveHosts(eq(ids), any(Authentication.class), eq("ip"))).thenReturn(proofs);
        when(resources.revalidateReadScopes(proofs)).thenReturn(proofs);
        var capture = resolver.capture(session, List.of("b", "a"), 2L, "ip");
        var selection = ((AiToolContext.Hosts) capture.context().scope()).value();
        assertThat(selection.selectedHosts()).extracting(ResourceScope.HostTarget::hostId).containsExactly("a", "b");
        when(resources.requireExactReadScopesInCurrentTransaction(proofs)).thenReturn(proofs);
        resolver.revalidateInCurrentTransaction(session, capture);
        verify(resources).requireExactReadScopesInCurrentTransaction(proofs);
        when(resources.revalidateReadScopes(proofs)).thenReturn(List.of(proofs.get(0)));
        assertThatThrownBy(() -> resolver.revalidate(session, capture)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> resolver.capture(session, List.of("a", "a"), 2L, "ip")).isInstanceOf(BusinessException.class);
    }
    private final ResourceAgentService resources = mock(ResourceAgentService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AiSessionWorkspaceService workspaces = mock(AiSessionWorkspaceService.class);
    private final WorkspaceTargetResolver resolver = new WorkspaceTargetResolver(resources, users, workspaces);

    private AiChatSession session() {
        var session = new AiChatSession(); session.setId("s"); session.setWorkspaceClusterId(41L);
        return session;
    }

    private ResourceScope ready(List<ResourceScope.HostTarget> hosts) {
        var scope = new ResourceScope("resource", ResourceType.CLUSTER, "41", 0, 2L, "ip", hosts, 7L);
        var qualification = mock(ResourceQualification.class);
        when(qualification.resourceState()).thenReturn(ResourceQualification.ResourceState.ACTIVE);
        var identity = mock(ResourceAgentResolution.class);
        when(identity.id()).thenReturn("resource");
        when(identity.qualification()).thenReturn(qualification);
        when(identity.scope()).thenReturn(Optional.of(scope));
        when(resources.resolveOrCreate(eq(ResourceType.CLUSTER), eq("41"), any(Authentication.class), eq("ip")))
                .thenReturn(identity);
        when(resources.revalidateReadScopes(List.of(scope))).thenReturn(List.of(scope));
        return scope;
    }

    @Test void missingTargetsCaptureTrustedCurrentWorkspaceSnapshot() {
        var scope = ready(List.of(new ResourceScope.HostTarget("host", 3)));
        var capture = resolver.capture(session(), null, 2L, "ip");
        assertThat(capture.hasHosts()).isTrue();
        assertThat(((AiToolContext.Resource) capture.context().scope()).value()).isSameAs(scope);
        assertThat(capture.context().sessionId()).isEqualTo("s");
        var authentication = org.mockito.ArgumentCaptor.forClass(Authentication.class);
        verify(resources).resolveOrCreate(eq(ResourceType.CLUSTER), eq("41"), authentication.capture(), eq("ip"));
        assertThat(authentication.getValue().getPrincipal()).isEqualTo(2L);
        verify(resources).revalidateReadScopes(List.of(scope));
    }

    @Test void emptyWorkspaceRetainsEmptyResourceCapabilityAndNeverBecomesGlobal() {
        ready(List.of());
        var capture = resolver.capture(session(), null, 2L, "ip");
        assertThat(capture.hasHosts()).isFalse();
        assertThat(capture.context().scope()).isInstanceOf(AiToolContext.Resource.class);
    }

    @Test void globalSessionDoesNotAcquireImplicitWorkspace() {
        var session = session(); session.setWorkspaceClusterId(null);
        assertThat(resolver.capture(session, null, 2L, "ip")).isNull();
        verifyNoInteractions(resources, workspaces);
    }

    @Test void explicitCrossClusterEmptyAndDuplicateTargetsCannotExpandScope() {
        ready(List.of(new ResourceScope.HostTarget("host", 3)));
        for (var targets : List.of(List.of("other"), List.of("host", "host"))) {
            assertThatThrownBy(() -> resolver.capture(session(), targets, 2L, "ip"))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test void subsetRetainsProofAndLimitsEffectiveTargets() {
        ready(List.of(new ResourceScope.HostTarget("a", 3), new ResourceScope.HostTarget("b", 4)));
        var capture = resolver.capture(session(), List.of("a"), 2L, "ip");
        var selected = (AiToolContext.Selected) capture.context().scope();
        assertThat(selected.value().parentProof().hosts()).hasSize(2);
        assertThat(selected.value().selectedHosts()).extracting(ResourceScope.HostTarget::hostId).containsExactly("a");
        assertThat(resolver.capture(session(), List.of(), 2L, "ip").hasHosts()).isFalse();
        assertThat(resolver.capture(session(), List.of("b", "a"), 2L, "ip").hasHosts()).isTrue();
    }

    @Test void memberAdditionOrGenerationChangeCannotReplaceFrozenCapture() {
        var scope = ready(List.of(new ResourceScope.HostTarget("host", 3)));
        var capture = resolver.capture(session(), null, 2L, "ip");
        var changed = new ResourceScope("resource", ResourceType.CLUSTER, "41", 0, 2L, "ip",
                List.of(new ResourceScope.HostTarget("host", 4)), 8L);
        when(resources.revalidateReadScopes(List.of(scope))).thenReturn(List.of(changed));
        assertThatThrownBy(() -> resolver.revalidate(session(), capture)).hasMessageContaining("scope changed");
        assertThat(((AiToolContext.Resource) capture.context().scope()).value()).isEqualTo(scope);
    }

    @Test void unavailableResourceNeverFallsBackToGlobal() {
        ready(List.of());
        when(resources.resolveOrCreate(any(), anyString(), any(), any()))
                .thenThrow(new BusinessException(409, "Cluster unavailable"));
        assertThatThrownBy(() -> resolver.capture(session(), null, 2L, "ip"))
                .hasMessageContaining("Cluster unavailable");
    }

    @Test void selectionCaptureAcceptsTwoOfThreeWithoutLosingParentProof() {
        var proof = ready(List.of(new ResourceScope.HostTarget("a", 1),
                new ResourceScope.HostTarget("b", 2), new ResourceScope.HostTarget("c", 3)));
        var capture = resolver.capture(session(), List.of("a", "b"), 2L, "ip");
        var selection = ((AiToolContext.Selected) capture.context().scope()).value();
        assertThat(selection.parentProof()).isSameAs(proof);
        assertThat(selection.selectedHosts()).extracting(ResourceScope.HostTarget::hostId)
                .containsExactly("a", "b");
        assertThat(capture.hasHosts()).isTrue();
        resolver.revalidate(session(), capture);
        verify(resources, times(2)).revalidateReadScopes(List.of(proof));
        assertThatThrownBy(() -> selection.narrow(List.of("c"))).hasMessageContaining("cannot expand");
    }

    @Test void selectedCaptureRevalidatesWholeParentAndRejectsCrossClusterTarget() {
        var proof = ready(List.of(new ResourceScope.HostTarget("a", 1), new ResourceScope.HostTarget("b", 2)));
        var capture = resolver.capture(session(), List.of("a"), 2L, "ip");
        when(resources.revalidateReadScopes(List.of(proof))).thenReturn(List.of(new ResourceScope("resource", ResourceType.CLUSTER,
                "41", 0, 2L, "ip", List.of(new ResourceScope.HostTarget("a", 1)), 8L)));
        assertThatThrownBy(() -> resolver.revalidate(session(), capture)).hasMessageContaining("parent scope changed");
        assertThatThrownBy(() -> resolver.capture(session(), List.of("outside"), 2L, "ip"))
                .hasMessageContaining("outside workspace");
    }
}
