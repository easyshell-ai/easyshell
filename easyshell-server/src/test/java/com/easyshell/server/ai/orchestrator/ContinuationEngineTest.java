package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContinuationEngineTest {
    private final AiChatContinuationService continuations = mock(AiChatContinuationService.class);
    private final AiChatQuestionService questions = mock(AiChatQuestionService.class);

    private OrchestratorEngine engine() throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> mock(type)).toArray());
        ReflectionTestUtils.setField(engine, "continuations", continuations);
        ReflectionTestUtils.setField(engine, "questionService", questions);
        return engine;
    }

    private OrchestratorRequest request() {
        var request = new OrchestratorRequest();
        request.setSessionId("chat_1");
        request.setUserId(1L);
        request.setSourceIp("ip");
        request.setExecutionMode(ChatExecutionMode.BUILD);
        request.setToolContext(new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global()));
        request.setProvider("provider");
        request.setModel("model");
        request.setEnableTools(true);
        request.setContinuationFingerprint("fingerprint");
        request.setRun(new OrchestrationRun("run-1"));
        return request;
    }

    private ContinuationResume resume() {
        var calls = List.of(new ContinuationPayload.ToolCallPayload("call-1", "function", "listHosts", "{}"),
                new ContinuationPayload.ToolCallPayload("call-2", "function", "askUser", "{}"),
                new ContinuationPayload.ToolCallPayload("call-3", "function", "listHosts", "{}"));
        return new ContinuationResume("c1", "QUESTION", "call-2", "askUser",
                "{\"status\":\"ANSWERED\",\"answer\":{\"values\":[\"yes\"]}}",
                2, 1, calls, Map.of("call-1", "hosts"), null, List.of(new UserMessage("question"),
                new ContinuationPayload.MessagePayload("assistant", "", calls, List.of(), null).restoreAssistant()), null, null);
    }

    @Test void replayUsesSavedResultsAndNeverReExecutesLaterCalls() throws Exception {
        var engine = engine();
        var messages = new ArrayList<Message>(resume().messages());
        var request = request();
        var events = new ArrayList<AgentEvent>();
        var callback = mock(org.springframework.ai.tool.ToolCallback.class);
        Flux.<AgentEvent>create(sink -> {
            engine.replaySuspendedTurn(resume(), Map.of("listHosts", callback), messages, request, sink, true);
            sink.complete();
        }).subscribe(events::add);

        var tools = (ToolResponseMessage) messages.get(messages.size() - 1);
        assertThat(tools.getResponses()).extracting(ToolResponseMessage.ToolResponse::id)
                .containsExactly("call-1", "call-2", "call-3");
        assertThat(tools.getResponses().get(0).responseData()).isEqualTo("hosts");
        assertThat(tools.getResponses().get(1).responseData()).contains("ANSWERED");
        assertThat(tools.getResponses().get(2).responseData()).contains("NOT_EXECUTED");
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.getType()).isEqualTo(AgentEvent.Type.TOOL_RESULT);
            assertThat(event.getCallId()).isNull();
        });
        verify(callback, never()).call(anyString());
    }

    @Test void replayOfDelegatedApprovalUsesTheFrozenInvocationAndSkipsTheSameNamedSibling() throws Exception {
        var engine = engine();
        var request = request();
        var calls = List.of(new ContinuationPayload.ToolCallPayload("provider-1", "function", "executeScript", "{}"),
                new ContinuationPayload.ToolCallPayload("provider-2", "function", "executeScript", "{}"));
        var messages = new ArrayList<Message>(List.of(
                new ContinuationPayload.MessagePayload("assistant", "", calls, List.of(), null).restoreAssistant()));
        var events = new ArrayList<AgentEvent>();
        var shellCallback = mock(org.springframework.ai.tool.ToolCallback.class);
        var resume = new ContinuationResume("child", "RISK_CONFIRMATION", "provider-1", "executeScript",
                "{\"status\":\"DISPATCHED\"}", 2, 1,
                calls, Map.of(), null, List.copyOf(messages),
                new ContinuationPayload.SubAgentSpec("operations", "tool runner", "[]", "provider", "model"),
                "stream-approval");
        Flux.<AgentEvent>create(sink -> {
            engine.replaySuspendedTurn(resume, Map.of("executeScript", shellCallback), messages, request, sink, true);
            sink.complete();
        }).subscribe(events::add);

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.getType()).isEqualTo(AgentEvent.Type.TOOL_RESULT);
            assertThat(event.getCallId()).isEqualTo("stream-approval");
            assertThat(event.getAgent()).isEqualTo("operations");
        });
        var responses = ((ToolResponseMessage) messages.get(1)).getResponses();
        assertThat(responses).extracting(ToolResponseMessage.ToolResponse::id)
                .containsExactly("provider-1", "provider-2");
        assertThat(responses.get(0).responseData()).contains("DISPATCHED");
        assertThat(responses.get(1).responseData()).contains("NOT_EXECUTED");
        verifyNoInteractions(shellCallback);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"missing", "extra", "wrong", "duplicate", "late", "orphan"})
    void invalidReplayNeverConsumesTheLookupOrEmitsAnyResult(String fault) throws Exception {
        var engine = engine();
        var calls = new ArrayList<>(resume().turnToolCalls());
        calls.set(1, new ContinuationPayload.ToolCallPayload("call-2", "function", "mcpLookup_test", "{}"));
        var lookup = mock(com.easyshell.server.ai.extension.McpChatTools.Lookup.class);
        var completed = switch (fault) {
            case "missing" -> Map.<String, String>of();
            case "extra" -> Map.of("call-1", "done", "call-3", "unexpected");
            case "wrong" -> Map.of("call-3", "unexpected");
            default -> Map.of("call-1", "done");
        };
        var messages = new ArrayList<Message>();
        if ("orphan".equals(fault)) messages.add(ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("unknown", "read", "done"))).build());
        if ("duplicate".equals(fault)) calls.set(2, calls.get(1));
        messages.add(new ContinuationPayload.MessagePayload("assistant", "", calls, List.of(), null).restoreAssistant());
        if ("late".equals(fault)) calls.set(2, new ContinuationPayload.ToolCallPayload("call-3", "function", "changed", "{}"));
        var resume = new ContinuationResume("c1", "QUESTION", "call-2", "mcpLookup_test", "{}", 1, 2,
                calls, completed, null, List.copyOf(messages), null, "stream-2");
        var sink = mock(reactor.core.publisher.FluxSink.class);
        assertThatThrownBy(() -> engine.replaySuspendedTurn(resume, Map.of("mcpLookup_test", lookup),
                messages, request(), sink, true)).isInstanceOf(IllegalStateException.class);
        assertThat(messages).containsExactlyElementsOf(resume.messages());
        verifyNoInteractions(lookup, sink);
    }

    @Test void riskConfirmationSuspensionUsesTheDispatchTaskAsTheWaitRef() throws Exception {
        var engine = engine();
        when(continuations.createWaitingWithFingerprint(eq("chat_1"), eq(1L), eq("exact-run"), eq("MAIN"),
                eq("RISK_CONFIRMATION"), eq("task_1"), eq("call-1"), eq("executeScript"), any(), any(), isNull()))
                .thenReturn("committed");
        var request = request();
        var messages = new ArrayList<Message>(List.of(new UserMessage("run it")));
        request.setRun(new OrchestrationRun("exact-run"));
        var suspension = new ToolDispatchLoop.Suspension("RISK_CONFIRMATION", "task_1",
                new AssistantMessage.ToolCall("call-1", "function", "executeScript", "{}"),
                "stream-inv-1", List.of());
        messages.add(AssistantMessage.builder().content("").toolCalls(List.of(suspension.pendingCall())).build());
        var events = new ArrayList<AgentEvent>();
        request.getRun().events(Runnable::run, sink -> engine.suspendMainLoop(suspension, List.of(),
                List.of(suspension.pendingCall()), messages, request, sink, 1, 1))
                .doOnNext(events::add).blockLast();

        assertThat(events).extracting(AgentEvent::getType)
                .containsExactly(AgentEvent.Type.AWAITING_INPUT, AgentEvent.Type.DONE);
        assertThat(events.get(0).getCallId()).isEqualTo("stream-inv-1");
        assertThat(request.getRun().isWaitingInput()).isTrue();
        var frozen = org.mockito.ArgumentCaptor.forClass(ContinuationPayload.class);
        verify(continuations).createWaitingWithFingerprint(eq("chat_1"), eq(1L), eq("exact-run"), eq("MAIN"),
                eq("RISK_CONFIRMATION"), eq("task_1"), eq("call-1"), eq("executeScript"),
                frozen.capture(), any(AiChatContinuationService.Fingerprint.class), any());
        assertThat(frozen.getValue().pendingToolCallId()).isEqualTo("call-1");
        assertThat(frozen.getValue().pendingInvocationId()).isEqualTo("stream-inv-1");
        assertThat(frozen.getValue().matchesPendingCall("call-1", "executeScript")).isTrue();
    }

    @Test void suspensionRejectsAChangedSuffixBeforeAnyPublicationOrRecovery() throws Exception {
        var engine = engine();
        var request = request();
        var ask = new AssistantMessage.ToolCall("call-1", "function", "askUser", "{}");
        var sibling = new AssistantMessage.ToolCall("call-2", "function", "read", "{}");
        var calls = List.of(ask, sibling);
        var suspension = new ToolDispatchLoop.Suspension("QUESTION", "q1", ask, "stream-1",
                List.of(new AssistantMessage.ToolCall("other", "function", "read", "{}")));
        var events = request.getRun().events(Runnable::run, sink -> engine.suspendMainLoop(suspension, List.of(),
                calls, List.of(AssistantMessage.builder().content("").toolCalls(calls).build()), request, sink, 1, 1))
                .collectList().block();
        assertThat(events).extracting(AgentEvent::getType).containsExactly(AgentEvent.Type.ERROR);
        assertThat(request.getRun().isWaitingInput()).isFalse();
        verifyNoInteractions(questions, continuations);
    }

    @Test void suspensionPersistsPayloadAndCompletesTheStreamAsWaiting() throws Exception {
        var engine = engine();
        when(questions.pendingQuestion(any(), eq("q1")))
                .thenReturn(new AiChatQuestionService.Pending("q1", "chat_1", "run-1",
                        LocalDateTime.now().plusMinutes(10)));
        when(continuations.createWaitingWithFingerprint(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any())).thenReturn("committed");
        doThrow(new IllegalStateException("notice unavailable")).when(questions).notifySuspendedAsk("committed");
        var request = request();
        var messages = new ArrayList<Message>(List.of(new SystemMessage("system"), new UserMessage("hi"),
                AssistantMessage.builder().content("calling").toolCalls(List.of(
                        new AssistantMessage.ToolCall("call-1", "function", "askUser", "{}"),
                        new AssistantMessage.ToolCall("call-2", "function", "listHosts", "{}"))).build()));
        var suspension = new ToolDispatchLoop.Suspension("QUESTION", "q1",
                new AssistantMessage.ToolCall("call-1", "function", "askUser", "{}"), "stream-1",
                List.of(new AssistantMessage.ToolCall("call-2", "function", "listHosts", "{}")));
        var events = new ArrayList<AgentEvent>();
        request.getRun().events(Runnable::run, sink -> engine.suspendMainLoop(suspension, List.of(), List.of(
                suspension.pendingCall(), suspension.remainingCalls().get(0)),
                messages, request, sink, 1, 1)).doOnNext(events::add).blockLast();

        assertThat(events).extracting(AgentEvent::getType)
                .containsExactly(AgentEvent.Type.AWAITING_INPUT, AgentEvent.Type.DONE);
        assertThat(request.getRun().isWaitingInput()).isTrue();
        var order = inOrder(continuations, questions);
        order.verify(continuations).createWaitingWithFingerprint(eq("chat_1"), eq(1L), eq("run-1"), eq("MAIN"),
                eq("QUESTION"), eq("q1"), eq("call-1"), eq("askUser"), any(), any(AiChatContinuationService.Fingerprint.class),
                any());
        order.verify(questions).notifySuspendedAsk("committed");
    }

    @Test void failedAcknowledgementOnlyPublishesTheExactRecoveredAsk() throws Exception {
        var engine = engine();
        var suspension = new ToolDispatchLoop.Suspension("QUESTION", "q1",
                new AssistantMessage.ToolCall("call-1", "function", "askUser", "{}"), "stream-1", List.of());
        when(questions.pendingQuestion(any(), eq("q1")))
                .thenReturn(new AiChatQuestionService.Pending("q1", "chat_1", "run-1",
                        LocalDateTime.now().plusMinutes(10)));
        when(continuations.createWaitingWithFingerprint(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("commit unavailable"));
        when(questions.committedAsk(any(), eq("run-1"), eq("MAIN"), eq("QUESTION"), eq("q1"),
                eq("call-1"), eq("askUser"))).thenReturn(null, "recovered");
        for (boolean committed : List.of(false, true)) {
            var request = request();
            var events = request.getRun().events(Runnable::run, sink -> engine.suspendMainLoop(suspension, List.of(),
                    List.of(suspension.pendingCall()), List.of(new UserMessage("hi"), AssistantMessage.builder()
                            .content("").toolCalls(List.of(suspension.pendingCall())).build()), request, sink, 1, 1))
                    .collectList().block();
            assertThat(request.getRun().isWaitingInput()).isEqualTo(committed);
            if (committed) {
                verify(questions).notifySuspendedAsk("recovered");
                assertThat(events).extracting(AgentEvent::getType)
                        .containsExactly(AgentEvent.Type.AWAITING_INPUT, AgentEvent.Type.DONE);
            } else {
                verify(questions, never()).notifySuspendedAsk(any());
                assertThat(events).extracting(AgentEvent::getType).containsExactly(AgentEvent.Type.ERROR);
            }
        }
    }
}
