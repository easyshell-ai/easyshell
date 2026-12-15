package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.dto.AiModelSelection;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LongAgentExecutionTest {
    private OrchestratorEngine engine() throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var messages = new org.springframework.context.support.ResourceBundleMessageSource();
        messages.setBasename("messages/ai");
        messages.setDefaultEncoding("UTF-8");
        messages.setDefaultLocale(java.util.Locale.ENGLISH);
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> type == org.springframework.context.MessageSource.class ? messages : mock(type)).toArray());
        var config = (AgenticConfigService) ReflectionTestUtils.getField(engine, "agenticConfigService");
        when(config.getInt(anyString(), anyInt())).thenReturn(3);
        var delegate = new com.easyshell.server.ai.agent.DelegateTaskTool(mock(AgentDefinitionRepository.class),
                mock(com.easyshell.server.ai.agent.BackgroundTaskManager.class), engine,
                mock(com.easyshell.server.ai.service.ChatModelFactory.class));
        ReflectionTestUtils.setField(engine, "delegateTaskTool", delegate);
        ReflectionTestUtils.setField(engine, "getTaskResultTool", new com.easyshell.server.ai.agent.GetTaskResultTool(
                mock(com.easyshell.server.ai.agent.BackgroundTaskManager.class)));
        var questions = mock(com.easyshell.server.ai.service.AiChatQuestionService.class);
        when(questions.ask(any(), anyString(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any()))
                .thenReturn("{\"values\":[\"继续\"]}");
        ReflectionTestUtils.setField(engine, "questionService", questions);
        return engine;
    }

    private ToolCallback callback() {
        return callback("progress");
    }

    private ToolCallback callback(String name) {
        var callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name)
                .description("Complete another unit of work").inputSchema("{\"type\":\"object\"}").build());
        when(callback.call(anyString())).thenReturn("unit completed");
        return callback;
    }

    private ChatModel progressingModel(int tools, String result) {
        return progressingModel(tools, result, "progress");
    }

    private ChatModel progressingModel(int tools, String result, String toolName) {
        var model = mock(ChatModel.class);
        var round = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            int current = round.incrementAndGet();
            var output = current <= tools ? AssistantMessage.builder().content("").toolCalls(List.of(
                    new AssistantMessage.ToolCall("call-" + current, "function", toolName, "{}"))).build()
                    : new AssistantMessage(result);
            return Flux.just(new ChatResponse(List.of(new Generation(output))));
        });
        return model;
    }

    @Test void primaryContinuesBeyondLegacyIterationAndToolThresholds() throws Exception {
        var engine = engine();
        var model = progressingModel(105, "finished long task");
        var callback = callback();
        var request = new OrchestratorRequest();
        request.setSessionId("long");
        request.setMaxIterations(1);
        request.setMaxToolCalls(1);
        request.setRun(new OrchestrationRun());
        var sink = mock(FluxSink.class);
        request.getRun().call(() -> {
            ReflectionTestUtils.invokeMethod(engine, "executeAgenticLoop", model, new ToolCallback[]{callback},
                    Map.of("progress", callback), new ArrayList<>(List.of(new UserMessage("finish all units"))),
                    request, sink, new AtomicBoolean());
            return null;
        });
        assertThat(request.getResponseContent()).isEqualTo("finished long task");
        assertThat(request.getRun().isFailed()).isFalse();
        verify(callback, times(105)).call("{}");
        verify(model, times(106)).stream(any(Prompt.class));
        var config = (AgenticConfigService) ReflectionTestUtils.getField(engine, "agenticConfigService");
        verify(config, never()).getInt(eq("ai.orchestrator.max-iterations"), anyInt());
        verify(config, never()).getInt(eq("ai.orchestrator.max-tool-calls"), anyInt());
    }

    @Test void plannerContinuesBeyondLegacyDefinitionAndToolThresholds() throws Exception {
        var engine = engine();
        var definition = new AgentDefinition();
        definition.setName("planner");
        definition.setSystemPrompt("plan all units");
        definition.setMaxIterations(1);
        definition.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        var repository = (AgentDefinitionRepository) ReflectionTestUtils.getField(engine, "agentDefinitionRepository");
        var resolver = mock(com.easyshell.server.ai.agent.AgentExecutionResolver.class);
        when(resolver.delegation("planner", null)).thenReturn(definition);
        engine.setAgentExecutionResolver(resolver);
        var model = progressingModel(35, "```json\n{}\n```", "getTaskStatus");
        var models = (com.easyshell.server.ai.service.ChatModelFactory) ReflectionTestUtils.getField(engine, "chatModelFactory");
        when(models.resolveModel(null, null)).thenReturn(
                new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(model, "openai", "test-model"));
        var callback = callback("getTaskStatus");
        var request = new OrchestratorRequest();
        request.setRun(new OrchestrationRun());
        request.getRun().call(() -> ReflectionTestUtils.invokeMethod(engine, "generatePlan", null,
                new ToolCallback[]{callback}, List.of(new UserMessage("plan")), request,
                mock(FluxSink.class), new AtomicBoolean()));
        verify(callback, times(35)).call("{}");
        verify(model, times(36)).stream(any(Prompt.class));
    }

    @Test void childContinuesBeyondLegacyDefinitionAndToolThresholdsWithSameScope() throws Exception {
        var engine = engine();
        var definition = new AgentDefinition();
        definition.setName("expert");
        definition.setSystemPrompt("complete the task");
        definition.setMaxIterations(1);
        definition.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        var scope = new com.easyshell.server.ai.resource.ResourceScope("resource",
                com.easyshell.server.ai.resource.ResourceType.HOST, "host", 1, 7L, "ip",
                List.of(new com.easyshell.server.ai.resource.ResourceScope.HostTarget("host", 1)));
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(7L, "ip", "child",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Resource(scope));
        var factory = mock(com.easyshell.server.ai.tool.scope.ScopedReadToolFactory.class);
        var access = mock(com.easyshell.server.ai.tool.scope.ScopedToolAccess.class);
        engine.setScopedReadTools(factory);
        engine.setScopedToolAccess(access);
        var callback = callback();
        when(factory.createBound(context)).thenReturn(new ToolCallback[]{callback});
        var models = mock(com.easyshell.server.ai.service.ChatModelFactory.class);
        var model = progressingModel(35, "child completed");
        when(models.resolveModel(null, null)).thenReturn(new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(model, "openai", "test-model"));
        var lifetime = new OrchestrationRun();
        String result = lifetime.call(() -> engine.executeAsSubAgent(definition, "task", models, context, ignored -> {}));
        assertThat(result).isEqualTo("child completed");
        verify(callback, times(35)).call("{}");
        verify(model, times(36)).stream(any(Prompt.class));
        verify(access, atLeast(36)).requireBoundReadable(context);
    }

    @Test void unknownToolsFailWithDiagnosticInsteadOfSpinningForever() throws Exception {
        var engine = engine();
        var model = progressingModel(105, "unreachable");
        var request = new OrchestratorRequest();
        request.setSessionId("failed");
        request.setRun(new OrchestrationRun());
        var sink = mock(FluxSink.class);
        request.getRun().call(() -> {
            ReflectionTestUtils.invokeMethod(engine, "executeAgenticLoop", model, new ToolCallback[0], Map.of(),
                    new ArrayList<>(List.of(new UserMessage("task"))), request, sink, new AtomicBoolean());
            return null;
        });
        assertThat(request.getRun().isFailed()).isTrue();
        verify(model, times(3)).stream(any(Prompt.class));
        verify(sink).next(argThat(event -> event != null && ((AgentEvent) event).getType() == AgentEvent.Type.ERROR));
    }

    @Test void durableSteerReachesTheNextPromptAndPhaseBRuns() throws Exception {
        var engine = engine();
        var item = new com.easyshell.server.ai.service.ChatSteerService.SteerItem(
                7L, 70L, "steer with api_key=sk-abcdefghijklmnopqrstuvwxyz012345");
        var steers = new FakeSteers(item);
        ReflectionTestUtils.setField(engine, "chatSteers", steers);
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getInstructions()).anySatisfy(message ->
                    assertThat(message.getText()).contains("steer with api_key=***")
                            .doesNotContain("sk-abcdefghijklmnopqrstuvwxyz012345"));
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("done")))));
        });
        var request = new OrchestratorRequest();
        request.setSessionId("steer-session");
        request.setRun(new OrchestrationRun());
        var sink = mock(FluxSink.class);

        request.getRun().call(() -> {
            ReflectionTestUtils.invokeMethod(engine, "executeAgenticLoop", model, new ToolCallback[0], Map.of(),
                    new ArrayList<>(List.of(new UserMessage("start"))), request, sink, new AtomicBoolean());
            return null;
        });

        assertThat(steers.claims).isEqualTo(1);
        assertThat(steers.applied).containsExactly(item);
        verify(sink).next(argThat(event -> event != null
                && ((AgentEvent) event).getType() == AgentEvent.Type.STEER_APPLIED
                && Long.valueOf(70L).equals(((AgentEvent) event).getMessageId())));
    }

    @Test void phaseAFailureDoesNotFailTheModelTurn() throws Exception {
        var engine = engine();
        var item = new com.easyshell.server.ai.service.ChatSteerService.SteerItem(7L, 70L, "steer");
        var steers = new FakeSteers(item, new IllegalStateException("phase-a unavailable"));
        ReflectionTestUtils.setField(engine, "chatSteers", steers);
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(
                new ChatResponse(List.of(new Generation(new AssistantMessage("done"))))));
        var request = new OrchestratorRequest();
        request.setSessionId("steer-session");
        request.setRun(new OrchestrationRun());
        var sink = mock(FluxSink.class);

        request.getRun().call(() -> {
            ReflectionTestUtils.invokeMethod(engine, "executeAgenticLoop", model, new ToolCallback[0], Map.of(),
                    new ArrayList<>(List.of(new UserMessage("start"))), request, sink, new AtomicBoolean());
            return null;
        });

        assertThat(request.getRun().isFailed()).isFalse();
        assertThat(request.getResponseContent()).isEqualTo("done");
        assertThat(steers.claims).isEqualTo(1);
        verify(model).stream(any(Prompt.class));
    }

    @Test void delegatedChildNeverConsumesSessionSteers() throws Exception {
        var engine = engine();
        var steers = mock(com.easyshell.server.ai.service.ChatSteerService.class);
        ReflectionTestUtils.setField(engine, "chatSteers", steers);
        var definition = new AgentDefinition();
        definition.setName("expert");
        definition.setSystemPrompt("complete the delegated task");
        definition.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        var model = progressingModel(0, "child done");
        var models = (com.easyshell.server.ai.service.ChatModelFactory)
                ReflectionTestUtils.getField(engine, "chatModelFactory");
        when(models.resolveModel(null, null)).thenReturn(
                new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(model, "openai", "test-model"));
        var scope = new com.easyshell.server.ai.resource.ResourceScope("resource",
                com.easyshell.server.ai.resource.ResourceType.HOST, "host", 1, 7L, "ip",
                List.of(new com.easyshell.server.ai.resource.ResourceScope.HostTarget("host", 1)));
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(7L, "ip", "child",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Resource(scope));
        var factory = mock(com.easyshell.server.ai.tool.scope.ScopedReadToolFactory.class);
        var access = mock(com.easyshell.server.ai.tool.scope.ScopedToolAccess.class);
        var childCallback = callback();
        when(factory.createBound(context)).thenReturn(new ToolCallback[]{childCallback});
        engine.setScopedReadTools(factory);
        engine.setScopedToolAccess(access);

        String result = engine.executeAsSubAgent(definition, "task", models, context, ignored -> {});

        assertThat(result).isEqualTo("child done");
        verifyNoInteractions(steers);
        verify(model).stream(any(Prompt.class));
    }

    @Test void investigationPlannerUsesTheSelectedModelAndEffortWithThePlannerPrompt() throws Exception {
        var engine = engine();
        var resolver = mock(com.easyshell.server.ai.agent.AgentExecutionResolver.class);
        var planner = new AgentDefinition();
        planner.setName("expert");
        planner.setSystemPrompt("investigation planner");
        planner.setPermissions("[]");
        when(resolver.delegation("planner", null)).thenReturn(planner);
        engine.setAgentExecutionResolver(resolver);
        var selected = progressingModel(0, "No further steps");
        when(selected.getDefaultOptions()).thenReturn(org.springframework.ai.openai.OpenAiChatOptions.builder()
                .model("investigator").build());
        var request = new OrchestratorRequest();
        request.setSessionId("scan_1");
        request.setReasoningEffort("medium");
        request.setPlanModelOverride(new AiModelSelection("conn_local", "investigator", "medium"));
        request.setToolContext(new AiToolContext(7L, "ip", "scan_1", new AiToolContext.Global()));
        request.setRun(new OrchestrationRun());
        var override = new ChatModelFactory.ResolvedModel(selected, "conn_local", "investigator");

        request.getRun().call(() -> ReflectionTestUtils.invokeMethod(engine, "generatePlan", override,
                new ToolCallback[0], List.of(new UserMessage("plan")), request, mock(FluxSink.class), new AtomicBoolean()));

        var prompt = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(selected).stream(prompt.capture());
        assertThat(prompt.getValue().getInstructions().get(0).getText()).isEqualTo("investigation planner");
        var options = (org.springframework.ai.openai.OpenAiChatOptions) prompt.getValue().getOptions();
        assertThat(options.getReasoningEffort()).isEqualTo("medium");
        assertThat(options.getModel()).isEqualTo("investigator");
    }

    @Test void finalPlannerWithoutLegacyRowsUsesExpertSlotAndRecordsNativeUsage() throws Exception {
        var engine = engine();
        var settings = mock(com.easyshell.server.ai.agent.AgentDefinitionSettingsService.class);
        when(settings.resolve("expert")).thenReturn(new com.easyshell.server.ai.agent.AgentDefinitionCatalog.Slot(
                "expert", "Expert", "configured planner identity", "planner-provider", "planner-model", true, true));
        engine.setAgentExecutionResolver(new com.easyshell.server.ai.agent.AgentExecutionResolver(settings));
        var recorder = mock(com.easyshell.server.ai.usage.ActualUsageRecorder.class);
        engine.setActualUsageRecorder(recorder);
        var nativeUsage = mock(org.springframework.ai.chat.metadata.Usage.class);
        when(nativeUsage.getPromptTokens()).thenReturn(12);
        when(nativeUsage.getCompletionTokens()).thenReturn(7);
        when(nativeUsage.getTotalTokens()).thenReturn(19);
        when(nativeUsage.getNativeUsage()).thenReturn(Map.of("input_tokens", 12, "output_tokens", 7));
        var response = mock(ChatResponse.class, RETURNS_DEEP_STUBS);
        when(response.getMetadata().getUsage()).thenReturn(nativeUsage);
        var generation = new Generation(new AssistantMessage("```json\n{\"summary\":\"planned\",\"steps\":[{\"index\":1,\"agent\":\"operations\",\"description\":\"inspect\"}]}\n```"));
        when(response.getResult()).thenReturn(generation);
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getInstructions().get(0).getText()).isEqualTo("configured planner identity");
            return Flux.just(response);
        });
        var models = (com.easyshell.server.ai.service.ChatModelFactory) ReflectionTestUtils.getField(engine, "chatModelFactory");
        when(models.resolveModel("planner-provider", "planner-model")).thenReturn(new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(model, "planner-provider", "planner-model"));
        var request = new OrchestratorRequest();
        request.setSessionId("final-planner");
        request.setUserId(7L);
        request.setRun(new OrchestrationRun());
        request.setToolContext(new com.easyshell.server.ai.tool.scope.AiToolContext(7L, "ip", "final-planner",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Global()));
        var override = new ChatModelFactory.ResolvedModel(mock(ChatModel.class), "conn_main", "chat");
        ExecutionPlan plan = request.getRun().call(() -> ReflectionTestUtils.invokeMethod(engine, "generatePlan", override,
                new ToolCallback[0], List.of(new UserMessage("plan this task")), request, mock(FluxSink.class), new AtomicBoolean()));
        assertThat(plan).isNotNull();
        assertThat(plan.getSteps()).hasSize(1);
        var observations = org.mockito.ArgumentCaptor.forClass(com.easyshell.server.ai.usage.ActualUsageRecorder.Observation.class);
        verify(recorder, times(2)).record(observations.capture());
        var recorded = observations.getAllValues().get(1);
        assertThat(recorded.outcome()).isEqualTo(com.easyshell.server.ai.usage.ActualUsageRecorder.Outcome.REPORTED);
        assertThat(recorded.agentIdentityId()).isEqualTo("expert");
        assertThat(recorded.sessionId()).isEqualTo("final-planner");
        assertThat(recorded.provider()).isEqualTo("planner-provider");
        assertThat(recorded.model()).isEqualTo("planner-model");
        assertThat(recorded.inputTokens()).isEqualTo(12L);
        assertThat(recorded.outputTokens()).isEqualTo(7L);
        verifyNoInteractions((AgentDefinitionRepository) ReflectionTestUtils.getField(engine, "agentDefinitionRepository"));
        verify(settings).resolve("expert");
    }

    private static final class FakeSteers extends com.easyshell.server.ai.service.ChatSteerService {
        private final SteerItem item;
        private final RuntimeException claimFailure;
        private int claims;
        private List<SteerItem> applied = List.of();

        private FakeSteers(SteerItem item) {
            this(item, null);
        }

        private FakeSteers(SteerItem item, RuntimeException claimFailure) {
            super(null, null, null, null, null, null, new com.fasterxml.jackson.databind.ObjectMapper());
            this.item = item;
            this.claimFailure = claimFailure;
        }

        @Override public List<SteerItem> claimPending(String sessionId) {
            claims++;
            if (claimFailure != null) throw claimFailure;
            return List.of(item);
        }

        @Override public ClaimResult claimPending(
                String sessionId,
                java.util.function.Supplier<OrchestrationRun.SegmentSnapshot> preSteerSegment) {
            return new ClaimResult(null, claimPending(sessionId));
        }

        @Override public List<SteerItem> confirmDelivered(List<SteerItem> items) {
            applied = List.copyOf(items);
            return List.copyOf(items);
        }

        @Override public List<SteerItem> closeAndClaim(String sessionId) {
            return List.of();
        }

        @Override public ClaimResult closeAndClaim(
                String sessionId,
                java.util.function.Supplier<OrchestrationRun.SegmentSnapshot> preSteerSegment) {
            return new ClaimResult(null, closeAndClaim(sessionId));
        }
    }
}
