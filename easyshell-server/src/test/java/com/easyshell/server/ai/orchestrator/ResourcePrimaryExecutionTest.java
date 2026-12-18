package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.agent.*;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.*;
import com.easyshell.server.ai.usage.ActualUsageRecorder;
import com.easyshell.server.service.HostAclService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ResourcePrimaryExecutionTest {
    private OrchestratorEngine engine() throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> mock(type)).toArray());
        ReflectionTestUtils.setField(engine, "delegateTaskTool", new com.easyshell.server.ai.agent.DelegateTaskTool(
                mock(com.easyshell.server.ai.agent.AgentExecutionResolver.class),
                mock(com.easyshell.server.ai.service.AiDelegatedSessionService.class)));
        ReflectionTestUtils.setField(engine, "getTaskResultTool", new com.easyshell.server.ai.agent.GetTaskResultTool(
                mock(com.easyshell.server.ai.service.AiDelegatedSessionService.class)));
        return engine;
    }

    private AiToolContext context() {
        return new AiToolContext(7L, "ip", "parent", new AiToolContext.Resource(new ResourceScope("resource",
                ResourceType.CLUSTER, "42", 0, 7L, "ip", List.of(new ResourceScope.HostTarget("host", 2)), 3)));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void resourcePrimaryUsesSelectedSlotRecordsUsageAndRetainsFrozenContext(boolean selected) throws Exception {
        var engine = engine();
        var original = context();
        var context = selected ? new AiToolContext(original.userId(), original.sourceIp(), original.sessionId(),
                new AiToolContext.Selected(ResourceSelection.select(ResourceScopes.parentProof(original.scope()), List.of("host"))))
                : original;
        var acl = (HostAclService) ReflectionTestUtils.getField(engine, "hostAclService");
        if (selected) when(acl.matchesGenerations(7L, Map.of("host", 2L))).thenReturn(true);
        var reads = mock(ScopedReadToolFactory.class);
        var access = mock(ScopedToolAccess.class);
        engine.setScopedReadTools(reads);
        engine.setScopedToolAccess(access);
        when(reads.createBound(context)).thenReturn(new ToolCallback[0]);
        var settings = mock(AgentDefinitionSettingsService.class);
        when(settings.resolve("expert")).thenReturn(new AgentDefinitionCatalog.Slot("expert", "Expert",
                "selected resource expert", "provider", "resource-model", true, true));
        engine.setAgentExecutionResolver(new AgentExecutionResolver(settings));
        var usage = mock(ActualUsageRecorder.class);
        engine.setActualUsageRecorder(usage);
        var models = (ChatModelFactory) ReflectionTestUtils.getField(engine, "chatModelFactory");
        var model = mock(ChatModel.class);
        when(models.resolveModel("provider", "resource-model")).thenReturn(new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(model, "provider", "resource-model"));
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getInstructions().get(0).getText()).contains("selected resource expert");
            assertThat(prompt.getInstructions().toString()).contains("host", "resource", "42");
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("scoped answer")))));
        });
        var request = new OrchestratorRequest();
        request.setSessionId(context.sessionId());
        request.setUserId(context.userId());
        request.setSourceIp(context.sourceIp());
        request.setToolContext(context);
        request.setAgentKey("expert");
        request.setHistory(List.of(new UserMessage("inspect workspace")));
        var events = engine.process(request).collectList().block(Duration.ofSeconds(5));
        assertThat(events).anyMatch(event -> event.getType() == AgentEvent.Type.CONTENT && "scoped answer".equals(event.getContent()));
        verify(reads).createBound(same(context));
        if (selected) verify(acl).matchesGenerations(7L, Map.of("host", 2L));
        verifyNoMoreInteractions(acl);
        verify(access, atLeast(2)).requireBoundReadable(same(context));
        verify(usage).record(argThat(o -> o.outcome() == ActualUsageRecorder.Outcome.RUNNING
                && o.sessionId().equals("parent") && o.agentIdentityId().equals("expert")
                && o.provider().equals("provider") && o.model().equals("resource-model")));
        verify(usage).record(argThat(o -> o.outcome() == ActualUsageRecorder.Outcome.UNKNOWN));
    }

    @Test void resourceCallbacksContainOnlyScopedReadsDelegationAndExplicitOperations() throws Exception {
        var engine = engine();
        var context = context();
        var reads = mock(ScopedReadToolFactory.class);
        var access = mock(ScopedToolAccess.class);
        engine.setScopedReadTools(reads);
        engine.setScopedToolAccess(access);
        when(reads.createBound(context)).thenReturn(new ToolCallback[0]);
        var callbacks = engine.executionCallbacks(context, true);
        assertThat(Arrays.stream(callbacks).map(c -> c.getToolDefinition().name()))
                .containsExactly("delegateTask");
        var operations = mock(ScopedOperationCallbacks.class);
        var operation = mock(ToolCallback.class);
        when(operation.getToolDefinition()).thenReturn(ToolDefinition.builder().name("getTaskStatus")
                .description("Read the status of a task in the bound resource").inputSchema("{\"type\":\"object\"}").build());
        when(operations.callbacks(context)).thenReturn(new ToolCallback[]{operation});
        engine.setWorkspaceOperations(operations);
        var withOperations = engine.executionCallbacks(context, true);
        assertThat(withOperations).extracting(c -> c.getToolDefinition().name())
                .containsExactly("delegateTask", "getTaskStatus");
        assertThat(withOperations).contains(operation);
        verify(operations).callbacks(same(context));
        doThrow(new IllegalStateException("scope changed")).when(access).requireBoundReadable(context);
        assertThatThrownBy(() -> engine.executionCallbacks(context, true)).hasMessage("scope changed");
    }

    @Test void serverInvocationIdentityIsScopedAndRestored() {
        assertThatThrownBy(ServerToolInvocation::currentId).isInstanceOf(NullPointerException.class);
        assertThat(ServerToolInvocation.call("server-1", () -> {
            assertThat(ServerToolInvocation.call("server-2", ServerToolInvocation::currentId)).isEqualTo("server-2");
            return ServerToolInvocation.currentId();
        })).isEqualTo("server-1");
        assertThatThrownBy(ServerToolInvocation::currentId).isInstanceOf(NullPointerException.class);
    }

    @Test void emptyResourceChecksAccessWithoutGrantingHostOperations() throws Exception {
        var engine = engine();
        var access = mock(ScopedToolAccess.class);
        engine.setScopedToolAccess(access);
        var reads = mock(ScopedReadToolFactory.class);
        engine.setScopedReadTools(reads);
        var operations = mock(ScopedOperationCallbacks.class);
        engine.setWorkspaceOperations(operations);
        var empty = new AiToolContext(7L, "ip", "parent", new AiToolContext.Resource(new ResourceScope("resource",
                ResourceType.CLUSTER, "42", 0, 7L, "ip", List.of(), 3)));
        assertNoHostAccess(engine, empty);
        verify(access).requireBoundReadable(empty);
        verifyNoInteractions(reads, operations);
    }

    @Test void selectionRevalidatesFullProofButOnlySelectedHostsReachModelAndFactories() throws Exception {
        var engine = engine();
        var proof = new ResourceScope("resource", ResourceType.CLUSTER, "42", 0, 7L, "ip",
                List.of(new ResourceScope.HostTarget("selected-host", 2), new ResourceScope.HostTarget("unselected-host", 4)), 3);
        var selection = ResourceSelection.select(proof, List.of("selected-host"));
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Selected(selection));
        var users = mock(com.easyshell.server.security.LiteUserAccess.class);
        var revalidator = mock(ScopeRevalidator.class);
        when(revalidator.revalidateReadScopes(List.of(proof))).thenReturn(List.of(proof));
        engine.setScopedToolAccess(new ScopedToolAccess(users, revalidator));
        var reads = mock(ScopedReadToolFactory.class);
        when(reads.createBound(context)).thenReturn(new ToolCallback[0]);
        engine.setScopedReadTools(reads);
        var operations = mock(ScopedOperationCallbacks.class);
        when(operations.callbacks(context)).thenReturn(new ToolCallback[0]);
        engine.setWorkspaceOperations(operations);

        assertThat(Arrays.stream(engine.executionCallbacks(context, true)).map(c -> c.getToolDefinition().name()))
                .containsExactly("delegateTask");
        assertThat(engine.resourceContext(context.scope())).contains("selected-host").doesNotContain("unselected-host", "parentProof");
        verify(revalidator).revalidateReadScopes(argThat(scopes -> scopes.size() == 1 && scopes.get(0) == proof));
        verify(reads).createBound(same(context));
        verify(operations).callbacks(same(context));

        var changed = new ResourceScope("resource", ResourceType.CLUSTER, "42", 0, 7L, "ip", proof.hosts(), 4);
        when(revalidator.revalidateReadScopes(List.of(proof))).thenReturn(List.of(changed));
        assertThatThrownBy(() -> engine.executionCallbacks(context, true)).hasMessageContaining("scope changed");
    }

    @Test void emptySelectionKeepsParentProofWithoutExposingHostOperations() throws Exception {
        var engine = engine();
        var proof = ResourceScopes.parentProof(context().scope());
        var selected = new AiToolContext(7L, "ip", "parent",
                new AiToolContext.Selected(ResourceSelection.select(proof, List.of())));
        var users = mock(com.easyshell.server.security.LiteUserAccess.class);
        var revalidator = mock(ScopeRevalidator.class);
        when(revalidator.revalidateReadScopes(List.of(proof))).thenReturn(List.of(proof));
        engine.setScopedToolAccess(new ScopedToolAccess(users, revalidator));
        var reads = mock(ScopedReadToolFactory.class);
        var operations = mock(ScopedOperationCallbacks.class);
        engine.setScopedReadTools(reads);
        engine.setWorkspaceOperations(operations);
        assertNoHostAccess(engine, selected);
        verify(revalidator).revalidateReadScopes(argThat(scopes -> scopes.size() == 1 && scopes.get(0) == proof));
        verifyNoInteractions(reads, operations);
        assertThat(engine.resourceContext(selected.scope())).doesNotContain("\"host\"");
    }

    private void assertNoHostAccess(OrchestratorEngine engine, AiToolContext context) {
        assertThat(Arrays.stream(engine.executionCallbacks(context, true)).map(c -> c.getToolDefinition().name()))
                .doesNotContain("executeScript", "getTaskStatus", "getTaskOutput");
        verifyNoInteractions(ReflectionTestUtils.getField(engine, "hostListTool"),
                ReflectionTestUtils.getField(engine, "scriptExecuteTool"));
    }

    @Test void crossClusterSelectionUsesBoundFactoriesAndCannotWidenAnEmptySelection() throws Exception {
        var engine = engine();
        var proof = new ResourceScope("ra-host", ResourceType.HOST, "selected-host", 2, 7L, "ip",
                List.of(new ResourceScope.HostTarget("selected-host", 2)));
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Hosts(
                new com.easyshell.server.ai.tool.scope.HostSelection(List.of(proof))));
        var revalidator = mock(ScopeRevalidator.class);
        when(revalidator.revalidateReadScopes(List.of(proof))).thenReturn(List.of(proof));
        engine.setScopedToolAccess(new ScopedToolAccess(mock(com.easyshell.server.security.LiteUserAccess.class), revalidator));
        var reads = mock(ScopedReadToolFactory.class);
        when(reads.createBound(context)).thenReturn(new ToolCallback[0]);
        engine.setScopedReadTools(reads);
        assertThat(Arrays.stream(engine.executionCallbacks(context, true)).map(c -> c.getToolDefinition().name()))
                .containsExactly("delegateTask");
        verify(reads).createBound(same(context));
        assertThat(engine.resourceContext(context.scope())).contains("selected-host", "SELECTED_HOSTS")
                .doesNotContain("ra-host", "proofs");
        var empty = new AiToolContext(7L, "ip", "parent", new AiToolContext.Hosts(
                new com.easyshell.server.ai.tool.scope.HostSelection(List.of())));
        assertNoHostAccess(engine, empty);
        when(revalidator.revalidateReadScopes(List.of(proof))).thenReturn(null);
        assertThatThrownBy(() -> engine.executionCallbacks(context, true)).hasMessageContaining("scope changed");
    }
}
