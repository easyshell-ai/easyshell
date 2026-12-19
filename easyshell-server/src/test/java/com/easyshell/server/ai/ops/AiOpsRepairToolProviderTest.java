package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy;
import com.easyshell.server.ai.ops.repair.AiOpsRepairLibrary;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService;
import com.easyshell.server.ai.ops.repair.AiOpsRepairTools;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.OpsSessionToolProvider;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AiOpsRepairToolProviderTest {
    private final AiOpsRepairScope.Binding binding = new AiOpsRepairScope.Binding(41, "session", 19, 93, "host", 7);
    private final AiToolContext build = new AiToolContext(41L, null, "session", new AiToolContext.Global(),
            ChatExecutionMode.BUILD, new ChatSessionLinks(new ChatSessionLinks.Operations(19, 1L, 41, 93L,
                    "first", OpsStartOrigin.incident()), null, false));
    private final AiToolContext plan = build.withExecutionMode(ChatExecutionMode.PLAN);
    @Mock private AiOpsIncidentContext incidents;
    @Mock private ObjectProvider<AiOpsRepairScope> scopes;
    @Mock private HostAclService hosts;
    @Mock private TaskService tasks;
    @Mock private AiOpsRepairLibrary library;
    @InjectMocks private AiOpsRepairService service;
    private OpsSessionToolProvider provider;

    @BeforeEach
    void setup() {
        provider = new AiOpsComposition().aiOpsRepairToolProvider(incidents,
                new AiOpsRepairTools(service, library, new ObjectMapper()));
    }

    private void incident(boolean active, Long subscription) {
        when(incidents.findBySession("session")).thenReturn(Optional.of(new AiOpsIncidentContext.Context(
                93, 19, 41, "host", 7L, active, "session", null, null, subscription)));
    }

    private void qualify(boolean firing) {
        incident(firing, null);
        var owner = new AiOpsComposition().aiOpsRepairScope(incidents);
        when(scopes.getIfUnique()).thenReturn(owner);
        when(hosts.isActiveGeneration(41L, "host", 7)).thenReturn(true);
        var scope = new AiOpsRepairScope.Scope(new DispatchProvenance.Incident(19, 1, 93, "first"),
                "revision", LocalDateTime.now(), 1, "value", Map.of(1L, 2L), Set.of());
        when(incidents.resolveRepairScope(binding, false)).thenReturn(Optional.of(scope));
        when(incidents.resolveRepairScope(binding, true)).thenReturn(firing ? Optional.of(scope) : Optional.empty());
    }

    @Test
    void planCatalogDeniesEveryRepairWithItsBuildIdentityAndKeepsExecutionEmpty() {
        qualify(true);
        assertThat(provider.operationsCallbacks(plan)).isEmpty();
        var definitions = provider.catalog(plan);
        assertThat(definitions).extracting(tool -> tool.getToolDefinition().name()).containsExactlyInAnyOrder(
                "proposeOpsRepair", "reuseOpsRepair", "getOpsRepairStatus", "listOpsRepairExperience", "shareOpsRepairExperience");
        assertThat(definitions).allSatisfy(tool -> {
            assertThat(tool).isInstanceOf(CapabilityRegistry.RequiresBuild.class);
            assertThat(tool.call("{}")).isEqualTo(CapabilityRegistry.RequiresBuild.RESPONSE);
        });
        var actions = provider.catalog(build);
        assertThat(actions).allSatisfy(tool -> assertThat(tool).isNotInstanceOf(CapabilityRegistry.Denial.class));
        assertThat(identities(plan, definitions)).containsExactlyInAnyOrderElementsOf(identities(build, actions));
        assertThat(identities(build, provider.operationsCallbacks(build)))
                .containsExactlyInAnyOrderElementsOf(identities(build, actions));
        verifyNoInteractions(tasks, library);
    }

    @Test
    void runningRepairReadReturnsTheReauthorizedRetestInsteadOfAnEarlySnapshot() {
        qualify(true);
        var tool = Arrays.stream(provider.operationsCallbacks(build))
                .filter(callback -> "getOpsRepairStatus".equals(callback.getToolDefinition().name()))
                .findFirst().orElseThrow();
        when(library.toolStatus(build, binding)).thenReturn(status("VERIFYING"), status("VERIFIED"));
        when(library.awaitingVerification(binding, 12L)).thenReturn(false);
        var result = new OrchestrationRun("run").call(() -> ServerToolInvocation.call("read", build,
                "getOpsRepairStatus", () -> tool.call("{}")));
        assertThat(result).contains("VERIFIED", "task-id").doesNotContain("VERIFYING");
    }

    private AiOpsRepairLibrary.ToolStatus status(String state) {
        return new AiOpsRepairLibrary.ToolStatus(2L, new AiOpsRepairLibrary.ToolVerification(12, state,
                "task-id", "job-id", "test cause", List.of(), List.of(), List.of(), List.of(), null, List.of()));
    }

    @Test
    void recoveredIncidentOmitsFiringOnlyContractsInBothModes() {
        qualify(false);
        var definitions = provider.catalog(plan);
        assertThat(definitions).extracting(tool -> tool.getToolDefinition().name()).containsExactlyInAnyOrder(
                "getOpsRepairStatus", "listOpsRepairExperience", "shareOpsRepairExperience");
        assertThat(identities(plan, definitions)).containsExactlyInAnyOrderElementsOf(identities(build, provider.catalog(build)));
    }

    @Test
    void planCatalogRequiresCurrentLaunchAndHostGeneration() {
        qualify(true);
        assertThat(provider.catalog(plan)).hasSize(5);
        var stale = new ChatSessionLinks(new ChatSessionLinks.Operations(19, 1L, 41, 93L,
                "obsolete", OpsStartOrigin.incident()), null, false);
        assertThat(provider.catalog(plan.withLinks(stale))).isEmpty();
        when(hosts.isActiveGeneration(41L, "host", 7)).thenReturn(false);
        assertThat(provider.catalog(plan)).isEmpty();
    }

    @Test
    void planCatalogRejectsSubscriptionsMissingLinksAndOutOfSelectionHosts() {
        incident(true, 55L);
        assertThat(provider.catalog(plan)).isEmpty();
        incident(true, null);
        assertThat(provider.catalog(plan.withLinks(ChatSessionLinks.NONE))).isEmpty();
        var proof = new ResourceScope("resource", ResourceType.HOST, "host", 8, 41L, null,
                List.of(new ResourceScope.HostTarget("host", 8)));
        var selected = new AiToolContext(41L, null, "session", new AiToolContext.Resource(proof),
                ChatExecutionMode.PLAN, plan.links());
        assertThat(provider.catalog(selected)).isEmpty();
        verifyNoInteractions(hosts, scopes, tasks, library);
    }

    private static List<CapabilityRegistry.Identity> identities(AiToolContext context, ToolCallback[] tools) {
        var registry = new CapabilityRegistry(context.executionMode(), CapabilityRegistry.ScopeKind.OPERATIONS, true);
        registry.register(PlanToolPolicy.Origin.OPERATIONS, tools);
        assertThat(registry.entries()).hasSize(tools.length).allSatisfy(entry ->
                assertThat(entry.minimumMode()).isEqualTo(com.easyshell.server.ai.context.ChatExecutionMode.BUILD));
        return registry.entries().stream().map(CapabilityRegistry.Entry::identity).toList();
    }
}
