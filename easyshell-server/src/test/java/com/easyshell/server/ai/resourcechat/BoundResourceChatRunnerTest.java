package com.easyshell.server.ai.resourcechat;

import com.easyshell.server.ai.ModelReply;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiIterationMessage;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BoundResourceChatRunnerTest {
    private final HashMap<Class<?>, Object> dependencies = new HashMap<>();
    private ChatModelFactory models;
    private final ChatModel model = mock(ChatModel.class);
    private final AgentRepository hosts = mock(AgentRepository.class);
    private final AgentTagRepository hostTags = mock(AgentTagRepository.class);
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private final ScopeRevalidator revalidator = mock(ScopeRevalidator.class);
    private final ResourceScope scope = new ResourceScope("ra", ResourceType.HOST, "h1", 1, 7L, "ip",
            List.of(new ResourceScope.HostTarget("h1", 1)));
    private final AiToolContext context = new AiToolContext(7L, "ip", "session", new AiToolContext.Resource(scope));
    private OrchestratorEngine engine;
    private final OrchestrationRun run = new OrchestrationRun();

    @BeforeEach void setup() throws Exception {
        when(revalidator.revalidateReadScopes(List.of(scope))).thenReturn(List.of(scope));
        var access = new ScopedToolAccess(mock(LiteUserAccess.class), revalidator);
        var filter = new SensitiveDataFilter();
        var factory = new ScopedReadToolFactory(access, hosts, hostTags, clusters,
                new com.fasterxml.jackson.databind.ObjectMapper(), filter);
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> dependencies.computeIfAbsent(type, t -> mock(t))).toArray());
        engine.setScopedToolAccess(access);
        engine.setScopedReadTools(factory);
        var config = dependency(AgenticConfigService.class);
        when(config.getBoolean("ai.iteration.persistence.enabled", true)).thenReturn(true);
        when(config.getInt("ai.iteration.persistence.max-per-session", 500)).thenReturn(500);
        models = dependency(ChatModelFactory.class);
        when(models.resolveModel("fake", "model")).thenReturn(new ChatModelFactory.ResolvedModel(model, "fake", "model"));
        Agent host = new Agent();
        host.setId("h1");
        host.setHostname("password=inventory-secret");
        when(hosts.findAllById(List.of("h1"))).thenReturn(List.of(host));
    }

    @Test void actualFactoryIsOnlyHostReadSourceAndUnknownExecutionNeverFallsBack() {
        AtomicInteger round = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var options = (ToolCallingChatOptions) prompt.getOptions();
            assertThat(options.getToolCallbacks()).extracting(callback -> callback.getToolDefinition().name())
                    .containsExactlyInAnyOrder("listHosts", "listHostsByStatus", "getHostTags", "getDashboardStats");
            return round.getAndIncrement() == 0
                    ? Flux.just(calls(call("1", "executeScript", "{}"), call("2", "listClusters", "{}")))
                    : Flux.just(text("Read only"));
        });
        var events = collect(true);
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .hasSize(2).allSatisfy(event -> assertThat(event.getToolResult())
                        .contains("\"status\":\"NOT_BOUND\"", "\"executed\":false"));
        verifyNoInteractions(hosts, hostTags, clusters);
        verify(models).resolveModel("fake", "model");
    }

    @Test void outOfScopeReadIsRejectedByRealCallbackWithoutRepositoryAccess() {
        when(model.stream(any(Prompt.class))).thenReturn(
                Flux.just(calls(call("1", "getHostTags", "{\"agentId\":\"other\"}"))), Flux.just(text("Denied")));
        var events = collect(true);
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .singleElement().satisfies(event -> assertThat(event.getToolResult())
                        .contains("\"status\":\"REJECTED\"", "\"retryable\":false"));
        verifyNoInteractions(hosts, hostTags, clusters);
    }

    @Test void splitContentArgumentsResultsAndRunResponseAreMasked() {
        AtomicInteger round = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            assertThat(prompt.getInstructions().toString()).doesNotContain("content-secret", "argument-secret", "inventory-secret");
            return round.getAndIncrement() == 0
                    ? Flux.just(text("password="), text("content-secret"),
                    calls(call("1", "listHosts", "{\"password\":\"argument-secret\"}")))
                    : Flux.just(text(" Complete"));
        });
        var events = collect(true);
        var stored = org.mockito.ArgumentCaptor.forClass(AiIterationMessage.class);
        verify(dependency(AiIterationMessageRepository.class), times(3)).save(stored.capture());
        assertThat(List.of(events, run.snapshotSegment(), stored.getAllValues()).toString())
                .doesNotContain("content-secret", "argument-secret", "inventory-secret");
        assertThat(run.response()).isEqualTo("password=*** Complete");
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_CALL)
                .singleElement().satisfies(event -> assertThat(event.getCallId()).startsWith("stream-"));
        verify(hosts).findAllById(List.of("h1"));
        verify(hosts, never()).findAll();
    }

    @Test void repeatedReadsObserveNewStateAndKeepDistinctReceipts() {
        var next = new Agent();
        next.setId("h1");
        next.setHostname("new-value");
        var prior = new Agent();
        prior.setId("h1");
        prior.setHostname("old-value");
        when(hosts.findAllById(List.of("h1"))).thenReturn(List.of(prior)).thenReturn(List.of(next));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(calls(
                call("1", "listHosts", "{}"), call("2", "listHosts", "{}"))), Flux.just(text("done")));
        var events = collect(true);
        verify(hosts, times(2)).findAllById(List.of("h1"));
        verify(model, times(2)).stream(any(Prompt.class));
        assertThat(run.isFailed()).isFalse();
        var displayCalls = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_CALL).toList();
        var displayResults = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_RESULT).toList();
        assertThat(displayCalls).hasSize(2).extracting(AgentEvent::getCallId).doesNotHaveDuplicates();
        assertThat(displayResults).extracting(AgentEvent::getCallId)
                .containsExactlyElementsOf(displayCalls.stream().map(AgentEvent::getCallId).toList());
        assertThat(displayResults.get(0).getToolResult()).contains("old-value");
        assertThat(displayResults.get(1).getToolResult()).contains("new-value");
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
        var events = collect(true);
        var displayCalls = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_CALL).toList();
        var displayResults = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_RESULT).toList();
        assertThat(displayCalls).hasSize(2);
        assertThat(displayResults).hasSize(2);
        assertThat(displayCalls).extracting(AgentEvent::getCallId).doesNotHaveDuplicates();
        for (int i = 0; i < 2; i++) {
            assertThat(displayCalls.get(i).getCallId()).startsWith("stream-").isEqualTo(displayResults.get(i).getCallId());
        }
        assertThat(events.toString()).doesNotContain(providerId);
        verify(model, times(3)).stream(any(Prompt.class));
    }

    @Test void disabledToolsStillValidateScopeAndRejectModelRequestedTools() {
        var round = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            assertThat(((ToolCallingChatOptions) invocation.getArgument(0, Prompt.class).getOptions()).getToolCallbacks()).isEmpty();
            return round.getAndIncrement() == 0 ? Flux.just(calls(call("1", "listHosts", "{}"))) : Flux.just(text("done"));
        });
        assertThat(collect(false)).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .singleElement().satisfies(event -> assertThat(event.getToolResult()).contains("NOT_BOUND"));
        verify(revalidator, atLeast(3)).revalidateReadScopes(List.of(scope));
        verifyNoInteractions(hosts);
    }

    @Test void scopeChangeBeforeModelOutputReleasePreventsContent() {
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> Flux.just(text("must not escape"))
                .doOnComplete(() -> when(revalidator.revalidateReadScopes(List.of(scope))).thenThrow(new IllegalStateException("secret"))));
        var events = collect(true);
        assertThat(run.isFailed()).isTrue();
        assertThat(run.response()).isEmpty();
        assertThat(events).noneMatch(event -> event.getType() == AgentEvent.Type.CONTENT);
        assertThat(events.toString()).doesNotContain("secret", "must not escape");
    }

    @Test void cancellationStopsModelAndPreventsToolAdmission() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.defer(() -> {
            entered.countDown();
            return Flux.never();
        }));
        var subscription = engine.process(request(true), run).subscribe();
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
        when(hosts.findAllById(List.of("h1"))).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Test read deadline");
            Agent host = new Agent();
            host.setId("h1");
            return List.of(host);
        });
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(calls(
                call("1", "listHosts", "{}"), call("2", "listHosts", "{}"))));
        var subscription = engine.process(request(true), run).subscribe();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            assertThat(run.quiescence()).isNotDone();
            release.countDown();
            run.quiescence().get(5, TimeUnit.SECONDS);
            verify(hosts, times(1)).findAllById(List.of("h1"));
            verify(model, times(1)).stream(any(Prompt.class));
        } finally { release.countDown(); subscription.dispose(); }
    }

    @Test void interruptedModelRoundReleasesNoUnverifiedContentAndDoesNotDispatch() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(text("password=partial-secret"),
                calls(call("1", "listHosts", "{}"))), Flux.error(new IllegalStateException("stream interrupted"))));
        var events = collect(true);
        assertThat(events).noneMatch(event -> event.getType() == AgentEvent.Type.CONTENT);
        assertThat(run.response()).isEmpty();
        assertThat(run.isFailed()).isTrue();
        verifyNoInteractions(hosts);
    }

    @Test void failedActorOrScopeRejectsEvenWithoutToolsBeforeModelAdmission() {
        when(revalidator.revalidateReadScopes(List.of(scope))).thenThrow(new IllegalStateException("revoked"));
        var events = collect(false);
        assertThat(events).extracting(AgentEvent::getType).containsExactly(AgentEvent.Type.SESSION, AgentEvent.Type.ERROR);
        verifyNoInteractions(models, model, hosts);
    }

    @Test void globalHostAndShellServicesNeverParticipateInBoundDispatch() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(calls(
                call("1", "listHosts", "{}"), call("2", "executeScript", "{}"))), Flux.just(text("done")));
        collect(true);
        verify(hosts).findAllById(List.of("h1"));
        assertThat(dependencies).doesNotContainKey(AgentRepository.class);
        verifyNoInteractions(dependency(com.easyshell.server.ai.tool.HostListTool.class),
                dependency(com.easyshell.server.ai.tool.ScriptExecuteTool.class));
    }

    @Test void modelErrorsLogOnlyFixedStageAndType() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(OrchestratorEngine.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            when(model.stream(any(Prompt.class))).thenReturn(Flux.error(new IllegalStateException("password=provider-secret")));
            var events = collect(true);
            assertThat(events.toString()).doesNotContain("provider-secret");
            assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.ERROR)
                    .extracting(AgentEvent::getContent).hasSize(1);
            assertThat(logs.list).anySatisfy(event -> assertThat(event.getFormattedMessage()).contains("LLM streaming failed"));
            assertThat(logs.list).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain("provider-secret");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test void toolReadErrorsNeverDiscloseInternalDiagnostics() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(OrchestratorEngine.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            when(hosts.findAllById(List.of("h1"))).thenThrow(new RuntimeException("password=repository-secret"));
            when(model.stream(any(Prompt.class))).thenReturn(
                    Flux.just(calls(call("1", "listHosts", "{}"))), Flux.just(text("Done")));
            var events = collect(true);
            assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                    .singleElement().satisfies(event -> assertThat(event.getToolResult()).contains("\"status\":\"FAILED\""));
            assertThat(events.toString()).doesNotContain("repository-secret");
            assertThat(logs.list).isNotEmpty().allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain("repository-secret");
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
        var events = collect(true);
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.CONTENT)
                .extracting(AgentEvent::getContent).containsExactly("password=***");
        assertThat(events.toString()).doesNotContain("actual-secret");
        assertThat(run.response()).isEqualTo("password=***");
    }

    @Test void preCancelledRunIsSealedWithoutStartingAnything() throws Exception {
        run.cancel();
        assertThat(collect(true)).isEmpty();
        run.quiescence().get(5, TimeUnit.SECONDS);
        verifyNoInteractions(models, model, revalidator, hosts);
    }

    @Test void revocationDuringReadWithholdsDataAndPreventsNextModelRound() {
        when(hosts.findAllById(List.of("h1"))).thenAnswer(invocation -> {
            when(revalidator.revalidateReadScopes(List.of(scope))).thenThrow(new IllegalStateException("revoked"));
            var stale = new Agent();
            stale.setId("h1");
            stale.setHostname("stale-host");
            return List.of(stale);
        });
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(calls(call("1", "listHosts", "{}"))));
        var events = collect(true);
        assertThat(events).noneMatch(event -> event.getType() == AgentEvent.Type.DONE);
        assertThat(events.toString()).doesNotContain("revoked", "stale-host");
        assertThat(events).extracting(AgentEvent::getType).containsOnlyOnce(AgentEvent.Type.ERROR);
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
        var subscription = engine.process(request(true), run).subscribe();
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
        var subscription = engine.process(request(true), run).subscribe();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            run.quiescence().get(5, TimeUnit.SECONDS);
            assertThat(upstreamExited).isNotDone();
            release.countDown();
            upstreamExited.get(5, TimeUnit.SECONDS);
        } finally { release.countDown(); subscription.dispose(); executor.shutdownNow(); }
    }

    @Test void globalContextCannotAuthorizeExplicitResourceTargets() {
        var request = request(true);
        request.setToolContext(new AiToolContext(7L, "ip", "session", new AiToolContext.Global()));
        request.setTargetAgentIds(List.of("h1"));
        assertThat(engine.process(request, run).collectList().block(Duration.ofSeconds(5)))
                .extracting(AgentEvent::getType).containsExactly(AgentEvent.Type.SESSION, AgentEvent.Type.ERROR);
        verifyNoInteractions(models, model, hosts);
    }

    private <T> T dependency(Class<T> type) {
        return type.cast(dependencies.get(type));
    }

    private List<AgentEvent> collect(boolean tools) {
        return engine.process(request(tools), run).collectList().block(Duration.ofSeconds(10));
    }

    private OrchestratorRequest request(boolean tools) {
        var request = new OrchestratorRequest();
        request.setUserId(context.userId());
        request.setSourceIp(context.sourceIp());
        request.setSessionId(context.sessionId());
        request.setToolContext(context);
        request.setProvider("fake");
        request.setModel("model");
        request.setHistory(List.of(new UserMessage("read inventory")));
        request.setEnableTools(tools);
        return request;
    }

    private static AssistantMessage.ToolCall call(String id, String name, String args) {
        return new AssistantMessage.ToolCall(id, "function", name, args);
    }
    private static ChatResponse calls(AssistantMessage.ToolCall... calls) {
        return ModelReply.completed(AssistantMessage.builder().content("").toolCalls(List.of(calls)).build());
    }
    private static ChatResponse text(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
