package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.adaptive.*;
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
        ReflectionTestUtils.setField(engine, "delegateTaskTool", new DelegateTaskTool(mock(AgentDefinitionRepository.class),
                mock(BackgroundTaskManager.class), engine, mock(ChatModelFactory.class)));
        ReflectionTestUtils.setField(engine, "getTaskResultTool", new GetTaskResultTool(mock(BackgroundTaskManager.class)));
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
                .containsExactly("listHosts", "delegateTask", "getTaskResult", "getTaskStatus");
        verify(dispatch, never()).call(anyString()); verify(unknown, never()).call(anyString());
    }

    @Test void planNeverExecutesInjectedPlanOrStartsConfirmation() throws Exception {
        var engine = engine(); var context = planContext();
        var model = mock(ChatModel.class);
        var models = (ChatModelFactory) ReflectionTestUtils.getField(engine, "chatModelFactory");
        when(models.resolveModel(any(), any())).thenReturn(new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(model, "openai", "test-model"));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(
                new Generation(new AssistantMessage("Proposed plan only"))))));
        var classifier = (TaskClassifier) ReflectionTestUtils.getField(engine, "taskClassifier");
        var prompts = (AdaptivePromptBuilder) ReflectionTestUtils.getField(engine, "adaptivePromptBuilder");
        var selector = (ToolSetSelector) ReflectionTestUtils.getField(engine, "toolSetSelector");
        var type = TaskType.values()[0];
        when(classifier.classify(anyString())).thenReturn(type);
        when(prompts.buildPrompt(eq(type), any(), any())).thenReturn("analyze");
        when(selector.selectTools(eq(type), any())).thenAnswer(call -> call.getArgument(1));
        engine.setScopedToolAccess(mock(ScopedToolAccess.class));
        var request = new OrchestratorRequest();
        request.setSessionId("parent"); request.setUserId(7L); request.setSourceIp("ip");
        request.setToolContext(context); request.setExecutionMode(ChatExecutionMode.PLAN); request.setEnableTools(false);
        request.setPlanConfirmed(true); request.setExecutionPlan(mock(ExecutionPlan.class));
        request.setHistory(List.of(new UserMessage("execute the pending plan")));
        var events = engine.process(request).collectList().block(Duration.ofSeconds(5));
        assertThat(events).anyMatch(event -> event.getType() == AgentEvent.Type.CONTENT);
        verifyNoInteractions(ReflectionTestUtils.getField(engine, "planExecutor"),
                ReflectionTestUtils.getField(engine, "planConfirmationManager"),
                ReflectionTestUtils.getField(engine, "sopRetriever"));
    }

    @Test void explicitEmptyPlanSelectionExposesNothingAndDoesNotResolveGlobalTools() throws Exception {
        var engine = engine();
        engine.setScopedToolAccess(mock(ScopedToolAccess.class));
        var reads = mock(ScopedReadToolFactory.class); var operations = mock(ScopedOperationCallbacks.class);
        engine.setScopedReadTools(reads); engine.setWorkspaceOperations(operations);
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Hosts(new HostSelection(List.of())),
                ChatExecutionMode.PLAN);
        assertThat(engine.executionCallbacks(context, true)).isEmpty();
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
        verifyNoInteractions(ReflectionTestUtils.getField(engine, "chatModelFactory"),
                ReflectionTestUtils.getField(engine, "planExecutor"), ReflectionTestUtils.getField(engine, "planConfirmationManager"));
    }
}
