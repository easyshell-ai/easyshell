package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ScopedResourceReaderTest {
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final ScopeRevalidator revalidator = mock(ScopeRevalidator.class);
    private final AgentRepository hosts = mock(AgentRepository.class);
    private final AgentTagRepository hostTags = mock(AgentTagRepository.class);
    private final TagRepository tags = mock(TagRepository.class);
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private final ScopedResourceReader reader = new ScopedResourceReader(new ScopedToolAccess(users, revalidator),
            hosts, hostTags, tags, clusters);

    @BeforeEach
    void setup() {
        when(revalidator.revalidateReadScopes(any())).thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void typedInventoryAndStatisticsUseOnlyBoundHostsAndGenerations() {
        var scope = scope(List.of(new ResourceScope.HostTarget("h1", 3), new ResourceScope.HostTarget("h2", 5)));
        when(hosts.findById("h1")).thenReturn(Optional.of(host("h1", 1, 20.0)));
        when(hosts.findById("h2")).thenReturn(Optional.of(host("h2", 0, Double.NaN)));

        var inventory = reader.listHosts(context(scope));
        assertEquals(List.of("h1", "h2"), inventory.stream().map(ScopedResourceReader.HostView::id).toList());
        assertEquals(List.of(3L, 5L), inventory.stream().map(ScopedResourceReader.HostView::generation).toList());
        assertNull(inventory.get(1).cpuUsage());
        assertEquals(List.of("h1"), reader.listHostsByStatus(context(scope), 1).stream()
                .map(ScopedResourceReader.HostView::id).toList());
        var stats = reader.getDashboardStats(context(scope));
        assertEquals(2, stats.total());
        assertEquals(1, stats.online());
        assertEquals(1, stats.offline());
        assertEquals(Double.valueOf(20.0), stats.averageCpu());
        verify(hosts, times(3)).findById("h1");
        verify(hosts, times(3)).findById("h2");
        verifyNoMoreInteractions(hosts);
        verify(revalidator, times(6)).revalidateReadScopes(List.of(scope));
    }

    @Test void selectionFiltersInventoryAggregatesTagsAndClusterMembersButRevalidatesFullProof() {
        var proof = scope(List.of(new ResourceScope.HostTarget("h1", 3),
                new ResourceScope.HostTarget("h2", 5), new ResourceScope.HostTarget("outside", 8)));
        var base = context(proof);
        var selected = new AiToolContext(base.userId(), base.sourceIp(), base.sessionId(),
                new AiToolContext.Selected(ResourceSelection.select(proof, List.of("h1", "h2"))));
        when(hosts.findById("h1")).thenReturn(Optional.of(host("h1", 1, 20.0)));
        when(hosts.findById("h2")).thenReturn(Optional.of(host("h2", 0, 40.0)));
        var cluster = new Cluster(); cluster.setId(12L); cluster.setName("cluster");
        when(clusters.findById(12L)).thenReturn(Optional.of(cluster));
        assertEquals(List.of("h1", "h2"), reader.listHosts(selected).stream().map(ScopedResourceReader.HostView::id).toList());
        var stats = reader.getDashboardStats(selected);
        assertEquals(2, stats.total()); assertEquals(30.0, stats.averageCpu());
        var detail = reader.getClusterDetail(selected, 12L);
        assertEquals(2, detail.hostCount());
        assertEquals(List.of("h1", "h2"), detail.hosts().stream().map(ScopedResourceReader.MemberView::hostId).toList());
        assertThrows(BusinessException.class, () -> reader.getHostTags(selected, "outside"));
        verify(hosts, never()).findById("outside");
        verifyNoInteractions(hostTags, tags);
        verify(revalidator, atLeast(6)).revalidateReadScopes(List.of(proof));
        var factory = new ScopedReadToolFactory(new ScopedToolAccess(users, revalidator), hosts, hostTags, tags,
                clusters, new com.fasterxml.jackson.databind.ObjectMapper(),
                new com.easyshell.server.ai.security.SensitiveDataFilter());
        var empty = new AiToolContext(base.userId(), base.sourceIp(), base.sessionId(),
                new AiToolContext.Selected(ResourceSelection.select(proof, List.of())));
        assertEquals(0, factory.createBound(empty).length);
    }

    @Test
    void emptyClusterReturnsEmptyInventoryAndZeroCountsWithoutHostQueries() {
        var context = context(scope(List.of()));
        assertTrue(reader.listHosts(context).isEmpty());
        assertTrue(reader.listHostsByStatus(context, 1).isEmpty());
        var stats = reader.getDashboardStats(context);
        assertEquals(0, stats.total());
        assertEquals(0, stats.online());
        assertNull(stats.averageCpu());
        verifyNoInteractions(hosts, hostTags, tags, clusters);
    }

    @Test
    void missingMemberRejectsWholeInventoryAndStatistics() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3),
                new ResourceScope.HostTarget("missing", 1))));
        when(hosts.findById("h1")).thenReturn(Optional.of(host("h1", 1, 20.0)));
        assertThrows(BusinessException.class, () -> reader.listHosts(context));
        assertThrows(BusinessException.class, () -> reader.getDashboardStats(context));
    }

    @Test
    void outsideHostAndClusterAreRejectedBeforeAnyRepositoryAccess() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3))));
        assertThrows(BusinessException.class, () -> reader.getHostTags(context, "other"));
        assertThrows(BusinessException.class, () -> reader.getHostTags(context, null));
        assertThrows(BusinessException.class, () -> reader.getClusterDetail(context, 13L));
        assertThrows(BusinessException.class, () -> reader.getClusterDetail(context, null));
        verifyNoInteractions(hosts, hostTags, tags, clusters);
    }

    @Test
    void clusterDetailsRetainExactScopedMembershipAndMissingClusterFailsClosed() {
        var scope = scope(List.of(new ResourceScope.HostTarget("h1", 3)));
        Cluster cluster = new Cluster();
        cluster.setId(12L);
        cluster.setName("bound");
        when(clusters.findById(12L)).thenReturn(Optional.of(cluster));
        var detail = reader.getClusterDetail(context(scope), 12L);
        assertEquals(1, detail.hostCount());
        assertEquals(List.of(new ScopedResourceReader.MemberView("h1", 3)), detail.hosts());
        assertEquals(List.of(detail), reader.listClusters(context(scope)));
        when(clusters.findById(12L)).thenReturn(Optional.empty());
        assertThrows(BusinessException.class, () -> reader.getClusterDetail(context(scope), 12L));
        verifyNoInteractions(hosts, hostTags, tags);
    }

    @Test
    void returnedRepositoryIdentityMustMatchRequestedTarget() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3))));
        when(hosts.findById("h1")).thenReturn(Optional.of(host("other", 1, 20.0)));
        assertThrows(BusinessException.class, () -> reader.listHosts(context));
        Cluster wrong = new Cluster();
        wrong.setId(13L);
        when(clusters.findById(12L)).thenReturn(Optional.of(wrong));
        assertThrows(BusinessException.class, () -> reader.getClusterDetail(context, 12L));
    }

    @Test
    void directReaderRechecksAfterQueryAndAgainOnLaterReads() {
        var scope = scope(List.of(new ResourceScope.HostTarget("h1", 3)));
        when(hosts.findById("h1")).thenReturn(Optional.of(host("h1", 1, 20.0)));
        when(revalidator.revalidateReadScopes(List.of(scope))).thenReturn(List.of(scope)).thenReturn(List.of(scope(List.of())));
        assertThrows(BusinessException.class, () -> reader.listHosts(context(scope)));
        verify(hosts).findById("h1");
        clearInvocations(hosts);
        assertThrows(BusinessException.class, () -> reader.listHosts(context(scope)));
        verifyNoInteractions(hosts);
    }

    @Test
    void membershipRevisionChangeRejectsReadEvenWhenMembersAndGenerationsMatch() {
        var expected = scope(List.of(new ResourceScope.HostTarget("h1", 3)));
        var changed = new ResourceScope("ra-cluster", ResourceType.CLUSTER, "12", 0, 7L, "test",
                expected.hosts(), 2);
        when(revalidator.revalidateReadScopes(List.of(expected))).thenReturn(List.of(changed));

        assertThrows(BusinessException.class, () -> reader.listHosts(context(expected)));
        verifyNoInteractions(hosts, hostTags, tags, clusters);
    }

    @Test
    void disabledActorAndGlobalContextCannotUseTypedReader() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3))));
        doThrow(new BusinessException(401, "disabled")).when(users).requireActive(7L);
        assertThrows(BusinessException.class, () -> reader.listHosts(context));
        assertThrows(BusinessException.class, () -> reader.listHosts(new AiToolContext(7L, "test", "session",
                new AiToolContext.Global())));
        verifyNoInteractions(hosts, hostTags, tags, clusters);
    }

    private Agent host(String id, int status, double cpu) {
        Agent host = new Agent();
        host.setId(id);
        host.setStatus(status);
        host.setCpuUsage(cpu);
        return host;
    }

    private ResourceScope scope(List<ResourceScope.HostTarget> members) {
        return new ResourceScope("ra-cluster", ResourceType.CLUSTER, "12", 0, 7L, "test", members, 1);
    }

    private AiToolContext context(ResourceScope scope) {
        return new AiToolContext(scope.userId(), scope.sourceIp(), "session", new AiToolContext.Resource(scope));
    }

    @Test
    void customFieldDefinitionsAndValuesStayInsideTheSelectedScope() {
        var scope = scope(List.of(new ResourceScope.HostTarget("h1", 3)));
        var fields = mock(ClusterCustomFieldService.class);
        var customReader = new ScopedResourceReader(new ScopedToolAccess(users, revalidator),
                hosts, hostTags, tags, clusters, fields);
        when(hosts.findById("h1")).thenReturn(Optional.of(host("h1", 1, 20.0)));
        when(fields.forAgent("h1")).thenReturn(List.of(
                new ClusterCustomFieldService.HostCustomFieldValue(12L, "bound", 10L, "Environment",
                        "text", "prod")));
        Cluster cluster = new Cluster(); cluster.setId(12L); cluster.setName("bound");
        when(clusters.findById(12L)).thenReturn(Optional.of(cluster));
        when(fields.listFields(12L)).thenReturn(List.of(
                com.easyshell.server.model.vo.ClusterCustomFieldVO.builder().id(10L).label("Environment")
                        .type("text").options(List.of()).required(false).sortOrder(0).build()));
        when(fields.valuesByAgent(12L)).thenReturn(java.util.Map.of(
                "h1", java.util.Map.of("10", "prod"),
                "outside", java.util.Map.of("10", "secret")));

        var inventory = customReader.listHosts(context(scope));
        assertEquals("prod", inventory.get(0).customFields().get(0).value());
        var detail = customReader.getClusterDetail(context(scope), 12L);
        assertEquals("Environment", detail.customFields().get(0).getLabel());
        assertEquals(java.util.Map.of("10", "prod"), detail.hosts().get(0).customFields());
        assertFalse(detail.hosts().stream().anyMatch(host -> host.hostId().equals("outside")));
    }
}
