package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.adaptive.AdaptivePromptBuilder;
import com.easyshell.server.ai.adaptive.TaskClassifier;
import com.easyshell.server.ai.adaptive.TaskType;
import com.easyshell.server.ai.adaptive.ToolSetSelector;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.learning.SopRetriever;
import com.easyshell.server.ai.model.entity.AiSopTemplate;
import com.easyshell.server.ai.service.ChatModelFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.Disposable;

import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrchestratorEngineConfirmationTest {
    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private final PlanConfirmationManager confirmations = new PlanConfirmationManager();
    private OrchestratorEngine engine;
    private PlanExecutor executor;
    private OrchestratorRequest request;

    @BeforeEach
    void setUp() throws Exception {
        Constructor<?> constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        dependencies.put(PlanConfirmationManager.class, confirmations);
        Object[] args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            args[i] = dependencies.computeIfAbsent(constructor.getParameterTypes()[i], type -> mock(type));
        }
        engine = (OrchestratorEngine) constructor.newInstance(args);
        ChatModel model = mock(ChatModel.class);
        dependencies.put(ChatModel.class, model);
        when(((ChatModelFactory) dependencies.get(ChatModelFactory.class)).resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "openai", "test-model"));
        executor = (PlanExecutor) dependencies.get(PlanExecutor.class);
        AgenticConfigService config = (AgenticConfigService) dependencies.get(AgenticConfigService.class);
        when(config.getBoolean(eq("ai.sop.enabled"), anyBoolean())).thenReturn(true);
        when(config.getInt(eq("ai.plan.confirmation-timeout"), anyInt())).thenReturn(1);
        when(((TaskClassifier) dependencies.get(TaskClassifier.class)).classify(anyString())).thenReturn(TaskType.EXECUTE);
        when(((AdaptivePromptBuilder) dependencies.get(AdaptivePromptBuilder.class)).buildPrompt(any(), nullable(String.class), nullable(String.class))).thenReturn("system");
        when(((ToolSetSelector) dependencies.get(ToolSetSelector.class)).selectTools(any(), any())).thenReturn(new ToolCallback[0]);
        AiSopTemplate sop = new AiSopTemplate();
        ExecutionPlan plan = ExecutionPlan.builder().requiresConfirmation(true)
                .steps(List.of(ExecutionPlan.PlanStep.builder().description("test").build())).build();
        SopRetriever retriever = (SopRetriever) dependencies.get(SopRetriever.class);
        when(retriever.findMatchingSop(anyString(), anyLong())).thenReturn(Optional.of(sop));
        when(retriever.sopToPlan(sop)).thenReturn(plan);
        request = new OrchestratorRequest();
        request.setSessionId("session");
        request.setUserId(1L);
        request.setEnableTools(false);
        request.setHistory(List.of(new UserMessage("execute")));
    }

    @Test
    void immediateApprovalExecutesOnceEvenWhenPlanningSkipped() {
        request.setSkipPlanning(true);
        List<AgentEvent> events = engine.process(request).doOnNext(event -> {
            if (event.getType() == AgentEvent.Type.PLAN_AWAIT_CONFIRMATION) confirmations.confirm("session", event.getPlanId(),1L);
        }).collectList().block(Duration.ofSeconds(5));
        assertThat(events).extracting(AgentEvent::getType).contains(AgentEvent.Type.PLAN, AgentEvent.Type.PLAN_CONFIRMED);
        verify(executor, times(1)).executePlan(any(), any(OrchestratorRequest.class), any(), any());
        verifyNoInteractions(dependencies.get(com.easyshell.server.ai.tool.WorkflowDraftTool.class));
    }

    @Test
    void rejectionNeverExecutesOrFallsBack() {
        engine.process(request).doOnNext(event -> {
            if (event.getType() == AgentEvent.Type.PLAN_AWAIT_CONFIRMATION) confirmations.reject("session", event.getPlanId(),1L);
        }).collectList().block(Duration.ofSeconds(5));
        verifyNoInteractions(executor);
        verifyNoInteractions(dependencies.get(org.springframework.ai.chat.model.ChatModel.class));
    }

    @Test
    void timeoutNeverExecutes() {
        List<AgentEvent> events = engine.process(request).collectList().block(Duration.ofSeconds(5));
        assertThat(events).extracting(AgentEvent::getType).contains(AgentEvent.Type.DONE);
        verifyNoInteractions(executor);
    }

    @Test
    void cancellationNeverExecutes() throws Exception {
        CountDownLatch awaiting = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> planId = new java.util.concurrent.atomic.AtomicReference<>();
        Disposable subscription = engine.process(request).subscribe(event -> {
            if (event.getType() == AgentEvent.Type.PLAN_AWAIT_CONFIRMATION) {
                planId.set(event.getPlanId());
                awaiting.countDown();
            }
        });
        assertThat(awaiting.await(5, TimeUnit.SECONDS)).isTrue();
        subscription.dispose();
        assertThat(confirmations.confirm("session", planId.get(),1L)).isFalse();
        verifyNoInteractions(executor);
    }

    @Test
    void cancellationDisposesMainProviderAndRetainsPartialText() throws Exception {
        when(((AgenticConfigService) dependencies.get(AgenticConfigService.class))
                .getBoolean(eq("ai.sop.enabled"), anyBoolean())).thenReturn(false);
        request.setSkipPlanning(true);
        request.setMaxIterations(1);
        CountDownLatch chunkSeen = new CountDownLatch(1);
        java.util.concurrent.CompletableFuture<Void> providerCancelled = new java.util.concurrent.CompletableFuture<>();
        ChatModel model = (ChatModel) dependencies.get(ChatModel.class);
        var chunk = new org.springframework.ai.chat.model.ChatResponse(List.of(
                new org.springframework.ai.chat.model.Generation(new org.springframework.ai.chat.messages.AssistantMessage("partial"))));
        when(model.stream(any(org.springframework.ai.chat.prompt.Prompt.class))).thenReturn(
                reactor.core.publisher.Flux.concat(reactor.core.publisher.Flux.just(chunk), reactor.core.publisher.Flux.never())
                        .doOnCancel(() -> providerCancelled.complete(null)));
        OrchestrationRun run = new OrchestrationRun();
        Disposable subscription = engine.process(request, run).subscribe(event -> {
            if (event.getType() == AgentEvent.Type.CONTENT) chunkSeen.countDown();
        });
        assertThat(chunkSeen.await(5, TimeUnit.SECONDS)).isTrue();
        subscription.dispose();
        providerCancelled.get(5, TimeUnit.SECONDS);
        run.quiescence().get(5, TimeUnit.SECONDS);
        assertThat(run.response()).isEqualTo("partial");
        verify(model, times(1)).stream(any(org.springframework.ai.chat.prompt.Prompt.class));
    }

    @Test
    void partialStreamFailureDoesNotRetryOrLeakProviderError() {
        ChatModel model = (ChatModel) dependencies.get(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.concat(
                Flux.just(response(new AssistantMessage("partial"))),
                Flux.error(org.springframework.web.reactive.function.client.WebClientResponseException.create(
                        401, "Unauthorized", org.springframework.http.HttpHeaders.EMPTY,
                        "provider-secret-body".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        java.nio.charset.StandardCharsets.UTF_8))));
        Logger logger = (Logger) LoggerFactory.getLogger(OrchestratorEngine.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            List<AgentEvent> events = runLoop(model);
            assertThat(events).extracting(AgentEvent::getType).contains(AgentEvent.Type.CONTENT, AgentEvent.Type.ERROR);
            assertThat(events.toString()).doesNotContain("provider-secret-body");
            assertThat(logs.list).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain("provider-secret-body");
                assertThat(event.getThrowableProxy()).isNull();
            });
            verify(model, times(1)).stream(any(Prompt.class));
            verifyNoInteractions(dependencies.get(com.easyshell.server.ai.service.CopilotAuthService.class));
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void laterIterationFailureDoesNotResend() {
        ChatModel model = (ChatModel) dependencies.get(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(toolResponse()),
                Flux.error(new IllegalStateException("provider-secret-body")));
        List<AgentEvent> events = runLoop(model);
        assertThat(events).extracting(AgentEvent::getType).contains(AgentEvent.Type.ERROR);
        assertThat(events.toString()).doesNotContain("provider-secret-body");
        verify(model, times(2)).stream(any(Prompt.class));
    }

    @Test
    void successfulToolLoopStillContinues() {
        ChatModel model = (ChatModel) dependencies.get(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(toolResponse()),
                Flux.just(response(new AssistantMessage("finished"))));
        List<AgentEvent> events = runLoop(model);
        assertThat(events).extracting(AgentEvent::getType).contains(AgentEvent.Type.TOOL_RESULT, AgentEvent.Type.CONTENT, AgentEvent.Type.DONE)
                .doesNotContain(AgentEvent.Type.ERROR);
        verify(model, times(2)).stream(any(Prompt.class));
    }

    private List<AgentEvent> runLoop(ChatModel model) {
        request.setRun(new OrchestrationRun());
        request.setMaxIterations(4);
        request.setMaxToolCalls(4);
        request.setMaxConsecutiveErrors(3);
        ToolCallback callback = mock(ToolCallback.class);
        var definition = mock(org.springframework.ai.tool.definition.ToolDefinition.class);
        when(definition.name()).thenReturn("testTool");
        when(callback.getToolDefinition()).thenReturn(definition);
        when(callback.call(anyString())).thenReturn("ok");
        return Flux.<AgentEvent>create(sink -> ReflectionTestUtils.invokeMethod(engine, "executeAgenticLoop",
                model, new ToolCallback[]{callback}, Map.of("testTool", callback),
                new ArrayList<>(List.of(new UserMessage("test"))), request, sink, new AtomicBoolean()))
                .collectList().block(Duration.ofSeconds(5));
    }

    private static ChatResponse toolResponse() {
        return response(AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("call", "function", "testTool", "{}"))).build());
    }

    private static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }

    @Test
    void twoSubscriptionsExecuteDistinctCopiesOfSamePlan() throws Exception {
        request.setExecutionPlan(ExecutionPlan.builder().steps(new java.util.ArrayList<>(List.of(
                ExecutionPlan.PlanStep.builder().index(0).description("original").build()))).build());
        request.setSkipPlanning(true);
        request.setPlanConfirmed(true);
        java.util.List<ExecutionPlan> observed = new java.util.concurrent.CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            ExecutionPlan plan = invocation.getArgument(0);
            assertThat(plan.getSteps().get(0).getDescription()).isEqualTo("original");
            plan.getSteps().get(0).setDescription("mutated");
            observed.add(plan);
            return null;
        }).when(executor).executePlan(any(), any(), any(), any());
        var stream = engine.process(request);
        stream.collectList().block(Duration.ofSeconds(5));
        stream.collectList().block(Duration.ofSeconds(5));
        assertThat(observed).hasSize(2);
        assertThat(observed.get(0)).isNotSameAs(observed.get(1));
        assertThat(request.getExecutionPlan().getSteps().get(0).getDescription()).isEqualTo("original");
    }
}
