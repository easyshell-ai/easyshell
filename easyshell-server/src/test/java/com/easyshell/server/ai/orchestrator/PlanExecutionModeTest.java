package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.agent.*;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.*;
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

class PlanExecutionModeTest {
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

    private AiToolContext planContext() {
        return new AiToolContext(7L, "ip", "parent", new AiToolContext.Resource(new ResourceScope("resource",
                ResourceType.HOST, "host", 2, 7L, "ip", List.of(new ResourceScope.HostTarget("host", 2)))), ChatExecutionMode.PLAN);
    }

    private ToolCallback callback(String name) {
        var callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name).description("test")
                .inputSchema("{\"type\":\"object\"}").build());
        return callback;
    }

    @Test void scopedPlanRegistrationRejectsUnknownAndDispatchButPreservesTrustedDelegation() throws Exception {
        var engine = engine(); var context = planContext();
        var reads = mock(ScopedReadToolFactory.class); var operations = mock(ScopedOperationCallbacks.class);
        engine.setScopedReadTools(reads); engine.setScopedToolAccess(mock(ScopedToolAccess.class));
        engine.setWorkspaceOperations(operations);
        var unknown = callback("unreviewedRead"); var dispatch = callback("executeScript"); var read = callback("getTaskStatus");
        var hosts = callback("listHosts");
        when(reads.createBound(context)).thenReturn(new ToolCallback[]{hosts, unknown});
        when(operations.callbacks(context)).thenReturn(new ToolCallback[]{dispatch, read});
        var callbacks = engine.executionCallbacks(context, true);
        assertThat(Arrays.stream(callbacks).map(c -> c.getToolDefinition().name()))
                .containsExactly("listHosts", "delegateTask", "getTaskStatus");
        verify(dispatch, never()).call(anyString()); verify(unknown, never()).call(anyString());
    }

    @Test void planModeDoesNotLaunchAnAutomaticPlannerOrConfirmation() throws Exception {
        var engine = engine(); var context = planContext();
        var model = mock(ChatModel.class);
        var models = (ChatModelFactory) ReflectionTestUtils.getField(engine, "chatModelFactory");
        when(models.resolveModel(any(), any())).thenReturn(new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(model, "openai", "test-model"));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(
                new Generation(new AssistantMessage("Proposed plan only"))))));
        engine.setScopedToolAccess(mock(ScopedToolAccess.class));
        var request = new OrchestratorRequest();
        request.setSessionId("parent"); request.setUserId(7L); request.setSourceIp("ip");
        request.setToolContext(context); request.setExecutionMode(ChatExecutionMode.PLAN); request.setEnableTools(false);
        request.setHistory(List.of(new UserMessage("execute the pending plan")));
        var events = engine.process(request).collectList().block(Duration.ofSeconds(5));
        assertThat(events).anyMatch(event -> event.getType() == AgentEvent.Type.CONTENT);
        assertThat(events).extracting(AgentEvent::getType).doesNotContain(AgentEvent.Type.PLAN,
                AgentEvent.Type.PLAN_AWAIT_CONFIRMATION, AgentEvent.Type.TASK_CLASSIFIED);
        verify(model).stream(any(Prompt.class));
    }

    @Test void emptyPlanSelectionCannotFallBackToGlobalHostAccess() throws Exception {
        var engine = engine();
        engine.setScopedToolAccess(mock(ScopedToolAccess.class));
        var reads = mock(ScopedReadToolFactory.class); var operations = mock(ScopedOperationCallbacks.class);
        engine.setScopedReadTools(reads); engine.setWorkspaceOperations(operations);
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Hosts(new HostSelection(List.of())),
                ChatExecutionMode.PLAN);
        assertThat(Arrays.stream(engine.executionCallbacks(context, true)).map(c -> c.getToolDefinition().name()))
                .doesNotContain("executeScript", "getTaskStatus", "getTaskOutput");
        verifyNoInteractions(reads, operations, ReflectionTestUtils.getField(engine, "hostListTool"),
                ReflectionTestUtils.getField(engine, "scriptExecuteTool"));
    }

    @Test void requestCannotReplaceTrustedPlanContextWithBuild() throws Exception {
        var engine = engine(); var context = planContext();
        var request = new OrchestratorRequest(); request.setSessionId(context.sessionId());
        request.setUserId(context.userId()); request.setSourceIp(context.sourceIp());
        request.setToolContext(context); // default BUILD deliberately conflicts with the inherited ceiling
        var events = engine.process(request).collectList().block(Duration.ofSeconds(5));
        assertThat(events).anyMatch(event -> event.getType() == AgentEvent.Type.ERROR);
        verifyNoInteractions(ReflectionTestUtils.getField(engine, "chatModelFactory"));
    }
}
