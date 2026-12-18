package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.model.entity.Agent;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostSelectionTest {
    private ResourceScope proof(String id, long generation) {
        return new ResourceScope("ra-" + id, ResourceType.HOST, id, generation, 2L, "ip",
                List.of(new ResourceScope.HostTarget(id, generation)));
    }
    private AiToolContext context(ResourceScope... proofs) {
        return new AiToolContext(2L, "ip", "s", new AiToolContext.Hosts(new HostSelection(List.of(proofs))));
    }

    @Test void immutableSortedProofsCannotBeReducedToSingleProofOrExpandedByDelegation() {
        var selection = new HostSelection(List.of(proof("b", 4), proof("a", 3)));
        assertThat(selection.selectedHosts()).extracting(ResourceScope.HostTarget::hostId).containsExactly("a", "b");
        assertThat(selection.narrow(null)).isSameAs(selection);
        assertThat(selection.narrow(List.of("a")).proofs()).containsExactly(proof("a", 3));
        assertThat(selection.narrow(List.of()).proofs()).isEmpty();
        assertThatThrownBy(() -> selection.narrow(List.of("outside"))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> ResourceScopes.parentProof(context(proof("a", 3)).scope())).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> selection.proofs().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new HostSelection(List.of(proof("a", 3), proof("a", 4))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AiToolContext(3L, "ip", "s", new AiToolContext.Hosts(selection)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void anyProofChangeRejectsBeforeQueryAndAfterQueryBeforeOutput() {
        var users = mock(LiteUserAccess.class);
        var revalidator = mock(ScopeRevalidator.class);
        var access = new ScopedToolAccess(users, revalidator);
        var a = proof("a", 3); var b = proof("b", 4); var ctx = context(b, a);
        var expected = List.of(a, b);
        var changed = List.of(a, proof("b", 5));
        when(revalidator.revalidateReadScopes(expected)).thenReturn(changed).thenReturn(expected).thenReturn(changed);
        var query = mock(java.util.function.Supplier.class);
        assertThatThrownBy(() -> access.readBound(ctx, query)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(query);
        verify(revalidator).revalidateReadScopes(expected);
        clearInvocations(revalidator);
        when(query.get()).thenReturn("must not escape");
        assertThatThrownBy(() -> access.readBound(ctx, query)).isInstanceOf(BusinessException.class);
        var order = inOrder(revalidator, query);
        order.verify(revalidator).revalidateReadScopes(expected);
        order.verify(query).get();
        order.verify(revalidator).revalidateReadScopes(expected);
        verifyNoMoreInteractions(revalidator, query);
    }

    @Test void inventoryAggregatesOnlySelectedHostsAndClusterReadsFailBeforeRepository() {
        var users = mock(LiteUserAccess.class);
        var access = new ScopedToolAccess(users, expected -> expected);
        var hosts = mock(AgentRepository.class); var tags = mock(AgentTagRepository.class);
        var clusters = mock(ClusterRepository.class);
        var reader = new ScopedResourceReader(access, hosts, tags, clusters);
        var rows = List.of("b", "a").stream().map(id -> {
            var host = new Agent(); host.setId(id); host.setStatus(1);
            return host;
        }).toList();
        when(hosts.findAllById(List.of("a", "b"))).thenReturn(rows);
        var ctx = context(proof("b", 4), proof("a", 3));
        assertThat(reader.listHosts(ctx)).extracting(ScopedResourceReader.HostView::id).containsExactly("a", "b");
        assertThat(reader.getDashboardStats(ctx).total()).isEqualTo(2);
        assertThatThrownBy(() -> reader.getHostTags(ctx, "outside")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> reader.listClusters(ctx)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> reader.getClusterDetail(ctx, 1L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(clusters, tags);
        assertThat(reader.listHosts(context())).isEmpty();
        verify(hosts, times(2)).findAllById(List.of("a", "b"));
        verifyNoMoreInteractions(hosts);
        assertThat(ResourceScopes.isBound(context().scope())).isTrue();
    }
}
