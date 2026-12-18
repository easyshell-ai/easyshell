package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ScopedResourceReaderTest {
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final ScopeRevalidator revalidator = mock(ScopeRevalidator.class);
    private final AgentRepository hosts = mock(AgentRepository.class);
    private final AgentTagRepository hostTags = mock(AgentTagRepository.class);
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private final ClusterCustomFieldService fields = mock(ClusterCustomFieldService.class);
    private final ScopedResourceReader reader = new ScopedResourceReader(new ScopedToolAccess(users, revalidator),
            hosts, hostTags, clusters, fields);

    @BeforeEach
    void setup() {
        when(revalidator.revalidateReadScopes(any())).thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void typedInventoryAndStatisticsUseOnlyBoundHostsAndGenerations() {
        var scope = scope(List.of(new ResourceScope.HostTarget("h1", 3), new ResourceScope.HostTarget("h2", 5)));
        var ids = List.of("h1", "h2");
        when(hosts.findAllById(ids)).thenReturn(List.of(sample("h2", 0, Double.NaN, 5), sample("h1", 1, 20.0, 3)));
        when(fields.forAgents(ids)).thenReturn(Map.of("h2", List.of(
                new ClusterCustomFieldService.HostCustomFieldValue(12L, "bound", 10L, "Environment", "text", "dev"))));

        var inventory = reader.listHosts(context(scope));
        assertEquals(List.of("h1", "h2"), inventory.stream().map(ScopedResourceReader.HostView::id).toList());
        assertEquals(List.of(3L, 5L), inventory.stream().map(ScopedResourceReader.HostView::generation).toList());
        assertTrue(inventory.get(0).customFields().isEmpty());
        assertEquals("dev", inventory.get(1).customFields().get(0).value());
        assertNull(inventory.get(1).cpuUsage());
        assertEquals(List.of("h1"), reader.listHostsByStatus(context(scope), 1).stream()
                .map(ScopedResourceReader.HostView::id).toList());
        assertTrue(reader.listHostsByStatus(context(scope), 2).isEmpty());
        var stats = reader.getDashboardStats(context(scope));
        assertEquals(2, stats.total());
        assertEquals(1, stats.online());
        assertEquals(1, stats.offline());
        assertEquals(Double.valueOf(20.0), stats.averageCpu());
        verify(hosts, times(4)).findAllById(ids);
        verify(fields).forAgents(ids);
        verify(fields).forAgents(List.of("h1"));
        verifyNoMoreInteractions(hosts, fields);
        verify(revalidator, times(8)).revalidateReadScopes(List.of(scope));
    }

    @Test void staleAndWrongGenerationMetricsStayUnknownInFilteredViewsAndAverages() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3),
                new ResourceScope.HostTarget("h2", 5), new ResourceScope.HostTarget("h3", 8))));
        var stale = sample("h1", 1, 95, 3);
        stale.setMetricSampledAt(StorageTime.now().minusSeconds(90));
        var previous = sample("h2", 1, 92, 4);
        previous.setGeneration(4L);
        previous.setMemUsage(70.0);
        var current = sample("h3", 1, 0, 8);
        current.setMemUsage(101.0);
        current.setDiskUsage(100.0);
        when(hosts.findAllById(List.of("h1", "h2", "h3"))).thenReturn(List.of(current, previous, stale));

        var filtered = reader.listHostsByStatus(context, 1);
        assertNull(filtered.get(0).cpuUsage());
        assertNull(filtered.get(1).memUsage());
        assertNull(filtered.get(2).memUsage());
        var stats = reader.getDashboardStats(context);
        assertEquals(3, stats.online());
        assertEquals(0.0, stats.averageCpu());
        assertNull(stats.averageMemory());
        assertEquals(100.0, stats.averageDisk());
        assertEquals(4L, previous.getGeneration());
        assertNull(current.getGeneration());
        assertEquals(101.0, current.getMemUsage());
    }

    @Test void selectionFiltersInventoryAggregatesTagsAndClusterMembersButRevalidatesFullProof() {
        var proof = scope(List.of(new ResourceScope.HostTarget("h1", 3),
                new ResourceScope.HostTarget("h2", 5), new ResourceScope.HostTarget("outside", 8)));
        var base = context(proof);
        var selected = new AiToolContext(base.userId(), base.sourceIp(), base.sessionId(),
                new AiToolContext.Selected(ResourceSelection.select(proof, List.of("h1", "h2"))));
        var ids = List.of("h1", "h2");
        when(hosts.findAllById(ids)).thenReturn(List.of(sample("h1", 1, 20.0, 3), sample("h2", 0, 40.0, 5)));
        var cluster = new Cluster(); cluster.setId(12L); cluster.setName("cluster");
        when(clusters.findById(12L)).thenReturn(Optional.of(cluster));
        assertEquals(List.of("h1", "h2"), reader.listHosts(selected).stream().map(ScopedResourceReader.HostView::id).toList());
        var stats = reader.getDashboardStats(selected);
        assertEquals(2, stats.total()); assertEquals(30.0, stats.averageCpu());
        var detail = reader.getClusterDetail(selected, 12L);
        assertEquals(2, detail.hostCount());
        assertEquals(List.of("h1", "h2"), detail.hosts().stream().map(ScopedResourceReader.MemberView::hostId).toList());
        assertThrows(BusinessException.class, () -> reader.getHostTags(selected, "outside"));
        verify(hosts, times(2)).findAllById(ids);
        verifyNoMoreInteractions(hosts);
        verify(fields).forAgents(ids);
        verifyNoInteractions(hostTags);
        verify(revalidator, atLeast(6)).revalidateReadScopes(List.of(proof));
        var factory = new ScopedReadToolFactory(new ScopedToolAccess(users, revalidator), hosts, hostTags,
                clusters, new com.fasterxml.jackson.databind.ObjectMapper(),
                new com.easyshell.server.ai.security.SensitiveDataFilter());
        var empty = new AiToolContext(base.userId(), base.sourceIp(), base.sessionId(),
                new AiToolContext.Selected(ResourceSelection.select(proof, List.of())));
        assertEquals(0, factory.createBound(empty).length);
        clearInvocations(hosts, fields);
        assertTrue(reader.listHosts(empty).isEmpty());
        assertEquals(0, reader.getDashboardStats(empty).total());
        verifyNoInteractions(hosts, fields);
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
        verifyNoInteractions(hosts, fields, hostTags, clusters);
    }

    @Test
    void missingMemberRejectsWholeInventoryAndStatistics() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3),
                new ResourceScope.HostTarget("missing", 1))));
        var ids = List.of("h1", "missing");
        when(hosts.findAllById(ids)).thenReturn(List.of(host("h1", 1, 20.0)));
        assertThrows(BusinessException.class, () -> reader.listHosts(context));
        assertThrows(BusinessException.class, () -> reader.listHostsByStatus(context, 1));
        assertThrows(BusinessException.class, () -> reader.getDashboardStats(context));
        verify(hosts, times(3)).findAllById(ids);
        verifyNoInteractions(fields);
    }

    @Test
    void aliasesDuplicatesAndExtraRowsCannotHideBehindStatusFilter() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3),
                new ResourceScope.HostTarget("h2", 5))));
        var ids = List.of("h1", "h2");
        Agent online = host("h1", 1, 20.0);
        Agent offline = host("h2", 0, 30.0);
        for (var rows : List.of(List.of(online, host("H2", 0, 30.0)),
                List.of(online, host("h2 ", 0, 30.0)), List.of(online, offline, offline),
                List.of(online, offline, host("outside", 0, 40.0)))) {
            when(hosts.findAllById(ids)).thenReturn(rows);
            assertEquals(409, assertThrows(BusinessException.class, () -> reader.listHostsByStatus(context, 1)).getCode());
        }
        verify(hosts, times(4)).findAllById(ids);
        verifyNoInteractions(fields);
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 501})
    void inventoryAndStatsUseBoundedBatchesAndRestoreFrozenOrder(int size) {
        var scope = inventoryScope(size);
        var context = context(scope);
        var ids = scope.hosts().stream().map(ResourceScope.HostTarget::hostId).toList();
        var first = ids.subList(0, 500);
        var tail = ids.subList(500, size);
        when(hosts.findAllById(first)).thenReturn(reversedHosts(first));
        if (!tail.isEmpty()) when(hosts.findAllById(tail)).thenReturn(reversedHosts(tail));

        var inventory = reader.listHosts(context);
        assertEquals(scope.hosts(), inventory.stream()
                .map(view -> new ResourceScope.HostTarget(view.id(), view.generation())).toList());
        assertTrue(inventory.stream().allMatch(view -> view.customFields().isEmpty()));
        verify(fields).forAgents(first);
        if (!tail.isEmpty()) verify(fields).forAgents(tail);
        assertEquals(size, reader.getDashboardStats(context).online());
        verify(hosts, times(2)).findAllById(first);
        if (!tail.isEmpty()) verify(hosts, times(2)).findAllById(tail);
        verifyNoMoreInteractions(hosts, fields);
        verify(revalidator, times(4)).revalidateReadScopes(List.of(scope));
    }

    @Test
    void incompleteLastBatchDiscardsEarlierMatchesAndStats() {
        var scope = inventoryScope(502);
        var context = context(scope);
        var ids = scope.hosts().stream().map(ResourceScope.HostTarget::hostId).toList();
        var first = ids.subList(0, 500);
        var tail = ids.subList(500, 502);
        when(hosts.findAllById(first)).thenReturn(reversedHosts(first));
        when(hosts.findAllById(tail)).thenReturn(List.of(host(tail.get(0), 0, 10.0)));

        assertThrows(BusinessException.class, () -> reader.listHostsByStatus(context, 1));
        assertThrows(BusinessException.class, () -> reader.getDashboardStats(context));
        verify(hosts, times(2)).findAllById(first);
        verify(hosts, times(2)).findAllById(tail);
        verify(fields, never()).forAgents(tail);
    }

    private ResourceScope inventoryScope(int size) {
        return scope(IntStream.range(0, size)
                .mapToObj(i -> new ResourceScope.HostTarget("h" + (1000 + i), i + 1L)).toList());
    }

    private List<Agent> reversedHosts(List<String> ids) {
        return IntStream.range(0, ids.size()).mapToObj(i -> host(ids.get(ids.size() - i - 1), 1, 20.0)).toList();
    }

    @Test
    void outsideHostAndClusterAreRejectedBeforeAnyRepositoryAccess() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3))));
        assertThrows(BusinessException.class, () -> reader.getHostTags(context, "other"));
        assertThrows(BusinessException.class, () -> reader.getHostTags(context, null));
        assertThrows(BusinessException.class, () -> reader.getClusterDetail(context, 13L));
        assertThrows(BusinessException.class, () -> reader.getClusterDetail(context, null));
        verifyNoInteractions(hosts, hostTags, clusters);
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
        verifyNoInteractions(hosts, hostTags);
    }

    @Test
    void returnedRepositoryIdentityMustMatchRequestedTarget() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3))));
        when(hosts.findAllById(List.of("h1"))).thenReturn(List.of(host("other", 1, 20.0)));
        assertThrows(BusinessException.class, () -> reader.listHosts(context));
        Cluster wrong = new Cluster();
        wrong.setId(13L);
        when(clusters.findById(12L)).thenReturn(Optional.of(wrong));
        assertThrows(BusinessException.class, () -> reader.getClusterDetail(context, 12L));
    }

    @Test
    void directReaderRechecksAfterQueryAndAgainOnLaterReads() {
        var scope = scope(List.of(new ResourceScope.HostTarget("h1", 3)));
        when(hosts.findAllById(List.of("h1"))).thenReturn(List.of(host("h1", 1, 20.0)));
        when(revalidator.revalidateReadScopes(List.of(scope))).thenReturn(List.of(scope)).thenReturn(List.of(scope(List.of())));
        assertThrows(BusinessException.class, () -> reader.listHosts(context(scope)));
        var order = inOrder(revalidator, hosts, fields);
        order.verify(revalidator).revalidateReadScopes(List.of(scope));
        order.verify(hosts).findAllById(List.of("h1"));
        order.verify(fields).forAgents(List.of("h1"));
        order.verify(revalidator).revalidateReadScopes(List.of(scope));
        clearInvocations(hosts, fields);
        assertThrows(BusinessException.class, () -> reader.listHosts(context(scope)));
        verifyNoInteractions(hosts, fields);
    }

    @Test
    void membershipRevisionChangeRejectsReadEvenWhenMembersAndGenerationsMatch() {
        var expected = scope(List.of(new ResourceScope.HostTarget("h1", 3)));
        var changed = new ResourceScope("ra-cluster", ResourceType.CLUSTER, "12", 0, 7L, "test",
                expected.hosts(), 2);
        when(revalidator.revalidateReadScopes(List.of(expected))).thenReturn(List.of(changed));

        assertThrows(BusinessException.class, () -> reader.listHosts(context(expected)));
        verifyNoInteractions(hosts, hostTags, clusters);
    }

    @Test
    void disabledActorAndGlobalContextCannotUseTypedReader() {
        var context = context(scope(List.of(new ResourceScope.HostTarget("h1", 3))));
        doThrow(new BusinessException(401, "disabled")).when(users).requireActive(7L);
        assertThrows(BusinessException.class, () -> reader.listHosts(context));
        assertThrows(BusinessException.class, () -> reader.listHosts(new AiToolContext(7L, "test", "session",
                new AiToolContext.Global())));
        verifyNoInteractions(hosts, hostTags, clusters);
    }

    private Agent sample(String id, int status, double cpu, long generation) {
        var host = host(id, status, cpu);
        host.setMetricGeneration(generation);
        host.setMetricSampleId("sample-" + id);
        host.setMetricSampledAt(StorageTime.now());
        host.setMetricReceivedAt(host.getMetricSampledAt());
        return host;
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
        when(hosts.findAllById(List.of("h1"))).thenReturn(List.of(host("h1", 1, 20.0)));
        when(fields.forAgents(List.of("h1"))).thenReturn(Map.of("h1", List.of(
                new ClusterCustomFieldService.HostCustomFieldValue(12L, "bound", 10L, "Environment",
                        "text", "prod"))));
        Cluster cluster = new Cluster(); cluster.setId(12L); cluster.setName("bound");
        when(clusters.findById(12L)).thenReturn(Optional.of(cluster));
        when(fields.listFields(12L)).thenReturn(List.of(
                com.easyshell.server.model.vo.ClusterCustomFieldVO.builder().id(10L).label("Environment")
                        .type("text").options(List.of()).required(false).sortOrder(0).build()));
        when(fields.valuesByAgent(12L)).thenReturn(java.util.Map.of(
                "h1", java.util.Map.of("10", "prod"),
                "outside", java.util.Map.of("10", "secret")));

        var inventory = reader.listHosts(context(scope));
        assertEquals("prod", inventory.get(0).customFields().get(0).value());
        var detail = reader.getClusterDetail(context(scope), 12L);
        assertEquals("Environment", detail.customFields().get(0).getLabel());
        assertEquals(java.util.Map.of("10", "prod"), detail.hosts().get(0).customFields());
        assertFalse(detail.hosts().stream().anyMatch(host -> host.hostId().equals("outside")));
    }
}
