package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.mockito.InOrder;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScopedReadToolFactoryTest {
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final ScopeRevalidator revalidator = mock(ScopeRevalidator.class);
    private final AgentRepository hosts = mock(AgentRepository.class);
    private final AgentTagRepository hostTags = mock(AgentTagRepository.class);
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private final ScopedToolAccess access = new ScopedToolAccess(users, revalidator);
    private final ScopedReadToolFactory factory = new ScopedReadToolFactory(access, hosts, hostTags,
            clusters, new ObjectMapper(), new SensitiveDataFilter());

    @BeforeEach
    void setup() {
        when(revalidator.revalidateReadScopes(any())).thenAnswer(invocation -> invocation.getArgument(0));
        Agent host = new Agent();
        host.setId("h1");
        host.setHostname("password=synthetic-host-secret");
        host.setIp("192.0.2.1");
        host.setStatus(1);
        host.setCpuUsage(25.0);
        host.setMetricGeneration(3L);
        host.setMetricSampleId("sample");
        host.setMetricSampledAt(StorageTime.now());
        host.setMetricReceivedAt(host.getMetricSampledAt());
        when(hosts.findById("h1")).thenReturn(Optional.of(host));
        when(hosts.findAllById(List.of("h1"))).thenReturn(List.of(host));
    }

    @Test
    void hostCallbacksExposeOnlyReviewedReadsAndMaskOutput() throws Exception {
        ToolCallback[] callbacks = factory.createBound(context(hostScope(7L)));
        assertEquals(Set.of("listHosts", "listHostsByStatus", "getHostTags", "getDashboardStats"), names(callbacks));
        String result = tool(callbacks, "listHosts").call("{}");
        assertFalse(result.contains("synthetic-host-secret"));
        var json = new ObjectMapper().readTree(result);
        assertEquals("h1", json.get(0).get("id").asText());
        assertEquals(3, json.get(0).get("generation").asLong());
        assertNull(json.get(0).get("registeredAt"));
        assertNull(json.get(0).get("connectionIp"));
        verify(hosts, never()).findAll();
        verify(revalidator, times(3)).revalidateReadScopes(List.of(hostScope(7L)));
    }

    @Test void globalHostSelectionRegistersOnlyHostReadsAndEmptyRegistersNothing() {
        var selected = new AiToolContext(7L, "test", "s", new AiToolContext.Hosts(new HostSelection(List.of(hostScope(7L)))));
        assertEquals(Set.of("listHosts", "listHostsByStatus", "getHostTags", "getDashboardStats"), names(factory.createBound(selected)));
        var empty = new AiToolContext(7L, "test", "s", new AiToolContext.Hosts(new HostSelection(List.of())));
        assertEquals(0, factory.createBound(empty).length);
    }

    @Test
    void transactionalReaderChecksOnlyCurrentTransactionRouteBeforeAndAfterQuery() {
        var resources = mock(ResourceAgentService.class);
        var scope = hostScope(7L);
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(scope))).thenReturn(List.of(scope));

        var reader = factory.transactionalReader(users, resources);
        assertEquals("h1", reader.listHosts(context(scope)).get(0).id());

        InOrder order = inOrder(users, resources, hosts);
        order.verify(users).requireActive(7L);
        order.verify(resources).requireExactReadScopesInCurrentTransaction(List.of(scope));
        order.verify(hosts).findAllById(List.of("h1"));
        order.verify(users).requireActive(7L);
        order.verify(resources).requireExactReadScopesInCurrentTransaction(List.of(scope));
        verifyNoInteractions(revalidator);
        verify(resources, never()).revalidateReadScopes(any());
        verifyNoMoreInteractions(resources);
    }

    @Test
    void transactionalReaderHasNoFallbackWhenCurrentTransactionCheckFails() {
        var resources = mock(ResourceAgentService.class);
        var scope = hostScope(7L);
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(scope)))
                .thenThrow(new IllegalStateException("Transaction required"));

        var reader = factory.transactionalReader(users, resources);
        assertThrows(BusinessException.class, () -> reader.listHosts(context(scope)));

        verifyNoInteractions(revalidator, hosts, hostTags, clusters);
        verify(resources, never()).revalidateReadScopes(any());
    }

    @Test
    void transactionalReaderDiscardsResultWhenFinalTransactionCheckFails() {
        var resources = mock(ResourceAgentService.class);
        var scope = hostScope(7L);
        when(resources.requireExactReadScopesInCurrentTransaction(List.of(scope))).thenReturn(List.of(scope))
                .thenThrow(new BusinessException(409, "Scope changed"));

        var reader = factory.transactionalReader(users, resources);
        assertThrows(BusinessException.class, () -> reader.listHosts(context(scope)));

        verify(hosts).findAllById(List.of("h1"));
        verify(resources, times(2)).requireExactReadScopesInCurrentTransaction(List.of(scope));
        verifyNoInteractions(revalidator);
        verify(resources, never()).revalidateReadScopes(any());
    }

    @Test
    void callbackParameterSchemasKeepOnlyExistingPublicArguments() throws Exception {
        ToolCallback[] callbacks = factory.createBound(context(clusterScope(List.of())));
        var mapper = new ObjectMapper();
        for (var callback : callbacks) {
            var schema = mapper.readTree(callback.getToolDefinition().inputSchema());
            var properties = schema.get("properties");
            String name = callback.getToolDefinition().name();
            String argument = switch (name) {
                case "listHostsByStatus" -> "status";
                case "getHostTags" -> "agentId";
                case "getClusterDetail" -> "id";
                default -> null;
            };
            assertEquals(argument == null ? 0 : 1, properties.size(), name);
            if (argument != null) {
                assertTrue(properties.has(argument), name);
                assertEquals(argument.equals("agentId") ? "string" : "integer",
                        properties.get(argument).get("type").asText(), name);
            }
        }
    }

    @Test
    void disabledActorAfterBindingCannotRead() {
        ToolCallback[] callbacks = factory.createBound(context(hostScope(7L)));
        doThrow(new BusinessException(401, "disabled")).when(users).requireActive(7L);
        assertThrows(RuntimeException.class, () -> tool(callbacks, "listHosts").call("{}"));
        verifyNoInteractions(hosts, hostTags, clusters);
    }

    @Test
    void explicitOutOfScopeTargetDoesNotReachRepositories() {
        ToolCallback[] callbacks = factory.createBound(context(hostScope(7L)));
        assertThrows(RuntimeException.class,
                () -> tool(callbacks, "getHostTags").call("{\"agentId\":\"other\"}"));
        verifyNoInteractions(hosts, hostTags, clusters);
    }

    @Test
    void scopedTagsAreMaskedAndMissingRelationsFailClosed() {
        ToolCallback[] callbacks = factory.createBound(context(hostScope(7L)));
        var label = mock(AgentTagRepository.Label.class);
        when(label.getAgentId()).thenReturn("h1");
        when(label.getName()).thenReturn("password=synthetic-tag-secret");
        when(hostTags.labels(List.of("h1"))).thenReturn(List.of(label));
        String result = tool(callbacks, "getHostTags").call("{\"agentId\":\"h1\"}");
        assertFalse(result.contains("synthetic-tag-secret"));
        when(label.getName()).thenReturn(null);
        assertThrows(RuntimeException.class,
                () -> tool(callbacks, "getHostTags").call("{\"agentId\":\"h1\"}"));
    }

    @Test
    void addedRemovedOrRegeneratedMembersRejectPreviouslyBoundCallbacks() {
        ResourceScope expected = clusterScope(List.of(new ResourceScope.HostTarget("h1", 3)));
        ToolCallback[] callbacks = factory.createBound(context(expected));
        for (var changed : List.of(
                clusterScope(List.of()),
                clusterScope(List.of(new ResourceScope.HostTarget("h1", 4))),
                clusterScope(List.of(new ResourceScope.HostTarget("h1", 3), new ResourceScope.HostTarget("h2", 1))))) {
            when(revalidator.revalidateReadScopes(List.of(expected))).thenReturn(List.of(changed));
            assertThrows(RuntimeException.class, () -> tool(callbacks, "listHosts").call("{}"));
        }
        verifyNoInteractions(hosts, hostTags, clusters);
    }

    @Test
    void scopeChangeDuringReadPreventsOutputRelease() {
        ResourceScope expected = hostScope(7L);
        ToolCallback[] callbacks = factory.createBound(context(expected));
        var changed = new ResourceScope("ra-host", ResourceType.HOST, "h1", 4, 7L, "test",
                List.of(new ResourceScope.HostTarget("h1", 4)));
        when(revalidator.revalidateReadScopes(List.of(expected))).thenReturn(List.of(expected)).thenReturn(List.of(changed));
        assertThrows(RuntimeException.class, () -> tool(callbacks, "listHosts").call("{}"));
        verify(hosts).findAllById(List.of("h1"));
    }

    @Test
    void templateRevokedAfterReadPreventsOutputRelease() {
        ResourceScope expected = hostScope(7L);
        ToolCallback[] callbacks = factory.createBound(context(expected));
        clearInvocations(revalidator);
        when(revalidator.revalidateReadScopes(List.of(expected))).thenReturn(List.of(expected))
                .thenThrow(new BusinessException(409, "Resource template unavailable"));

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> tool(callbacks, "listHosts").call("{}"));

        verify(hosts).findAllById(List.of("h1"));
        verify(revalidator, times(2)).revalidateReadScopes(List.of(expected));
        for (Throwable current = failure; current != null; current = current.getCause()) {
            assertFalse(String.valueOf(current.getMessage()).contains("synthetic-host-secret"));
            assertFalse(String.valueOf(current.getMessage()).contains("192.0.2.1"));
        }
    }

    @Test
    void emptyClusterRegistersNoToolsAndNeverBecomesGlobal() {
        ResourceScope empty = clusterScope(List.of());
        ToolCallback[] callbacks = factory.createBound(context(empty));
        assertEquals(0, callbacks.length);
        verifyNoInteractions(hosts, hostTags, clusters);
    }

    @Test void selectedClusterCallbacksNeverExposeUnselectedMembersAndMaskOutput() throws Exception {
        var proof = clusterScope(List.of(new ResourceScope.HostTarget("h1", 3),
                new ResourceScope.HostTarget("outside", 5)));
        var base = context(proof);
        var selected = new AiToolContext(base.userId(), base.sourceIp(), base.sessionId(),
                new AiToolContext.Selected(ResourceSelection.select(proof, List.of("h1"))));
        ToolCallback[] callbacks = factory.createBound(selected);
        assertEquals(1, new ObjectMapper().readTree(tool(callbacks, "listHosts").call("{}")).size());
        var stats = new ObjectMapper().readTree(tool(callbacks, "getDashboardStats").call("{}"));
        assertEquals(1, stats.get("total").asInt());
        Cluster cluster = new Cluster();
        cluster.setId(12L);
        cluster.setName("bound");
        cluster.setDescription("token=synthetic-cluster-secret");
        when(clusters.findById(12L)).thenReturn(Optional.of(cluster));
        String result = tool(callbacks, "getClusterDetail").call("{\"id\":12}");
        assertFalse(result.contains("synthetic-cluster-secret"));
        assertEquals(1, new ObjectMapper().readTree(result).get("hostCount").asInt());
        assertFalse(result.contains("outside"));
        assertThrows(RuntimeException.class, () -> tool(callbacks, "getHostTags").call("{\"agentId\":\"outside\"}"));
        assertThrows(RuntimeException.class,
                () -> tool(callbacks, "getClusterDetail").call("{\"id\":13}"));
        verify(clusters, never()).findById(13L);
        verify(hosts, never()).findById("outside");
        verifyNoInteractions(hostTags);
    }

    @Test
    void missingScopedHostFailsInsteadOfReturningPartialInventory() {
        var scope = clusterScope(List.of(new ResourceScope.HostTarget("h1", 3), new ResourceScope.HostTarget("missing", 1)));
        var present = new Agent();
        present.setId("h1");
        when(hosts.findAllById(List.of("h1", "missing"))).thenReturn(List.of(present));
        ToolCallback[] callbacks = factory.createBound(context(scope));
        assertThrows(RuntimeException.class, () -> tool(callbacks, "listHosts").call("{}"));
        verify(hosts, never()).findAll();
    }

    @Test
    void statusFilteringAndStatisticsOnlyLoadScopedHosts() throws Exception {
        ToolCallback[] callbacks = factory.createBound(context(hostScope(7L)));
        assertEquals("[]", tool(callbacks, "listHostsByStatus").call("{\"status\":0}"));
        var stats = new ObjectMapper().readTree(tool(callbacks, "getDashboardStats").call("{}"));
        assertEquals(1, stats.get("total").asInt());
        assertEquals(1, stats.get("online").asInt());
        assertEquals(25.0, stats.get("averageCpu").asDouble());
        verify(hosts, never()).findAll();
        verify(hosts, never()).findByStatus(anyInt());
    }

    @Test
    void repositoryErrorsDoNotLeakRawDiagnostics() {
        ToolCallback[] callbacks = factory.createBound(context(hostScope(7L)));
        when(hosts.findAllById(List.of("h1"))).thenThrow(new IllegalStateException("password=synthetic-diagnostic-secret"));
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> tool(callbacks, "listHosts").call("{}"));
        for (Throwable current = failure; current != null; current = current.getCause()) {
            assertFalse(String.valueOf(current.getMessage()).contains("synthetic-diagnostic-secret"));
        }
    }

    @Test
    void validDifferentLiteActorsRemainUsableWithoutCreatorAcl() {
        factory.createBound(context(hostScope(7L)));
        ToolCallback[] other = factory.createBound(context(hostScope(8L)));
        assertFalse(tool(other, "listHosts").call("{}").isBlank());
        verify(users, atLeastOnce()).requireActive(7L);
        verify(users, atLeastOnce()).requireActive(8L);
    }

    @Test
    void globalNullMalformedAndMismatchedContextsHaveNoBoundFallback() {
        assertThrows(IllegalArgumentException.class, () -> new AiToolContext(null, "test", "s", new AiToolContext.Global()));
        assertThrows(NullPointerException.class, () -> new AiToolContext(7L, "test", "s", null));
        assertThrows(IllegalArgumentException.class,
                () -> new AiToolContext(8L, "test", "s", new AiToolContext.Resource(hostScope(7L))));
        assertThrows(BusinessException.class, () -> factory.createBound(new AiToolContext(7L, "test", "s", new AiToolContext.Global())));
        assertThrows(BusinessException.class, () -> factory.createBound(null));
        assertThrows(IllegalArgumentException.class, () -> factory.createBound(context(clusterScope(
                List.of(new ResourceScope.HostTarget("h1", 3), new ResourceScope.HostTarget("h1", 4))))));
        verifyNoInteractions(revalidator, hosts, hostTags, clusters);
    }

    private ResourceScope hostScope(Long actor) {
        return new ResourceScope("ra-host", ResourceType.HOST, "h1", 3, actor, "test",
                List.of(new ResourceScope.HostTarget("h1", 3)));
    }

    private ResourceScope clusterScope(List<ResourceScope.HostTarget> members) {
        return new ResourceScope("ra-cluster", ResourceType.CLUSTER, "12", 0, 7L, "test", members, 1);
    }

    private AiToolContext context(ResourceScope scope) {
        return new AiToolContext(scope.userId(), scope.sourceIp(), "session", new AiToolContext.Resource(scope));
    }

    private Set<String> names(ToolCallback[] callbacks) {
        return Arrays.stream(callbacks).map(callback -> callback.getToolDefinition().name()).collect(Collectors.toSet());
    }

    private ToolCallback tool(ToolCallback[] callbacks, String name) {
        return Arrays.stream(callbacks).filter(callback -> callback.getToolDefinition().name().equals(name)).findFirst().orElseThrow();
    }
}
