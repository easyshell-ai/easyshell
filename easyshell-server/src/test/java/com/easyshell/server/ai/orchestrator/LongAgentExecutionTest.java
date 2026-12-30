package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.ModelReply;
import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ChatSteerService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LongAgentExecutionTest {
    private OrchestratorEngine engine() throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> mock(type)).toArray());
        var config = (AgenticConfigService) ReflectionTestUtils.getField(engine, "agenticConfigService");
        when(config.getInt(anyString(), anyInt())).thenReturn(3);
        ReflectionTestUtils.setField(engine, "delegateTaskTool", new com.easyshell.server.ai.agent.DelegateTaskTool(
                mock(com.easyshell.server.ai.agent.AgentExecutionResolver.class),
                mock(com.easyshell.server.ai.service.AiDelegatedSessionService.class)));
        ReflectionTestUtils.setField(engine, "getTaskResultTool", new com.easyshell.server.ai.agent.GetTaskResultTool(
                mock(com.easyshell.server.ai.service.AiDelegatedSessionService.class)));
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
            return Flux.just(ModelReply.completed(output));
        });
        return model;
    }

    @Test void primaryContinuesBeyondLegacyIterationAndToolThresholds() throws Exception {
        var engine = engine();
        var model = progressingModel(105, "finished long task");
        var callback = callback();
        var request = new OrchestratorRequest();
        request.setSessionId("long");
        request.setRun(new OrchestrationRun());
        LoopFixture.run(engine, request, model, "finish all units", callback);
        assertThat(request.getRun().response()).isEqualTo("finished long task");
        assertThat(request.getRun().isFailed()).isFalse();
        verify(callback, times(105)).call("{}");
        verify(model, times(106)).stream(any(Prompt.class));
        var config = (AgenticConfigService) ReflectionTestUtils.getField(engine, "agenticConfigService");
        verify(config, never()).getInt(eq("ai.orchestrator.max-iterations"), anyInt());
        verify(config, never()).getInt(eq("ai.orchestrator.max-tool-calls"), anyInt());
        verify(config, never()).getInt(eq("ai.orchestrator.max-consecutive-errors"), anyInt());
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
        var callback = callback("listHosts");
        var attempts = new AtomicInteger();
        when(callback.call("{}")).thenAnswer(invocation -> {
            if (attempts.incrementAndGet() <= 6) throw new IllegalStateException("private-read-diagnostic");
            return "refreshed";
        });
        when(factory.createBound(context)).thenReturn(new ToolCallback[]{callback});
        var models = (ChatModelFactory) ReflectionTestUtils.getField(engine, "chatModelFactory");
        var model = progressingModel(35, "child completed", "listHosts");
        when(models.resolveModel(null, null)).thenReturn(new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(model, "openai", "test-model"));
        var lifetime = new OrchestrationRun("child-run", true);
        LoopFixture.child(engine, definition, "task", context, lifetime);
        assertThat(lifetime.response()).isEqualTo("child completed");
        assertThat(lifetime.snapshotSegment().toString()).contains("refreshed", "\"retryable\":true")
                .doesNotContain("private-read-diagnostic");
        verify(callback, times(35)).call("{}");
        verify(model, times(36)).stream(any(Prompt.class));
        verify(access, atLeast(36)).requireBoundReadable(context);
    }

    @Test void unavailableToolsReturnDiagnosticsAndAllowTheModelToRecover() throws Exception {
        var engine = engine();
        var model = progressingModel(6, "missing capability");
        var request = new OrchestratorRequest();
        request.setSessionId("failed");
        request.setRun(new OrchestrationRun());
        var events = LoopFixture.run(engine, request, model, "task");
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .hasSize(6).allSatisfy(event -> assertThat(event.getToolResult()).contains("\"status\":\"NOT_BOUND\""));
        assertThat(request.getRun().isFailed()).isFalse();
        verify(model, times(7)).stream(any(Prompt.class));
        assertThat(request.getRun().response()).isEqualTo("missing capability");
        assertThat(events).extracting(AgentEvent::getType).doesNotContain(AgentEvent.Type.ERROR, AgentEvent.Type.REFLECTION);
    }

    @Test void repeatedReadFailuresReturnSafeResultsAndLeaveTheNextChoiceToTheModel() throws Exception {
        var engine = engine();
        var model = mock(ChatModel.class);
        var read = callback("readWorkflow");
        var alternate = callback("validateWorkflowDefinition");
        when(read.call("{}")).thenThrow(new IllegalStateException("private-repository-diagnostic"));
        var round = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            int n = round.incrementAndGet();
            if (n > 1) {
                var messages = prompt.getInstructions();
                assertThat(messages.get(messages.size() - 1))
                        .isInstanceOfSatisfying(org.springframework.ai.chat.messages.ToolResponseMessage.class,
                                response -> assertThat(response.getResponses()).singleElement().satisfies(result -> {
                                    assertThat(result.id()).isEqualTo("read-" + (n - 1));
                                    if (n <= 7) assertThat(result.responseData())
                                            .contains("\"status\":\"FAILED\"", "\"retryable\":true")
                                            .doesNotContain("private-repository-diagnostic");
                                    else assertThat(result.responseData()).isEqualTo("unit completed");
                                }));
            }
            var output = n > 7 ? new AssistantMessage("finished") : AssistantMessage.builder().content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall("read-" + n, "function",
                            n <= 6 ? "readWorkflow" : "validateWorkflowDefinition", "{}"))).build();
            return Flux.just(ModelReply.completed(output));
        });
        var request = new OrchestratorRequest();
        request.setSessionId("recovery");
        request.setRun(new OrchestrationRun());
        var events = LoopFixture.run(engine, request, model, "task", read, alternate);
        verify(read, times(6)).call("{}");
        verify(alternate).call("{}");
        assertThat(request.getRun().response()).isEqualTo("finished");
        assertThat(events.toString()).doesNotContain("private-repository-diagnostic");
    }

    @Test void unacknowledgedMutationIsNotReportedAsASafeRetry() throws Exception {
        var mutation = callback("createWorkflowDraft");
        when(mutation.call("{}")).thenThrow(new IllegalStateException("private-after-commit"));
        var request = new OrchestratorRequest();
        request.setSessionId("unacknowledged");
        request.setRun(new OrchestrationRun());
        var model = progressingModel(1, "check the draft", "createWorkflowDraft");
        var events = LoopFixture.run(engine(), request, model, "task", mutation);
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .singleElement().satisfies(event -> assertThat(event.getToolResult())
                        .contains("\"status\":\"OUTCOME_UNKNOWN\"", "\"retryable\":false")
                        .doesNotContain("private-after-commit"));
        verify(mutation, times(1)).call("{}");
        verify(model, times(2)).stream(any(Prompt.class));
    }

    @Test void explicitReuseRefusalAllowsANewProposalInTheSameTurn() throws Exception {
        var reuse = callback("reuseOpsRepair");
        var proposal = callback("proposeOpsRepair");
        when(reuse.call("{}")).thenAnswer(call -> {
            ServerToolInvocation.report(ToolOutcome.Status.REJECTED, "REPAIR_REUSE_NOT_GRANTED");
            throw new IllegalStateException("private grant details");
        });
        var request = new OrchestratorRequest();
        var context = new AiToolContext(7L, "ip", "repair", new AiToolContext.Global());
        request.setSessionId(context.sessionId());
        request.setToolContext(context);
        var run = new OrchestrationRun();
        run.bindSession(context.sessionId(), null);
        run.bindExecutionMode(context.executionMode());
        run.bindInteractiveToolContext(context);
        request.setRun(run);
        var model = mock(ChatModel.class);
        var rounds = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            int n = rounds.incrementAndGet();
            if (n == 2) {
                Prompt prompt = invocation.getArgument(0);
                assertThat(prompt.getInstructions()).last()
                        .isInstanceOfSatisfying(org.springframework.ai.chat.messages.ToolResponseMessage.class,
                                response -> assertThat(response.getResponses()).singleElement().satisfies(result ->
                                        assertThat(result.responseData()).contains("REPAIR_REUSE_NOT_GRANTED", "REJECTED")
                                                .doesNotContain("private grant details")));
            }
            return Flux.just(ModelReply.completed(n > 2 ? new AssistantMessage("done") : AssistantMessage.builder()
                    .content("").toolCalls(List.of(new AssistantMessage.ToolCall("call-" + n, "function",
                            n == 1 ? "reuseOpsRepair" : "proposeOpsRepair", "{}"))).build()));
        });
        LoopFixture.run(engine(), request, model, "task", reuse, proposal);
        verify(reuse).call("{}");
        verify(proposal).call("{}");
    }

    @Test void unknownWriteFencesSiblingsAndFreshCallsButStillPermitsVerification() throws Exception {
        var mutation = callback("createWorkflowDraft");
        var read = callback("readWorkflow");
        when(mutation.call("{}")).thenThrow(new IllegalStateException("lost acknowledgement"));
        var request = new OrchestratorRequest();
        request.setSessionId("reconcile");
        request.setRun(new OrchestrationRun());
        var model = mock(ChatModel.class);
        var rounds = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            int round = rounds.incrementAndGet();
            var calls = switch (round) {
                case 1 -> List.of(new AssistantMessage.ToolCall("write", "function", "createWorkflowDraft", "{}"),
                        new AssistantMessage.ToolCall("sibling", "function", "createWorkflowDraft", "{}"));
                case 2 -> List.of(new AssistantMessage.ToolCall("fresh", "function", "createWorkflowDraft", "{\"id\":1}"),
                        new AssistantMessage.ToolCall("verify", "function", "readWorkflow", "{}"));
                default -> List.<AssistantMessage.ToolCall>of();
            };
            var output = calls.isEmpty() ? new AssistantMessage("verified")
                    : AssistantMessage.builder().content("").toolCalls(calls).build();
            return Flux.just(ModelReply.completed(output));
        });
        var events = LoopFixture.run(engine(), request, model, "task", mutation, read);
        verify(mutation, times(1)).call(anyString());
        verify(read).call("{}");
        assertThat(request.getRun().response()).isEqualTo("verified");
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .satisfiesExactly(first -> assertThat(first.getToolOutcome()).isEqualTo(new ToolOutcome(first.getCallId(),
                                "createWorkflowDraft", ToolOutcome.Status.UNKNOWN, "OUTCOME_UNKNOWN")),
                        sibling -> assertThat(sibling.getToolResult()).contains("NOT_EXECUTED", "RECONCILIATION_REQUIRED"),
                        retry -> assertThat(retry.getToolResult()).contains("NOT_EXECUTED", "RECONCILIATION_REQUIRED"),
                        verified -> assertThat(verified.getToolResult()).isEqualTo("unit completed"));
    }

    @Test void emptyResponseFinishCannotAuthorizeAnUnfinishedCallOnRetry() throws Exception {
        var request = new OrchestratorRequest();
        request.setSessionId("retry");
        request.setRun(new OrchestrationRun());
        var callback = callback();
        var model = mock(ChatModel.class);
        var fragment = AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("retry-call", "function", "progress", "{}"))).build();
        when(model.stream(any(Prompt.class)))
                .thenReturn(Flux.just(ModelReply.completed(new AssistantMessage(""))))
                .thenReturn(Flux.just(new ChatResponse(List.of(new Generation(fragment)))))
                .thenReturn(Flux.just(ModelReply.completed(new AssistantMessage("done"))));

        var events = LoopFixture.run(engine(), request, model, "start", callback);
        verify(callback, never()).call(anyString());
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .singleElement().satisfies(event -> assertThat(event.getToolResult()).contains("INVALID_TOOL_BATCH"));
        assertThat(request.getRun().response()).isEqualTo("done");
    }

    @Test void durableSteerReachesTheNextPromptAndPhaseBRuns() throws Exception {
        var engine = engine();
        var item = new ChatSteerService.SteerItem(
                7L, 70L, "steer with api_key=sk-abcdefghijklmnopqrstuvwxyz012345", null, null);
        var steers = mock(ChatSteerService.class);
        when(steers.claimPending(eq("steer-session"), any())).thenReturn(new ChatSteerService.ClaimResult(null, List.of(item)));
        when(steers.confirmDelivered(List.of(item))).thenReturn(List.of(item));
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
        var events = LoopFixture.run(engine, request, model, "start");

        var order = inOrder(steers, model);
        order.verify(steers).claimPending(eq("steer-session"), any());
        order.verify(model).stream(any(Prompt.class));
        order.verify(steers).confirmDelivered(List.of(item));
        order.verify(steers).closeAndClaim(eq("steer-session"), any());
        assertThat(events).filteredOn(e -> e.getType() == AgentEvent.Type.STEER_APPLIED)
                .extracting(AgentEvent::getMessageId).containsExactly(70L);
    }

    @Test void phaseAFailureDoesNotFailTheModelTurn() throws Exception {
        var engine = engine();
        var steers = mock(ChatSteerService.class);
        when(steers.claimPending(eq("steer-session"), any())).thenThrow(new IllegalStateException("phase-a unavailable"));
        ReflectionTestUtils.setField(engine, "chatSteers", steers);
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(
                new ChatResponse(List.of(new Generation(new AssistantMessage("done"))))));
        var request = new OrchestratorRequest();
        request.setSessionId("steer-session");
        request.setRun(new OrchestrationRun());
        LoopFixture.run(engine, request, model, "start");

        assertThat(request.getRun().isFailed()).isFalse();
        assertThat(request.getRun().response()).isEqualTo("done");
        verify(steers).claimPending(eq("steer-session"), any());
        verify(steers, never()).confirmDelivered(any());
        verify(model).stream(any(Prompt.class));
    }

    @Test void delegatedChildNeverConsumesSessionSteers() throws Exception {
        var engine = engine();
        var steers = mock(ChatSteerService.class);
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

        var run = new OrchestrationRun("child-run", true);
        LoopFixture.child(engine, definition, "task", context, run);
        assertThat(run.response()).isEqualTo("child done");
        verifyNoInteractions(steers);
        verify(model).stream(any(Prompt.class));
    }

}
