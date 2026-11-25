package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.adaptive.TaskType;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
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
        request.setContinuationTaskType(TaskType.EXECUTE);
        request.setContinuationFingerprint("fingerprint");
        request.setRun(new OrchestrationRun());
        return request;
    }

    private ContinuationResume resume() {
        return new ContinuationResume("c1", "QUESTION", "call-2", "askUser",
                "{\"status\":\"ANSWERED\",\"answer\":{\"values\":[\"yes\"]}}",
                2, 0, 1, "before",
                List.of(new ContinuationPayload.ToolCallPayload("call-1", "function", "listHosts", "{}"),
                        new ContinuationPayload.ToolCallPayload("call-2", "function", "askUser", "{}"),
                        new ContinuationPayload.ToolCallPayload("call-3", "function", "listHosts", "{}")),
                Map.of("call-1", "hosts"),
                TaskType.EXECUTE,
                new ContinuationPayload.GuardPayload(Map.of(), List.of()),
                List.of(new UserMessage("question")), null, null, -1);
    }

    @Test void replayUsesSavedResultsAndNeverReExecutesLaterCalls() throws Exception {
        var engine = engine();
        var messages = new ArrayList<Message>(resume().messages());
        var request = request();
        var events = new ArrayList<AgentEvent>();
        var callback = mock(org.springframework.ai.tool.ToolCallback.class);
        Flux.<AgentEvent>create(sink -> {
            engine.replaySuspendedTurn(resume(), Map.of("listHosts", callback), messages, request, sink,
                    new RepeatedToolCallGuard(0, Set.of()));
            sink.complete();
        }).subscribe(events::add);

        var tools = (ToolResponseMessage) messages.get(messages.size() - 1);
        assertThat(tools.getResponses()).extracting(ToolResponseMessage.ToolResponse::id)
                .containsExactly("call-1", "call-2", "call-3");
        assertThat(tools.getResponses().get(0).responseData()).isEqualTo("hosts");
        assertThat(tools.getResponses().get(1).responseData()).contains("ANSWERED");
        assertThat(tools.getResponses().get(2).responseData()).contains("NOT_EXECUTED");
        assertThat(events).anyMatch(event -> event.getType() == AgentEvent.Type.TOOL_RESULT);
        verify(callback, never()).call(anyString());
    }

    private void stubSelector(OrchestratorEngine engine) {
        var selector = (com.easyshell.server.ai.adaptive.ToolSetSelector)
                ReflectionTestUtils.getField(engine, "toolSetSelector");
        when(selector.selectTools(any(), any())).thenAnswer(call -> call.getArgument(1));
    }

    private ContinuationResume planResume(String answer, ExecutionPlan plan) {
        return new ContinuationResume("c1", "PLAN_CONFIRMATION", "", "plan", answer,
                0, 0, 0, "", List.of(), Map.of(), TaskType.EXECUTE,
                new ContinuationPayload.GuardPayload(Map.of(), List.of()), List.of(new UserMessage("go")),
                plan, null, -1);
    }

    @Test void confirmedPlanResumesDirectlyIntoThePlanExecutor() throws Exception {
        var engine = engine();
        var plan = ExecutionPlan.builder().summary("plan").requiresConfirmation(true)
                .steps(List.of(ExecutionPlan.PlanStep.builder().index(0).description("step").agent("operations").build()))
                .build();
        var request = request();
        request.setEnableTools(false);
        request.setResume(planResume("{\"status\":\"CONFIRMED\"}", plan));
        var executor = mock(PlanExecutor.class);
        ReflectionTestUtils.setField(engine, "planExecutor", executor);
        stubSelector(engine);
        var events = new ArrayList<AgentEvent>();

        Flux.<AgentEvent>create(sink -> engine.executeResumed(mock(org.springframework.ai.chat.model.ChatModel.class),
                request, null, sink, new java.util.concurrent.atomic.AtomicBoolean(false)))
                .doOnNext(events::add).blockLast();

        verify(executor).executePlan(eq(plan), eq(request), any(), any());
        assertThat(events).extracting(AgentEvent::getType)
                .contains(AgentEvent.Type.PLAN_CONFIRMED, AgentEvent.Type.DONE);
    }

    @Test void rejectedSuspendedPlanNeverRunsTheExecutor() throws Exception {
        var engine = engine();
        var plan = ExecutionPlan.builder().summary("plan").requiresConfirmation(true).steps(List.of()).build();
        var request = request();
        request.setEnableTools(false);
        request.setResume(planResume("{\"status\":\"REJECTED\"}", plan));
        var executor = mock(PlanExecutor.class);
        ReflectionTestUtils.setField(engine, "planExecutor", executor);
        stubSelector(engine);
        var events = new ArrayList<AgentEvent>();

        Flux.<AgentEvent>create(sink -> engine.executeResumed(mock(org.springframework.ai.chat.model.ChatModel.class),
                request, null, sink, new java.util.concurrent.atomic.AtomicBoolean(false)))
                .doOnNext(events::add).blockLast();

        verifyNoInteractions(executor);
        assertThat(events).extracting(AgentEvent::getType)
                .containsExactly(AgentEvent.Type.PLAN_REJECTED, AgentEvent.Type.DONE);
    }

    @Test void delegatedChildSuspensionRecordsTheParentContinuation() throws Exception {
        var engine = engine();
        when(continuations.activeRunId("child")).thenReturn("run-child");
        when(continuations.activeParentContinuationId("child")).thenReturn("parent-1");
        when(questions.pendingQuestion(any(), eq("q1")))
                .thenReturn(new AiChatQuestionService.Pending("q1", "child", "run-child",
                        LocalDateTime.now().plusMinutes(10)));
        var agent = new com.easyshell.server.ai.agent.AgentDefinition();
        agent.setName("operations"); agent.setSystemPrompt("system");
        agent.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        var suspension = new ToolDispatchLoop.Suspension("QUESTION", "q1",
                new AssistantMessage.ToolCall("call-1", "function", "askUser", "{}"), List.of());
        var events = new ArrayList<AgentEvent>();

        engine.suspendSubAgent(suspension, List.of(),
                List.of(suspension.pendingCall()),
                new ArrayList<>(List.of(new SystemMessage("system"), new UserMessage("task"))),
                new AiToolContext(1L, "ip", "child", new AiToolContext.Global()), agent,
                new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(
                        mock(org.springframework.ai.chat.model.ChatModel.class), "provider", "model"),
                new org.springframework.ai.tool.ToolCallback[0], 1, 0, 1,
                new StringBuilder("task"), new RepeatedToolCallGuard(0, Set.of()), events::add);

        assertThat(events).extracting(AgentEvent::getType)
                .contains(AgentEvent.Type.AWAITING_INPUT);
        verify(continuations).createWaitingWithFingerprint(eq("child"), eq(1L), eq("run-child"), eq("SUBAGENT"),
                eq("QUESTION"), eq("q1"), eq("call-1"), eq("askUser"), any(), any(), any(),
                eq("parent-1"));
    }

    @Test void synchronousPlanSuspendsTheParentOnTheChildWaitRecord() throws Exception {
        var engine = engine();
        var request = request();
        request.setDelegationWait(new OrchestratorRequest.DelegationWait(2, "child", "run-child", "child-c1"));
        when(continuations.find("child-c1")).thenReturn(new AiChatContinuationService.Row(
                "child-c1", "child", 1L, "run-child", "SUBAGENT", "QUESTION", "q1", "call-1",
                "askUser", "WAITING", 1L, 1, "{}", "fp", null, null,
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(10)));
        when(continuations.createWaitingWithFingerprint(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any())).thenReturn("parent-c1");
        var plan = ExecutionPlan.builder().summary("plan").steps(List.of(
                ExecutionPlan.PlanStep.builder().index(2).description("step").agent("operations").build())).build();
        var events = new ArrayList<AgentEvent>();

        Flux.<AgentEvent>create(sink -> engine.suspendParentPlan(plan,
                new ArrayList<>(List.of(new UserMessage("go"))), request, sink))
                .doOnNext(events::add).blockLast();

        assertThat(events).extracting(AgentEvent::getType)
                .containsExactly(AgentEvent.Type.AWAITING_INPUT, AgentEvent.Type.DONE);
        assertThat(request.getRun().isWaitingInput()).isTrue();
        verify(continuations).linkParent("child-c1", "parent-c1");
        verify(continuations).createWaitingWithFingerprint(eq("chat_1"), eq(1L), any(), eq("MAIN"), eq("QUESTION"),
                eq("child:child-c1"), eq("plan-step-2"), eq("delegateTask"), any(), any(AiChatContinuationService.Fingerprint.class),
                any(), isNull());
    }

    @Test void riskConfirmationSuspensionUsesTheDispatchTaskAsTheWaitRef() throws Exception {
        var engine = engine();
        when(continuations.pendingDispatch(any(), eq("task_1")))
                .thenReturn(new AiChatContinuationService.PendingDispatch("task_1", "run-1",
                        LocalDateTime.now().plusMinutes(10)));
        var request = request();
        var messages = new ArrayList<Message>(List.of(new UserMessage("run it")));
        var suspension = new ToolDispatchLoop.Suspension("RISK_CONFIRMATION", "task_1",
                new AssistantMessage.ToolCall("call-1", "function", "executeScript", "{}"),
                "stream-inv-1", List.of());
        var events = new ArrayList<AgentEvent>();
        Flux.<AgentEvent>create(sink -> engine.suspendMainLoop(suspension, List.of(),
                List.of(suspension.pendingCall()), messages, request, sink, 1, 0, 1,
                new StringBuilder("running"), new RepeatedToolCallGuard(0, Set.of())))
                .doOnNext(events::add).blockLast();

        assertThat(events).extracting(AgentEvent::getType)
                .containsExactly(AgentEvent.Type.AWAITING_INPUT, AgentEvent.Type.DONE);
        assertThat(events.get(0).getCallId()).isEqualTo("stream-inv-1");
        assertThat(request.getRun().isWaitingInput()).isTrue();
        verify(continuations).createWaitingWithFingerprint(eq("chat_1"), eq(1L), eq("run-1"), eq("MAIN"),
                eq("RISK_CONFIRMATION"), eq("task_1"), eq("call-1"), eq("executeScript"),
                any(), any(AiChatContinuationService.Fingerprint.class), any());
    }

    @Test void toolLoopChildWaitSuspendsParentAndLinksChildContinuation() throws Exception {
        var engine = engine();
        when(continuations.activeRunId("chat_1")).thenReturn("run-parent");
        when(continuations.find("child-c1")).thenReturn(new AiChatContinuationService.Row(
                "child-c1", "child", 1L, "run-child", "SUBAGENT", "RISK_CONFIRMATION", "task_1", "call-child",
                "executeScript", "WAITING", 1L, 1, "{}", "fp", null, null,
                LocalDateTime.now(), LocalDateTime.now().plusMinutes(10)));
        when(continuations.createWaitingWithFingerprint(eq("chat_1"), eq(1L), eq("run-parent"), eq("MAIN"),
                eq("QUESTION"), eq("child:child-c1"), eq("call-del"), eq("delegateTask"),
                any(), any(AiChatContinuationService.Fingerprint.class), any())).thenReturn("parent-c1");
        var request = request();
        var messages = new ArrayList<Message>(List.of(new UserMessage("delegate it")));
        var suspension = new ToolDispatchLoop.Suspension("QUESTION", "child:child-c1",
                new AssistantMessage.ToolCall("call-del", "function", "delegateTask", "{}"),
                "stream-del-1", List.of());
        var events = new ArrayList<AgentEvent>();

        Flux.<AgentEvent>create(sink -> engine.suspendMainLoop(suspension, List.of(),
                List.of(suspension.pendingCall()), messages, request, sink, 1, 0, 1,
                new StringBuilder("delegating"), new RepeatedToolCallGuard(0, Set.of())))
                .doOnNext(events::add).blockLast();

        assertThat(events).extracting(AgentEvent::getType)
                .containsExactly(AgentEvent.Type.AWAITING_INPUT, AgentEvent.Type.DONE);
        assertThat(events.get(0).getWaitRef()).isEqualTo("child:child-c1");
        assertThat(events.get(0).getCallId()).isEqualTo("stream-del-1");
        verify(continuations).linkParent("child-c1", "parent-c1");
    }

    @Test void suspensionPersistsPayloadAndCompletesTheStreamAsWaiting() throws Exception {
        var engine = engine();
        when(questions.pendingQuestion(any(), eq("q1")))
                .thenReturn(new AiChatQuestionService.Pending("q1", "chat_1", "run-1",
                        LocalDateTime.now().plusMinutes(10)));
        var request = request();
        var messages = new ArrayList<Message>(List.of(new SystemMessage("system"), new UserMessage("hi"),
                AssistantMessage.builder().content("calling").toolCalls(List.of(
                        new AssistantMessage.ToolCall("call-1", "function", "askUser", "{}"))).build()));
        var suspension = new ToolDispatchLoop.Suspension("QUESTION", "q1",
                new AssistantMessage.ToolCall("call-1", "function", "askUser", "{}"),
                List.of(new AssistantMessage.ToolCall("call-2", "function", "listHosts", "{}")));
        var events = new ArrayList<AgentEvent>();
        Flux.<AgentEvent>create(sink -> engine.suspendMainLoop(suspension, List.of(), List.of(
                suspension.pendingCall(), suspension.remainingCalls().get(0)),
                messages, request, sink, 1, 0, 1, new StringBuilder("calling"),
                new RepeatedToolCallGuard(0, Set.of()))).doOnNext(events::add).blockLast();

        assertThat(events).extracting(AgentEvent::getType)
                .containsExactly(AgentEvent.Type.AWAITING_INPUT, AgentEvent.Type.DONE);
        assertThat(request.getRun().isWaitingInput()).isTrue();
        verify(continuations).createWaitingWithFingerprint(eq("chat_1"), eq(1L), eq("run-1"), eq("MAIN"),
                eq("QUESTION"), eq("q1"), eq("call-1"), eq("askUser"), any(), any(AiChatContinuationService.Fingerprint.class),
                any());
    }
}
