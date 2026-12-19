package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.ModelReply;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.service.ChatModelFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.Disposable;

import java.lang.reflect.Constructor;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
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
    private OrchestratorEngine engine;
    private OrchestratorRequest request;

    @BeforeEach
    void setUp() throws Exception {
        Constructor<?> constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            args[i] = dependencies.computeIfAbsent(constructor.getParameterTypes()[i], type -> mock(type));
        }
        engine = (OrchestratorEngine) constructor.newInstance(args);
        ChatModel model = mock(ChatModel.class);
        dependencies.put(ChatModel.class, model);
        when(((ChatModelFactory) dependencies.get(ChatModelFactory.class)).resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "openai", "test-model"));
        request = new OrchestratorRequest();
        request.setSessionId("session");
        request.setUserId(1L);
        request.setEnableTools(false);
        request.setHistory(List.of(new UserMessage("execute")));
    }

    @Test
    void cancellationDisposesMainProviderAndRetainsPartialText() throws Exception {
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
            // This loop already has its model. A failed stream must not resolve a replacement.
            verifyNoInteractions(dependencies.get(ChatModelFactory.class));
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

    @Test
    void automaticDeepSeekInvestigationContinuesAfterReasoningAndReplaysItWithTheToolResult() {
        ChatModel model = (ChatModel) dependencies.get(ChatModel.class);
        request.setSessionId("opaque");
        request.setSourceIp("127.0.0.1");
        request.setOperationsStartup(true);
        request.setToolContext(new AiToolContext(1L, "127.0.0.1", "opaque", new AiToolContext.Global())
                .withLinks(new ChatSessionLinks(new ChatSessionLinks.Operations(1, 1L, 1, 2L, "run", null), null, false)));
        request.setReasoningEffort("high");
        when(model.getDefaultOptions()).thenReturn(org.springframework.ai.openai.OpenAiChatOptions.builder()
                .baseUrl("https://api.deepseek.com/v1").model("deepseek-v4-pro").build());
        when(model.stream(any(Prompt.class))).thenReturn(
                Flux.just(response(AssistantMessage.builder().reasoning(ReasoningPart.of("fixture-private")).build()),
                        response(AssistantMessage.builder().reasoning(ReasoningPart.of(" \nreasoning")).build()), toolResponse()),
                Flux.just(response(new AssistantMessage("finished"))));

        List<AgentEvent> events = runLoop(model);

        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).stream(prompts.capture());
        var initialOptions = (org.springframework.ai.openai.OpenAiChatOptions) prompts.getAllValues().get(0).getOptions();
        assertThat(initialOptions.getReasoningEffort()).isEqualTo("high");
        var next = prompts.getAllValues().get(1).getInstructions();
        var previous = (AssistantMessage) next.get(1);
        assertThat(previous.getReasoning()).extracting(ReasoningPart::text).containsExactly("fixture-private \nreasoning");
        assertThat(previous.getToolCalls()).hasSize(1);
        assertThat(next.get(2)).isInstanceOf(org.springframework.ai.chat.messages.ToolResponseMessage.class);
        var suspended = ContinuationPayload.message(previous).restoreAssistant();
        assertThat(suspended.getReasoning()).isEqualTo(previous.getReasoning());
        assertThat(suspended.getToolCalls()).isEqualTo(previous.getToolCalls());
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.MODEL_REASONING)
                .extracting(AgentEvent::getReasoningActive).containsExactly(true, false);
        assertThat(events).extracting(AgentEvent::getType)
                .containsSubsequence(AgentEvent.Type.MODEL_REASONING, AgentEvent.Type.MODEL_REASONING,
                        AgentEvent.Type.TOOL_RESULT, AgentEvent.Type.CONTENT)
                .doesNotContain(AgentEvent.Type.ERROR);
        assertThat(events.toString()).doesNotContain("fixture-private");
    }

    private List<AgentEvent> runLoop(ChatModel model) {
        request.setRun(new OrchestrationRun());
        ToolCallback callback = mock(ToolCallback.class);
        var definition = mock(org.springframework.ai.tool.definition.ToolDefinition.class);
        when(definition.name()).thenReturn("testTool");
        when(callback.getToolDefinition()).thenReturn(definition);
        when(callback.call(anyString())).thenReturn("ok");
        return LoopFixture.run(engine, request, model, "test", callback);
    }

    private static ChatResponse toolResponse() {
        return ModelReply.completed(AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("call", "function", "testTool", "{}"))).build());
    }

    private static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }

}
