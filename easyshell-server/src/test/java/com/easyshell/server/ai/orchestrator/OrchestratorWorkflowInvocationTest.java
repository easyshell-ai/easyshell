package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.tool.WorkflowDraftTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrchestratorWorkflowInvocationTest {
    private final WorkflowDraftApplicationService application = mock(WorkflowDraftApplicationService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final List<Prompt> prompts = new ArrayList<>();
    private final AtomicInteger writes = new AtomicInteger();

    private OrchestratorEngine engine() throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        Object[] dependencies = Arrays.stream(constructor.getParameterTypes()).map(type -> mock(type)).toArray();
        return (OrchestratorEngine) constructor.newInstance(dependencies);
    }

    private ToolCallback callback() {
        when(application.create(any(), any(), any(), any())).thenAnswer(invocation -> {
            int id = writes.incrementAndGet();
            return new WorkflowDraftApplicationService.Result(WorkflowDraftApplicationService.Status.SUCCEEDED,
                    "WORKFLOW_DRAFT_CREATED", new WorkflowDraftApplicationService.ResourceRef("workflow",
                    String.valueOf(id), String.valueOf(id + 100)), json.readTree("""
                    {"id":%d,"draftId":%d,"baseVersion":0,"definitionSha256":"%s"}
                    """.formatted(id + 100, id + 100, "a".repeat(64))));
        });
        return Arrays.stream(new WorkflowDraftTool(application).callbacks(
                new AiToolContext(1L, "ip", "session", new AiToolContext.Global())))
                .filter(tool -> tool.getToolDefinition().name().equals("createWorkflowDraft")).findFirst().orElseThrow();
    }

    private List<AgentEvent> turn(OrchestratorEngine engine, ToolCallback callback, OrchestrationRun run,
                                  int toolRounds) {
        ChatModel model = mock(ChatModel.class);
        AtomicInteger round = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            // Copy before the engine appends the next tool round to its mutable message list.
            prompts.add(new Prompt(new ArrayList<>(prompt.getInstructions()), prompt.getOptions()));
            AssistantMessage output = round.getAndIncrement() < toolRounds
                    ? AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                            "provider-reused-id", "function", "createWorkflowDraft",
                            "{\"metadata\":{\"name\":\"draft\"},\"definition\":{},\"changelog\":null}"))).build()
                    : new AssistantMessage("done");
            return Flux.just(new ChatResponse(List.of(new Generation(output))));
        });
        OrchestratorRequest request = new OrchestratorRequest();
        request.setSessionId("session");
        request.setUserId(1L);
        request.setRun(run);
        request.setMaxIterations(4);
        request.setMaxToolCalls(4);
        request.setMaxConsecutiveErrors(3);
        return Flux.<AgentEvent>create(sink -> ReflectionTestUtils.invokeMethod(engine, "executeAgenticLoop",
                model, new ToolCallback[]{callback}, Map.of("createWorkflowDraft", callback),
                new ArrayList<>(List.of(new UserMessage("create drafts"))), request, sink, new AtomicBoolean()))
                .collectList().block(Duration.ofSeconds(5));
    }

    private List<String> assertLinked(List<AgentEvent> events, OrchestrationRun run, int expected) {
        var calls = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_CALL).toList();
        var results = events.stream().filter(event -> event.getType() == AgentEvent.Type.TOOL_RESULT).toList();
        assertThat(calls).hasSize(expected);
        assertThat(results).hasSize(expected);
        var ids = calls.stream().map(AgentEvent::getCallId).toList();
        assertThat(ids).doesNotHaveDuplicates().allMatch(id -> id.startsWith("stream-"));
        assertThat(results).extracting(AgentEvent::getCallId).containsExactlyElementsOf(ids);
        assertThat(results).allSatisfy(event -> assertThat(event.getWorkflowDraftResult().getCallId())
                .isEqualTo(event.getCallId()));
        // Exercise the exact server-column serialization used by the message finalizer.
        var stored = TrustedWorkflowDraftResult.readServerColumn(
                TrustedWorkflowDraftResult.writeServerColumn(run.trustedToolResults()));
        assertThat(stored).extracting(TrustedWorkflowDraftResult::getCallId).containsExactlyElementsOf(ids);
        return ids;
    }

    @Test void repeatedProviderIdWithinOneTurnKeepsBothWritesAndTrustedResults() throws Exception {
        var engine = engine();
        var callback = callback();
        var run = new OrchestrationRun();
        assertLinked(turn(engine, callback, run, 2), run, 2);
        assertThat(writes.get()).isEqualTo(2);
        assertThat(run.trustedToolResults()).extracting(result -> result.getResult().resourceRef().id())
                .containsExactly("1", "2");
        var protocolResponses = prompts.stream().flatMap(prompt -> prompt.getInstructions().stream())
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream()).toList();
        assertThat(protocolResponses).isNotEmpty().allSatisfy(response ->
                assertThat(response.id()).isEqualTo("provider-reused-id"));
        assertThat(prompts.stream().flatMap(prompt -> prompt.getInstructions().stream())
                .filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                .flatMap(message -> message.getToolCalls().stream()).toList())
                .isNotEmpty().allSatisfy(call -> assertThat(call.id()).isEqualTo("provider-reused-id"));
        verify(application, times(2)).create(any(), any(), any(), any());
    }

    @Test void repeatedProviderIdAcrossTurnsHasGloballyDistinctPersistentInvocationIds() throws Exception {
        var engine = engine();
        var callback = callback();
        var first = new OrchestrationRun();
        var second = new OrchestrationRun();
        var firstIds = assertLinked(turn(engine, callback, first, 1), first, 1);
        var secondIds = assertLinked(turn(engine, callback, second, 1), second, 1);
        assertThat(firstIds).doesNotContainAnyElementsOf(secondIds);
        assertThat(java.util.stream.Stream.concat(first.trustedToolResults().stream(), second.trustedToolResults().stream())
                .map(TrustedWorkflowDraftResult::getCallId).distinct().count()).isEqualTo(2);
        assertThat(writes.get()).isEqualTo(2);
        verify(application, times(2)).create(any(), any(), any(), any());
    }
}
