package com.easyshell.server.ai.resourcechat;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.*;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BoundResourceChatRunnerTest {
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final ChatModel model = mock(ChatModel.class);
    private final AgentRepository hosts = mock(AgentRepository.class);
    private final AgentTagRepository hostTags = mock(AgentTagRepository.class);
    private final TagRepository tags = mock(TagRepository.class);
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private final ScopeRevalidator revalidator = mock(ScopeRevalidator.class);
    private final ResourceScope scope = new ResourceScope("ra", ResourceType.HOST, "h1", 1, 7L, "ip",
            List.of(new ResourceScope.HostTarget("h1", 1)));
    private final AiToolContext context = new AiToolContext(7L, "ip", "session", new AiToolContext.Resource(scope));
    private DefaultBoundResourceChatRunner runner;

    @BeforeEach void setup() {
        when(revalidator.revalidateReadScope(scope)).thenReturn(scope);
        var access = new ScopedToolAccess(mock(LiteUserAccess.class), revalidator);
        var filter = new SensitiveDataFilter();
        var factory = new ScopedReadToolFactory(access, hosts, hostTags, tags, clusters,
                new com.fasterxml.jackson.databind.ObjectMapper(), filter);
        runner = new DefaultBoundResourceChatRunner(models, factory, access, filter);
        when(models.getChatModel("fake", "model")).thenReturn(model);
        Agent host = new Agent();
        host.setId("h1");
        host.setHostname("password=inventory-secret");
        when(hosts.findById("h1")).thenReturn(Optional.of(host));
    }

    @Test void actualFactoryIsOnlyToolSourceAndUnknownExecutionNeverFallsBack() {
        AtomicInteger round = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var options = (ToolCallingChatOptions) prompt.getOptions();
            assertThat(options.getInternalToolExecutionEnabled()).isFalse();
            assertThat(options.getToolCallbacks()).extracting(callback -> callback.getToolDefinition().name())
                    .containsExactlyInAnyOrder("listHosts", "listHostsByStatus", "getHostTags", "getDashboardStats");
            return round.getAndIncrement() == 0
                    ? Flux.just(calls(call("1", "scriptExecute", "{}"), call("2", "delegateTask", "{}")))
                    : Flux.just(text("Read only"));
        });
        var events = runner.collect(request(true, 8, 12), new OrchestrationRun());
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .extracting(AgentEvent::getToolResult).containsOnly("Tool unavailable in bound resource chat");
        verifyNoInteractions(hosts, hostTags, tags, clusters);
        verify(models).getChatModel("fake", "model");
    }

    @Test void outOfScopeReadIsRejectedByRealCallbackWithoutRepositoryAccess() {
        when(model.stream(any(Prompt.class))).thenReturn(
                Flux.just(calls(call("1", "getHostTags", "{\"agentId\":\"other\"}"))), Flux.just(text("Denied")));
        var events = runner.collect(request(true, 8, 12), new OrchestrationRun());
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .extracting(AgentEvent::getToolResult).containsExactly("Resource read unavailable");
        verifyNoInteractions(hosts, hostTags, tags, clusters);
    }

    @Test void splitContentArgumentsResultsHistoryAndRunResponseAreMasked() {
        AtomicInteger round = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            assertThat(prompt.getInstructions().toString()).doesNotContain("history-secret", "argument-secret", "inventory-secret");
            return round.getAndIncrement() == 0
                    ? Flux.just(text("password="), text("content-secret"),
                    calls(call("1", "listHosts", "{\"password\":\"argument-secret\"}")))
                    : Flux.just(text("Complete"));
        });
        OrchestrationRun run = new OrchestrationRun();
        var events = runner.collect(request(true, 8, 12), run);
        assertThat(events.toString()).doesNotContain("content-secret", "argument-secret", "inventory-secret");
        assertThat(run.response()).isEqualTo("password=***");
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_CALL)
                .allSatisfy(event -> assertThat(event.getMetadata().get("callId")).isNotBlank().isNotEqualTo("1"));
        verify(hosts).findById("h1");
        verify(hosts, never()).findAll();
    }

    @Test void toolAndIterationBudgetsStopFurtherWork() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(calls(
                call("1", "listHosts", "{}"), call("2", "listHosts", "{}"))));
        OrchestrationRun run = new OrchestrationRun();
        var events = runner.collect(request(true, 1, 1), run);
        verify(hosts, times(1)).findById("h1");
        verify(model, times(1)).stream(any(Prompt.class));
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.ERROR)
                .extracting(AgentEvent::getContent).containsExactly("Bound resource chat budget reached");
        assertThat(run.isFailed()).isTrue();
        var displayCalls = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_CALL).toList();
        var displayResults = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_RESULT).toList();
        assertThat(displayCalls).hasSize(1);
        assertThat(displayResults).hasSize(1);
        assertThat(displayResults.get(0).getMetadata()).isEqualTo(displayCalls.get(0).getMetadata());
    }

    @Test void reusedProviderIdAcrossRoundsHasDistinctDisplayIdsAndUnchangedProtocolPairs() {
        AtomicInteger round = new AtomicInteger();
        String providerId = "password=provider-identity";
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            int current = round.getAndIncrement();
            Prompt prompt = invocation.getArgument(0);
            if (current > 0) {
                var instructions = prompt.getInstructions();
                AssistantMessage assistant = (AssistantMessage) instructions.get(instructions.size() - 2);
                ToolResponseMessage response = (ToolResponseMessage) instructions.get(instructions.size() - 1);
                assertThat(assistant.getToolCalls()).singleElement().satisfies(call -> assertThat(call.id()).isEqualTo(providerId));
                assertThat(response.getResponses()).singleElement().satisfies(result -> assertThat(result.id()).isEqualTo(providerId));
            }
            return current < 2 ? Flux.just(calls(call(providerId, "listHosts", "{}"))) : Flux.just(text("Complete"));
        });
        var events = runner.collect(request(true, 8, 12), new OrchestrationRun());
        var displayCalls = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_CALL).toList();
        var displayResults = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_RESULT).toList();
        assertThat(displayCalls).hasSize(2);
        assertThat(displayResults).hasSize(2);
        assertThat(displayCalls).extracting(event -> event.getMetadata().get("callId")).doesNotHaveDuplicates();
        for (int i = 0; i < 2; i++) {
            assertThat(displayCalls.get(i).getMetadata()).isEqualTo(displayResults.get(i).getMetadata());
        }
        assertThat(events.toString()).doesNotContain(providerId);
        verify(model, times(3)).stream(any(Prompt.class));
    }

    @Test void disabledToolsStillValidateScopeAndRejectModelRequestedTools() {
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            assertThat(((ToolCallingChatOptions) invocation.getArgument(0, Prompt.class).getOptions()).getToolCallbacks()).isEmpty();
            return Flux.just(calls(call("1", "listHosts", "{}")));
        });
        runner.collect(request(false, 1, 1), new OrchestrationRun());
        verify(revalidator, atLeast(3)).revalidateReadScope(scope);
        verifyNoInteractions(hosts);
    }

    @Test void scopeChangeBeforeModelOutputReleasePreventsContent() {
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> Flux.just(text("must not escape"))
                .doOnComplete(() -> when(revalidator.revalidateReadScope(scope)).thenThrow(new IllegalStateException("secret"))));
        var events = runner.collect(request(true, 8, 12), new OrchestrationRun());
        assertThat(events).noneMatch(event -> event.getType() == AgentEvent.Type.CONTENT);
        assertThat(events.toString()).doesNotContain("secret", "must not escape");
    }

    @Test void cancellationStopsModelAndPreventsToolAdmission() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.defer(() -> {
            entered.countDown();
            return Flux.never();
        }));
        OrchestrationRun run = new OrchestrationRun();
        var subscription = runner.stream(request(true, 8, 12), run).subscribe();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            run.quiescence().get(5, TimeUnit.SECONDS);
            assertThat(run.isCancelled()).isTrue();
            assertThat(run.response()).isEmpty();
            verifyNoInteractions(hosts);
        } finally { subscription.dispose(); }
    }

    @Test void cancellationKeepsRunAliveUntilAdmittedReadExitsAndSkipsNextCall() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(hosts.findById("h1")).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Test read deadline");
            Agent host = new Agent();
            host.setId("h1");
            return Optional.of(host);
        });
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(calls(
                call("1", "listHosts", "{}"), call("2", "listHosts", "{}"))));
        OrchestrationRun run = new OrchestrationRun();
        var subscription = runner.stream(request(true, 8, 12), run).subscribe();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            assertThat(run.quiescence()).isNotDone();
            release.countDown();
            run.quiescence().get(5, TimeUnit.SECONDS);
            verify(hosts, times(1)).findById("h1");
            verify(model, times(1)).stream(any(Prompt.class));
        } finally { release.countDown(); subscription.dispose(); }
    }

    @Test void oversizedModelRoundReleasesNoPartialContentAndDoesNotDispatch() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text("x".repeat(32_001)),
                calls(call("1", "listHosts", "{}"))));
        OrchestrationRun run = new OrchestrationRun();
        var events = runner.collect(request(true, 8, 12), run);
        assertThat(events).noneMatch(event -> event.getType() == AgentEvent.Type.CONTENT);
        assertThat(run.response()).isEmpty();
        assertThat(run.isFailed()).isTrue();
        verifyNoInteractions(hosts);
    }

    @Test void failedActorOrScopeRejectsEvenWithoutToolsBeforeModelAdmission() {
        when(revalidator.revalidateReadScope(scope)).thenThrow(new IllegalStateException("revoked"));
        var events = runner.collect(request(false, 8, 12), new OrchestrationRun());
        assertThat(events).singleElement().satisfies(event -> assertThat(event.getType()).isEqualTo(AgentEvent.Type.ERROR));
        verifyNoInteractions(models, model, hosts);
    }

    @Test void runnerHasNoDependenciesOnGlobalExecutionServices() {
        assertThat(DefaultBoundResourceChatRunner.class.getDeclaredFields())
                .filteredOn(field -> !java.lang.reflect.Modifier.isStatic(field.getModifiers()))
                .extracting(field -> field.getType().getSimpleName())
                .containsExactlyInAnyOrder("ChatModelFactory", "ScopedReadToolFactory", "ScopedToolAccess", "SensitiveDataFilter");
    }

    @Test void modelErrorsLogOnlyFixedStageAndType() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(DefaultBoundResourceChatRunner.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            when(model.stream(any(Prompt.class))).thenReturn(Flux.error(new IllegalStateException("password=provider-secret")));
            var events = runner.collect(request(true, 8, 12), new OrchestrationRun());
            assertThat(events.toString()).doesNotContain("provider-secret");
            assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.ERROR)
                    .extracting(AgentEvent::getContent).containsExactly("Bound resource chat failed");
            assertThat(logs.list).singleElement().satisfies(event -> {
                assertThat(event.getFormattedMessage()).isEqualTo("BOUND_RESOURCE_CHAT_FAILURE stage=MODEL_STREAM type=ILLEGAL_STATE");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test void toolReadErrorsLogOnlyFixedStageAndUnknownType() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(DefaultBoundResourceChatRunner.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            when(hosts.findById("h1")).thenThrow(new RuntimeException("password=repository-secret"));
            when(model.stream(any(Prompt.class))).thenReturn(
                    Flux.just(calls(call("1", "listHosts", "{}"))), Flux.just(text("Done")));
            var events = runner.collect(request(true, 8, 12), new OrchestrationRun());
            assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                    .extracting(AgentEvent::getToolResult).containsExactly("Resource read unavailable");
            assertThat(logs.list).singleElement().satisfies(event -> {
                assertThat(event.getFormattedMessage()).isEqualTo("BOUND_RESOURCE_CHAT_FAILURE stage=TOOL_READ type=OTHER");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test void wholeResponseMasksSecretsAcrossToolRoundsAndEmitsOnlyOnce() {
        when(model.stream(any(Prompt.class))).thenReturn(
                Flux.just(text("password="), calls(call("1", "listHosts", "{}"))),
                Flux.just(text("actual-secret")));
        OrchestrationRun run = new OrchestrationRun();
        var events = runner.collect(request(true, 8, 12), run);
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.CONTENT)
                .extracting(AgentEvent::getContent).containsExactly("password=***");
        assertThat(events.toString()).doesNotContain("actual-secret");
        assertThat(run.response()).isEqualTo("password=***");
    }

    @Test void preCancelledRunIsSealedWithoutStartingAnything() throws Exception {
        OrchestrationRun run = new OrchestrationRun();
        run.cancel();
        assertThat(runner.collect(request(true, 8, 12), run)).isEmpty();
        run.quiescence().get(5, TimeUnit.SECONDS);
        verifyNoInteractions(models, model, revalidator, hosts);
    }

    @Test void oversizedToolResultFailsAndNeverReportsDoneOrStartsAnotherModelRound() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(calls(call("1", "listHosts", "{}"))));
        var limits = new BoundResourceChatRunner.Limits(8, 12, 3, 32_000, 8_000, 1, 64_000, Duration.ofSeconds(5));
        var request = new BoundResourceChatRunner.Request(context, "fake", "model", List.of(new UserMessage("hi")), true, limits);
        OrchestrationRun run = new OrchestrationRun();
        var events = runner.collect(request, run);
        assertThat(events).noneMatch(event -> event.getType() == AgentEvent.Type.DONE);
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.ERROR)
                .extracting(AgentEvent::getContent).containsExactly("Bound resource chat budget reached");
        assertThat(run.isFailed()).isTrue();
        verify(model, times(1)).stream(any(Prompt.class));
    }

    @Test void cancellationWaitsForAlreadyEnteredAsynchronousLocalModelObserver() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ChatResponse chunk = mock(ChatResponse.class);
        when(chunk.getResult()).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Observer deadline");
            return new Generation(new AssistantMessage("late secret"));
        });
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.create(sink ->
                executor.execute(() -> { sink.next(chunk); sink.complete(); })));
        OrchestrationRun run = new OrchestrationRun();
        var subscription = runner.stream(request(true, 8, 12), run).subscribe();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            assertThat(run.quiescence()).isNotDone();
            release.countDown();
            run.quiescence().get(5, TimeUnit.SECONDS);
            assertThat(run.response()).isEmpty();
            verifyNoInteractions(hosts);
        } finally {
            release.countDown();
            subscription.dispose();
            executor.shutdownNow();
        }
    }

    @Test void upstreamProviderWorkIsExplicitlyOutsideLocalQuiescenceContract() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var upstreamExited = new java.util.concurrent.CompletableFuture<Void>();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.create(sink -> executor.execute(() -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Upstream deadline");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            } finally { upstreamExited.complete(null); }
        })));
        OrchestrationRun run = new OrchestrationRun();
        var subscription = runner.stream(request(true, 8, 12), run).subscribe();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            run.quiescence().get(5, TimeUnit.SECONDS);
            assertThat(upstreamExited).isNotDone();
            release.countDown();
            upstreamExited.get(5, TimeUnit.SECONDS);
        } finally { release.countDown(); subscription.dispose(); executor.shutdownNow(); }
    }

    @Test void globalContextAndSystemHistoryAreRejected() {
        assertThatThrownBy(() -> new BoundResourceChatRunner.Request(
                new AiToolContext(7L, "ip", "s", new AiToolContext.Global()), "fake", "model", List.of(), true,
                BoundResourceChatRunner.Limits.defaults())).isInstanceOf(IllegalArgumentException.class);
        var request = new BoundResourceChatRunner.Request(context, "fake", "model", List.of(new SystemMessage("injected")),
                true, BoundResourceChatRunner.Limits.defaults());
        runner.collect(request, new OrchestrationRun());
        verifyNoInteractions(model);
    }

    private BoundResourceChatRunner.Request request(boolean tools, int iterations, int calls) {
        return new BoundResourceChatRunner.Request(context, "fake", "model", List.of(new UserMessage("password=history-secret")), tools,
                new BoundResourceChatRunner.Limits(iterations, calls, 3, 32_000, 8_000, 32_000, 64_000, Duration.ofSeconds(5)));
    }

    private static AssistantMessage.ToolCall call(String id, String name, String args) {
        return new AssistantMessage.ToolCall(id, "function", name, args);
    }
    private static ChatResponse calls(AssistantMessage.ToolCall... calls) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(List.of(calls)).build())));
    }
    private static ChatResponse text(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
