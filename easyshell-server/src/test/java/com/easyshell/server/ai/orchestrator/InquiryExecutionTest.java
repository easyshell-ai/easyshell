package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.assistant.AssistantTools;
import com.easyshell.server.ai.capability.SessionToolBindings;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ChatSteerService;
import com.easyshell.server.ai.usage.ActualUsageRecorder;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class InquiryExecutionTest {
    private static final String CONVERSATION = "inq_" + "b".repeat(48);
    private static final String RUN = UUID.randomUUID().toString();
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final ChatModel model = mock(ChatModel.class);
    private final ActualUsageRecorder usage = mock(ActualUsageRecorder.class);
    private final ChatSteerService steers = mock(ChatSteerService.class);
    private final AiIterationMessageRepository iterations = mock(AiIterationMessageRepository.class);
    private final AssistantTools assistant = mock(AssistantTools.class);
    private final SessionToolBindings bindings = mock(SessionToolBindings.class);
    private OrchestratorEngine engine;
    private InquiryExecution execution;

    @BeforeEach void setup() throws Exception {
        var dependencies = Map.of(ChatModelFactory.class, models, ChatSteerService.class, steers,
                AiIterationMessageRepository.class, iterations);
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(dependencies::get).toArray());
        engine.setActualUsageRecorder(usage);
        ReflectionTestUtils.setField(engine, "assistantTools", assistant);
        ReflectionTestUtils.setField(engine, "sessionToolBindings", bindings);
        when(models.resolveModel("provider", "frozen"))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "provider", "frozen"));
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("frozen").build());
        execution = new InquiryExecution(engine);
    }

    @AfterEach void cleanup() {
        engine.shutdownWorkers();
        verifyNoInteractions(assistant, bindings, steers, iterations);
    }

    private String answer(List<Message> history, Runnable guard) {
        return execution.answer(CONVERSATION, RUN, 9L, "provider", "frozen", "high", "risk=high",
                history, "@knowledge:kb_main explain", guard);
    }

    private static ChatResponse text(String value) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(value))));
    }

    @Test void onlyPrivatePairsAndEvidenceReachTheFrozenModelBetweenAdmissionAndQuiescence() {
        var guard = mock(Runnable.class);
        var lifetime = new AtomicReference<OrchestrationRun>();
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            lifetime.set(OrchestrationRun.current());
            return Flux.just(text("one"), text(" answer"));
        });
        var first = UserMessage.builder().text("first").metadata(Map.of("source", "discard")).build();
        var reply = AssistantMessage.builder().content("earlier").reasoning(ReasoningPart.of("hidden")).build();
        assertThat(answer(List.of(first, reply, new UserMessage("next"), new AssistantMessage("second")), guard))
                .isEqualTo("one answer");
        var run = lifetime.get();
        assertThat(run.sessionId()).isEqualTo(CONVERSATION);
        assertThat(run.runId()).isEqualTo(RUN);
        assertThat(run.executionMode()).isEqualTo(ChatExecutionMode.PLAN);
        assertThat(run.hasEventEmitter()).isFalse();
        assertThat(run.quiescence()).isCompleted();

        var order = inOrder(usage, guard, model);
        order.verify(usage).record(argThat(o -> o.outcome() == ActualUsageRecorder.Outcome.RUNNING
                && CONVERSATION.equals(o.sessionId()) && o.agentIdentityId() == null));
        order.verify(guard).run();
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        order.verify(model).stream(prompt.capture());
        order.verify(usage).record(argThat(o -> o.outcome() == ActualUsageRecorder.Outcome.UNKNOWN));
        order.verify(guard).run();
        var messages = prompt.getValue().getInstructions();
        assertThat(messages).hasSize(6);
        assertThat(messages.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(messages.get(0).getText()).doesNotContain("risk=high", "@knowledge:");
        assertThat(messages.subList(1, 6)).extracting(Message::getText).containsExactly("first", "earlier", "next",
                "second", "Pending approval (data):\nrisk=high\n\nOperator question:\n@knowledge:kb_main explain");
        assertThat(messages.get(1).getMetadata()).doesNotContainKey("source");
        assertThat(((AssistantMessage) messages.get(2)).getReasoning()).isEmpty();
        var options = (OpenAiChatOptions) prompt.getValue().getOptions();
        assertThat(options.getModel()).isEqualTo("frozen");
        assertThat(options.getReasoningEffort()).isEqualTo("high");
        assertThat(options.getToolCallbacks()).isNullOrEmpty();
        assertThat(options.getMaxRetries()).isZero();
        assertThat(options.getTimeout()).isEqualTo(Duration.ofSeconds(90));
    }

    @Test void channelTextIsLiteralAndCannotSelectResourcesOrAcceptSteers() {
        when(models.resolveModel(null, null)).thenReturn(new ChatModelFactory.ResolvedModel(model, "provider", "frozen"));
        String message = "@knowledge:kb_main @mcp:connector";
        var guard = mock(Runnable.class);
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            var prompt = call.getArgument(0, Prompt.class);
            assertThat(prompt.getInstructions()).hasSize(2);
            assertThat(prompt.getUserMessage().getText()).isEqualTo(message);
            assertThat(((OpenAiChatOptions) prompt.getOptions()).getToolCallbacks()).isNullOrEmpty();
            assertThat(OrchestrationRun.current().hasEventEmitter()).isFalse();
            return Flux.just(text("private answer"));
        });
        assertThat(execution.channel(RUN, 9L, message, guard)).isEqualTo("private answer");
        verify(guard, times(2)).run();
        verify(model).stream(any(Prompt.class));
    }

    @Test void revocationDuringUsageAdmissionPreventsDispatch() {
        var revoked = new AtomicBoolean();
        doAnswer(call -> {
            revoked.set(true);
            return null;
        }).when(usage).record(any());
        var changed = BusinessException.coded(409, "OPS_INQUIRY_CHANGED");
        assertThatThrownBy(() -> answer(List.of(), () -> {
            if (revoked.get()) throw changed;
        })).isSameAs(changed);
        verify(model, never()).stream(any(Prompt.class));
    }

    @Test void cancellationWhileGuardRunsCannotDispatchAfterTheGuardReturns() {
        assertThatThrownBy(() -> answer(List.of(), () -> OrchestrationRun.current().cancel()))
                .isInstanceOf(RuntimeException.class);
        verify(usage).record(argThat(o -> o.outcome() == ActualUsageRecorder.Outcome.RUNNING));
        verify(model, never()).stream(any(Prompt.class));
    }

    @Test void revocationAtQuiescenceWithholdsTheEntireReply() {
        var lifetime = new AtomicReference<OrchestrationRun>();
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            lifetime.set(OrchestrationRun.current());
            return Flux.just(text("stale"));
        });
        var changed = BusinessException.coded(409, "OPS_INQUIRY_CHANGED");
        assertThatThrownBy(() -> answer(List.of(), () -> {
            if (lifetime.get() != null && lifetime.get().quiescence().isDone()) throw changed;
        })).isSameAs(changed);
        verify(model).stream(any(Prompt.class));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void noProviderOrModelFallback(boolean provider) {
        when(models.resolveModel("provider", "frozen")).thenReturn(new ChatModelFactory.ResolvedModel(model,
                provider ? "replacement" : "provider", provider ? "frozen" : "replacement"));
        assertThatThrownBy(() -> answer(List.of(), () -> {})).isInstanceOf(BusinessException.class);
        verifyNoInteractions(usage);
        verify(model, never()).stream(any(Prompt.class));
    }

    @Test void rejectsInheritedCallbacksAndMismatchedModelOptionsBeforeAdmission() {
        var inherited = OpenAiChatOptions.builder().model("frozen").toolCallbacks(List.of(mock(ToolCallback.class))).build();
        when(model.getDefaultOptions()).thenReturn(inherited);
        assertThatThrownBy(() -> answer(List.of(), () -> {})).isInstanceOf(IllegalStateException.class);
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("other").build());
        assertThatThrownBy(() -> answer(List.of(), () -> {})).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(usage);
        verify(model, never()).stream(any(Prompt.class));
    }

    private static AssistantMessage toolCall() {
        return AssistantMessage.builder().content("partial").toolCalls(List.of(
                new AssistantMessage.ToolCall("id", "function", "prepareOpsPlan", "{}"))).build();
    }

    @Test void rejectsUnpairedOrPrivilegedHistoryWithoutResolvingAModel() {
        var question = new UserMessage("prior");
        assertThatThrownBy(() -> answer(List.of(question), () -> {})).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> answer(List.of(question, toolCall()), () -> {})).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> answer(List.of(new SystemMessage("policy"), new AssistantMessage("reply")), () -> {}))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(models, usage);
    }

    static Stream<Flux<ChatResponse>> unusable() {
        var truncated = ChatGenerationMetadata.builder().finishReasonCategory(FinishReasonCategory.TRUNCATED).build();
        return Stream.of(Flux.empty(), Flux.just(text(" ")), Flux.just(text("partial"), text("x".repeat(8000))),
                Flux.just(text("partial"), new ChatResponse(List.of(new Generation(toolCall())))),
                Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("partial"), truncated)))),
                Flux.just(text("partial")).concatWith(Flux.error(new IllegalStateException("provider failure"))));
    }

    @ParameterizedTest @MethodSource("unusable")
    void noRetryOrPartialAnswer(Flux<ChatResponse> stream) {
        when(model.stream(any(Prompt.class))).thenReturn(stream);
        assertThatThrownBy(() -> answer(List.of(), () -> {})).isInstanceOf(RuntimeException.class);
        verify(model).stream(any(Prompt.class));
    }
}
