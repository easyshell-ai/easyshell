package com.easyshell.server.ai.team.model;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.easyshell.server.ai.team.model.ModelResult.Status.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TeamModelAdapterTest {
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final ChatModel model = mock(ChatModel.class);
    private final TeamModelAdapter adapter = new DefaultTeamModelAdapter(models, new SensitiveDataFilter());

    @BeforeEach void setup() { when(models.getChatModel("fake", "model")).thenReturn(model); }

    @Test void noToolsOnlyServerRoleAndTextHistoryAndWholeAnswerMasking() {
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var options = (ToolCallingChatOptions) prompt.getOptions();
            assertThat(options.getInternalToolExecutionEnabled()).isFalse();
            assertThat(options.getToolCallbacks()).isEmpty();
            assertThat(options.getToolNames()).isEmpty();
            assertThat(options.getMaxTokens()).isEqualTo(4096);
            assertThat(prompt.getInstructions()).hasSize(3);
            assertThat(prompt.getInstructions().get(0)).isInstanceOf(SystemMessage.class);
            assertThat(prompt.getInstructions().get(1)).isInstanceOf(UserMessage.class);
            assertThat(prompt.getInstructions().get(2)).isInstanceOf(AssistantMessage.class);
            assertThat(prompt.getInstructions().toString()).doesNotContain("input-secret", "role-secret");
            return Flux.just(text("password="), text("split-secret"));
        });
        var result = adapter.generate(request(TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
        assertThat(result).isEqualTo(new ModelResult("password=***", SUCCESS, ModelResult.Usage.UNKNOWN, true));
        verify(model, times(1)).stream(any(Prompt.class));
    }

    @Test void anyModelToolRequestFailsWithoutPartialTextOrFallback() {
        var call = new AssistantMessage.ToolCall("id", "function", "delegateTask", "{\"token\":\"secret\"}");
        var toolResponse = new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("partial")
                .toolCalls(List.of(call)).build())));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text("earlier text"), toolResponse));
        var result = adapter.generate(request(TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
        assertThat(result).isEqualTo(new ModelResult("", TOOL_REQUEST_REJECTED, ModelResult.Usage.UNKNOWN, true));
        verify(model, times(1)).stream(any(Prompt.class));
        verify(models, times(1)).getChatModel("fake", "model");
    }

    @Test void inputAndOutputBudgetsAreFailuresNotTruncationOrSuccess() {
        var smallInput = new TeamModelAdapter.Limits(2, 1, 100, Duration.ofSeconds(1));
        assertThat(adapter.generate(request(smallInput), new OrchestrationRun()).status()).isEqualTo(BUDGET_EXCEEDED);
        verifyNoInteractions(model);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text("too long")));
        var smallOutput = new TeamModelAdapter.Limits(2, 1000, 1, Duration.ofSeconds(1));
        assertThat(adapter.generate(request(smallOutput), new OrchestrationRun())).isEqualTo(new ModelResult("", BUDGET_EXCEEDED, ModelResult.Usage.UNKNOWN, true));
    }

    @Test void providerDiagnosticsAreNotReturnedAndRunIsFailed() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.error(new IllegalStateException("token=provider-secret")));
        OrchestrationRun run = new OrchestrationRun();
        assertThat(adapter.generate(request(TeamModelAdapter.Limits.defaults()), run)).isEqualTo(new ModelResult("", FAILED, ModelResult.Usage.UNKNOWN, true));
        assertThat(run.isFailed()).isTrue();
    }

    @Test void absoluteTimeoutReturnsTypedStatusAndNoPartialAnswer() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(text("partial")), Flux.never()));
        var limits = new TeamModelAdapter.Limits(2, 1000, 100, Duration.ofMillis(50));
        assertThat(adapter.generate(request(limits), new OrchestrationRun())).isEqualTo(new ModelResult("", TIMED_OUT, ModelResult.Usage.UNKNOWN, true));
    }

    @Test void preCancelledRunSealsWithoutProviderCall() throws Exception {
        OrchestrationRun run = new OrchestrationRun();
        run.cancel();
        assertThat(adapter.generate(request(TeamModelAdapter.Limits.defaults()), run)).isEqualTo(ModelResult.empty(CANCELLED));
        run.quiescence().get(5, TimeUnit.SECONDS);
        verifyNoInteractions(models, model);
    }

    @Test void cancellationTracksLocalObserverButDoesNotPromiseProviderExit() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var observerExited = new java.util.concurrent.atomic.AtomicBoolean();
        ChatResponse chunk = mock(ChatResponse.class);
        when(chunk.getResult()).thenAnswer(invocation -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Observer deadline");
                return new Generation(new AssistantMessage("late answer"));
            } finally { observerExited.set(true); }
        });
        var upstream = java.util.concurrent.Executors.newSingleThreadExecutor();
        var caller = java.util.concurrent.Executors.newSingleThreadExecutor();
        var canceller = java.util.concurrent.Executors.newSingleThreadExecutor();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.create(sink -> upstream.execute(() -> sink.next(chunk))));
        OrchestrationRun run = new OrchestrationRun();
        try {
            var future = caller.submit(() -> adapter.generate(request(TeamModelAdapter.Limits.defaults()), run));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            CountDownLatch cancelObserved = new CountDownLatch(1);
            run.onCancel(cancelObserved::countDown);
            var cancellation = canceller.submit(run::cancel);
            assertThat(cancelObserved.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(run.isCancelled()).isTrue();
            assertThat(observerExited).isFalse();
            assertThat(run.quiescence()).isNotDone();
            release.countDown();
            cancellation.get(5, TimeUnit.SECONDS);
            assertThat(future.get(5, TimeUnit.SECONDS)).isEqualTo(new ModelResult("", CANCELLED, ModelResult.Usage.UNKNOWN, true));
            run.quiescence().get(5, TimeUnit.SECONDS);
            assertThat(observerExited).isTrue();
        } finally { release.countDown(); caller.shutdownNow(); upstream.shutdownNow(); canceller.shutdownNow(); }
    }

    @Test void onlyFactoryAndMaskerAreDependencies() {
        assertThat(DefaultTeamModelAdapter.class.getDeclaredFields())
                .filteredOn(field -> !java.lang.reflect.Modifier.isStatic(field.getModifiers()))
                .extracting(field -> field.getType().getSimpleName())
                .containsExactlyInAnyOrder("ChatModelFactory", "SensitiveDataFilter", "FixedModelFactory");
    }

    @Test void nativeProviderUsageIsReturnedWithoutSummingChunks() {
        var metadata = org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                .usage(new org.springframework.ai.chat.metadata.DefaultUsage(10, 4, 14, java.util.Map.of("provider", "fake"))).build();
        var response = new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))), metadata);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(response, response));
        var result = adapter.generate(request(TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
        assertThat(result.usage()).isEqualTo(new ModelResult.Usage(true, 10, 4, 14));
        assertThat(result.requestMayHaveBeenSent()).isTrue();
    }

    @Test void lengthFinishReasonOnTextOrMetadataOnlyChunkReturnsTruncatedWithUsage() {
        var usage = org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                .usage(new org.springframework.ai.chat.metadata.DefaultUsage(10, 4, 14, java.util.Map.of("provider", "fake"))).build();
        for (String content : List.of("partial", "")) {
            var response = new ChatResponse(List.of(generation(content, "lEnGtH")), usage);
            when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text("earlier"), response));
            assertThat(adapter.generate(request(TeamModelAdapter.Limits.defaults()), new OrchestrationRun()))
                    .isEqualTo(new ModelResult("", TRUNCATED, new ModelResult.Usage(true, 10, 4, 14), true));
        }
    }

    @Test void toolCallAfterLengthTakesPrecedence() {
        var call = new AssistantMessage.ToolCall("id", "function", "delegateTask", "{}");
        var tool = new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                .toolCalls(List.of(call)).build())));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(
                new ChatResponse(List.of(generation("partial", "LENGTH"))), tool));
        assertThat(adapter.generate(request(TeamModelAdapter.Limits.defaults()), new OrchestrationRun()))
                .isEqualTo(new ModelResult("", TOOL_REQUEST_REJECTED, ModelResult.Usage.UNKNOWN, true));
    }

    @Test void missingOrUnknownFinishReasonAndTokenCountDoNotImplyTruncation() {
        var usage = org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                .usage(new org.springframework.ai.chat.metadata.DefaultUsage(10, 4096, 4106, java.util.Map.of("provider", "fake"))).build();
        for (var generation : List.of(new Generation(new AssistantMessage("answer")), generation("answer", "unknown"))) {
            when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(generation), usage)));
            assertThat(adapter.generate(request(TeamModelAdapter.Limits.defaults()), new OrchestrationRun()))
                    .isEqualTo(new ModelResult("answer", SUCCESS, new ModelResult.Usage(true, 10, 4096, 4106), true));
        }
    }

    @Test void synthesizedZeroUsageRemainsUnknownWithNullCounts() {
        var metadata = org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                .usage(new org.springframework.ai.chat.metadata.DefaultUsage(0, 0)).build();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(
                List.of(new Generation(new AssistantMessage("answer"))), metadata)));
        var result = adapter.generate(request(TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
        assertThat(result.usage()).isEqualTo(ModelResult.Usage.UNKNOWN);
        assertThat(result.usage().totalTokens()).isNull();
    }

    @Test void emptyNativeMapIsNotEvidenceEvenWithNonzeroSyntheticCounts() {
        var metadata = org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                .usage(new org.springframework.ai.chat.metadata.DefaultUsage(10, 4, 14, java.util.Map.of())).build();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(
                List.of(new Generation(new AssistantMessage("answer"))), metadata)));
        var result = adapter.generate(request(TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
        assertThat(result.usage()).isEqualTo(ModelResult.Usage.UNKNOWN);
    }

    @Test void factoryFailureAndUnsupportedResponsesModeAreNotMarkedAsSent() {
        when(models.getChatModel("fake", "model")).thenThrow(new IllegalStateException("factory failure"));
        assertThat(adapter.generate(request(TeamModelAdapter.Limits.defaults()), new OrchestrationRun()).requestMayHaveBeenSent()).isFalse();
        var unsupported = new TeamModelAdapter.Request("github-copilot", "gpt-5.2", "Coordinator", List.of(),
                TeamModelAdapter.Limits.defaults(), 500);
        var result = adapter.generate(unsupported, new OrchestrationRun());
        assertThat(result.status()).isEqualTo(FAILED);
        assertThat(result.requestMayHaveBeenSent()).isFalse();
        verifyNoInteractions(model);
    }

    @Test void reasoningRequestUsesCompletionTokenOption() {
        when(models.getChatModel("openai", "o3-mini")).thenReturn(model);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            var options = (org.springframework.ai.openai.OpenAiChatOptions) invocation.getArgument(0, Prompt.class).getOptions();
            assertThat(options.getMaxCompletionTokens()).isEqualTo(700);
            assertThat(options.getMaxTokens()).isNull();
            assertThat(options.getInternalToolExecutionEnabled()).isFalse();
            return Flux.just(text("answer"));
        });
        var request = new TeamModelAdapter.Request("openai", "o3-mini", "Coordinator", List.of(),
                TeamModelAdapter.Limits.defaults(), 700);
        assertThat(adapter.generate(request, new OrchestrationRun()).status()).isEqualTo(SUCCESS);
    }

    private TeamModelAdapter.Request request(TeamModelAdapter.Limits limits) {
        return new TeamModelAdapter.Request("fake", "model", "Coordinator token=role-secret", List.of(
                new TeamModelAdapter.Turn(TeamModelAdapter.Role.USER, "password=input-secret"),
                new TeamModelAdapter.Turn(TeamModelAdapter.Role.ASSISTANT, "Previous answer")), limits);
    }
    private static ChatResponse text(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
    private static Generation generation(String text, String reason) {
        return new Generation(new AssistantMessage(text), org.springframework.ai.chat.metadata.ChatGenerationMetadata.builder()
                .finishReason(reason).build());
    }
}
