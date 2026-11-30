package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.DelegateTaskTool;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * End-to-end persistence regression for P1-3 background sub-agent delegation and parent inbox
 * terminal notification (success, failure, cancellation, WAITING_INPUT -> resume, parent busy vs idle,
 * restart replay idempotency, and removal of getTaskResult from model tool registration).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class SubagentTerminalNotificationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @MockitoBean private StringRedisTemplate stringRedisTemplate;
    @MockitoBean private ChatModelFactory chatModelFactory;

    @Autowired private UserRepository userRepository;
    @Autowired private AiChatSessionRepository sessionRepository;
    @Autowired private DelegateTaskTool delegateTaskTool;
    @Autowired private AiDelegatedSessionService delegatedSessions;
    @Autowired private SubagentTerminalNotificationService notifications;
    @Autowired private OrchestratorEngine engine;
    @Autowired private AiChatRuns runs;
    @Autowired private AiChatQueueRepository queueRepository;
    @Autowired private AiChatQueueService queueService;
    @Autowired private AiChatContinuationService continuations;
    @Autowired private AiChatQuestionService questionService;
    @Autowired private AiChatService chatService;
    @Autowired private JdbcTemplate jdbc;

    private User activeUser;

    @BeforeEach
    void setUpUser() {
        User user = new User();
        user.setUsername("subnotif_" + UUID.randomUUID().toString().substring(0, 8));
        user.setPassword("{noop}unused");
        user.setRole("USER");
        user.setStatus(1);
        activeUser = userRepository.save(user);
    }

    private AiChatSession createParentSession() {
        AiChatSession session = new AiChatSession();
        session.setId("chat_subnotif_" + UUID.randomUUID().toString().substring(0, 12));
        session.setUserId(activeUser.getId());
        session.setTitle("Subagent parent");
        return sessionRepository.save(session);
    }

    private AgentDefinition operationsDef() {
        AgentDefinition def = new AgentDefinition();
        def.setName("operations");
        def.setSystemPrompt("You are operations sub-agent.");
        def.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        def.setModelProvider("mock");
        def.setModelName("mock-model");
        return def;
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse toolCallResponse(String callId, String toolName, String argsJson) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", toolName, argsJson)))
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    private SubagentTerminalNotificationService.Notification waitForDelivered(String childRunId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            var opt = notifications.findByChildRunId(childRunId);
            if (opt.isPresent() && "DELIVERED".equals(opt.get().state())) return opt.get();
            Thread.sleep(30);
        }
        return notifications.findByChildRunId(childRunId).orElse(null);
    }

    @Test
    void backgroundDelegationReturnsRunningImmediatelyExcludesGetTaskResultAndWakesIdleParentOnce() throws Exception {
        AiChatSession parent = createParentSession();
        AiToolContext parentCtx = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);

        // Model callbacks expose delegateTask but NOT getTaskResult.
        List<String> registeredToolNames = Arrays.stream(engine.executionCallbacks(parentCtx, true))
                .map(cb -> cb.getToolDefinition().name())
                .toList();
        assertThat(registeredToolNames).contains("delegateTask").doesNotContain("getTaskResult");

        CountDownLatch childEntered = new CountDownLatch(1);
        CountDownLatch releaseChild = new CountDownLatch(1);
        CountDownLatch parentConsumed = new CountDownLatch(1);
        AtomicInteger parentReceivedNotifications = new AtomicInteger();

        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            String history = inv.getArgument(0, Prompt.class).getInstructions().toString();
            if (history.contains("<background-result kind=\"subagent\"")) {
                parentReceivedNotifications.incrementAndGet();
                parentConsumed.countDown();
                return Flux.just(textResponse("已收到子任务汇报：磁盘使用率正常。"));
            }
            childEntered.countDown();
            assertThat(releaseChild.await(30, TimeUnit.SECONDS)).isTrue();
            return Flux.just(textResponse("子任务完成：磁盘占用 42%。"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);

        String rawAccepted = delegateTaskTool.forContext(parentCtx)
                .delegateTask("operations", "检查磁盘", "请检查磁盘占用", false);
        var accepted = JSON.readTree(rawAccepted);
        assertThat(accepted.path("status").asText()).isEqualTo("RUNNING");
        String childRunId = accepted.path("runId").asText();
        String childSessionId = accepted.path("childSessionId").asText();
        assertThat(childRunId).isNotBlank();
        assertThat(childSessionId).isNotBlank();
        assertThat(accepted.path("message").asText()).contains("<background-result kind=\"subagent\">");

        assertThat(childEntered.await(30, TimeUnit.SECONDS)).isTrue();
        releaseChild.countDown();

        var delivered = waitForDelivered(childRunId);
        assertThat(delivered).isNotNull();
        assertThat(delivered.terminalStatus()).isEqualTo("COMPLETED");
        assertThat(delivered.state()).isEqualTo("DELIVERED");
        assertThat(delivered.resultBody()).contains("磁盘占用 42%");
        assertThat(delivered.queueItemId()).isNotNull();

        // Trigger/verify idle parent wake consumes the notification once.
        if (!parentConsumed.await(10, TimeUnit.SECONDS)) {
            queueService.dispatchSession(parent.getId());
            assertThat(parentConsumed.await(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(parentReceivedNotifications.get()).isEqualTo(1);

        // Repeat delivery or replay is strictly a no-op and never delivers twice.
        assertThat(notifications.deliverPending(delivered.notificationId())).isFalse();
        assertThat(notifications.replayPending()).isZero();
        assertThat(notifications.listByParentSession(parent.getId())).hasSize(1);
    }

    @Test
    void failedAndCancelledChildrenDeliverSingleTerminalNotification() throws Exception {
        AiChatSession parent = createParentSession();
        AiToolContext parentCtx = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);

        // 1. Failed child run
        ChatModel failingModel = mock(ChatModel.class);
        when(failingModel.stream(any(Prompt.class))).thenReturn(Flux.error(new IllegalStateException("upstream down")));
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(failingModel, "mock", "mock-model"));
        var failedResult = delegatedSessions.delegate(parentCtx, operationsDef(), "failing check", "run fail", true, true);
        var failedNotif = waitForDelivered(failedResult.runId());
        assertThat(failedNotif).isNotNull();
        assertThat(failedNotif.terminalStatus()).isEqualTo("FAILED");
        assertThat(failedNotif.state()).isEqualTo("DELIVERED");

        // 2. Cancelled child run
        CountDownLatch started = new CountDownLatch(1);
        ChatModel slowModel = mock(ChatModel.class);
        when(slowModel.stream(any(Prompt.class))).thenAnswer(inv -> {
            started.countDown();
            return Flux.never();
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(slowModel, "mock", "mock-model"));
        var cancelledResult = delegatedSessions.delegate(parentCtx, operationsDef(), "cancel check", "run slow", true, true);
        assertThat(started.await(30, TimeUnit.SECONDS)).isTrue();
        runs.stop(cancelledResult.runId());

        var cancelledNotif = waitForDelivered(cancelledResult.runId());
        assertThat(cancelledNotif).isNotNull();
        assertThat(cancelledNotif.terminalStatus()).isEqualTo("CANCELLED");
        assertThat(cancelledNotif.state()).isEqualTo("DELIVERED");
    }

    @Test
    void waitingInputIsNotTerminalAndResumedChildDeliversTerminalNotificationOnce() throws Exception {
        AiChatSession parent = createParentSession();
        AiToolContext parentCtx = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);

        ChatModel model = mock(ChatModel.class);
        AtomicInteger childCalls = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            String history = inv.getArgument(0, Prompt.class).getInstructions().toString();
            if (history.contains("<background-result kind=\"subagent\"")) {
                return Flux.just(textResponse("父会话已收到恢复后的子任务终态结果。"));
            }
            if (childCalls.incrementAndGet() == 1) {
                return Flux.just(toolCallResponse("call-ask-bg", "askUser",
                        "{\"question\":\"是否继续清理？\",\"options\":[\"继续\",\"取消\"]}"));
            }
            return Flux.just(textResponse("子任务经用户确认后执行成功。"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);

        var started = delegatedSessions.delegate(parentCtx, operationsDef(), "interactive subtask", "ask then finish", true, true);

        // Wait until child reaches WAITING_INPUT.
        long deadline = System.currentTimeMillis() + 10_000;
        AiChatRuns.Snapshot childSnap = null;
        while (System.currentTimeMillis() < deadline) {
            childSnap = runs.snapshot(started.runId());
            if (childSnap.finalized()) break;
            Thread.sleep(30);
        }
        assertThat(childSnap).isNotNull();
        assertThat(childSnap.status()).isEqualTo("WAITING_INPUT");

        // WAITING_INPUT MUST NOT emit a terminal notification!
        assertThat(notifications.findByChildRunId(started.runId())).isEmpty();
        assertThat(notifications.listByParentSession(parent.getId())).isEmpty();

        // User answers the child question -> resumes child -> child completes -> delivers terminal notification to parent!
        var cont = continuations.findActiveBySession(started.childSessionId());
        assertThat(cont).isNotNull();
        var answered = questionService.answer(
                cont.waitRef(),
                new AiChatQuestionService.AnswerRequest("ANSWER", List.of("继续"), null, 1L),
                activeUser.getId(),
                "127.0.0.1");
        String resumedRunId = answered.resumedRunId();
        if (resumedRunId == null) {
            var claimed = continuations.claimReady(cont.id());
            assertThat(claimed).isNotNull();
            resumedRunId = chatService.resumeChatRun(claimed.id());
        }
        assertThat(resumedRunId).isNotBlank();

        var delivered = waitForDelivered(resumedRunId);
        assertThat(delivered).isNotNull();
        assertThat(delivered.terminalStatus()).isEqualTo("COMPLETED");
        assertThat(delivered.state()).isEqualTo("DELIVERED");
        assertThat(delivered.resultBody()).contains("子任务经用户确认后执行成功");
        assertThat(notifications.listByParentSession(parent.getId())).hasSize(1);
    }

    @Test
    void parentBusyReceivesNotificationAsSteerWithoutSecondParentRunAndReplayIsIdempotent() throws Exception {
        AiChatSession parent = createParentSession();
        CountDownLatch parentIter1Entered = new CountDownLatch(1);
        CountDownLatch releaseParentIter1 = new CountDownLatch(1);
        AtomicInteger parentSteerReceived = new AtomicInteger();

        ChatModel model = mock(ChatModel.class);
        AtomicInteger parentSteps = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            String history = inv.getArgument(0, Prompt.class).getInstructions().toString();
            int step = parentSteps.incrementAndGet();
            if (step == 1) {
                parentIter1Entered.countDown();
                assertThat(releaseParentIter1.await(30, TimeUnit.SECONDS)).isTrue();
                return Flux.just(toolCallResponse("c-parent-1", "calculate", "{\"expression\":\"1+1\"}"));
            }
            if (history.contains("<background-result kind=\"subagent\"") && history.contains("busy-child-output")) {
                parentSteerReceived.incrementAndGet();
            }
            return Flux.just(textResponse("父会话在边界内合并了子任务结果。"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);

        AiChatRequest parentReq = new AiChatRequest();
        parentReq.setSessionId(parent.getId());
        parentReq.setMessage("主任务进行中");
        parentReq.setEnableTools(true);
        parentReq.setSkipPlanning(true);
        var parentRun = chatService.startRun(parentReq, activeUser.getId(), "127.0.0.1");
        assertThat(parentIter1Entered.await(30, TimeUnit.SECONDS)).isTrue();

        // While parent run is OPEN, deliver a child terminal notification -> must enter inbox as STEER, NOT open 2nd parent run!
        String notifId = notifications.recordAndDeliver(
                parent.getId(), "child_busy_1", "run_busy_1",
                activeUser.getId(), "127.0.0.1", "operations", "busy check",
                "COMPLETED", "busy-child-output");
        assertThat(notifId).isNotBlank();
        var stored = notifications.findByChildRunId("run_busy_1").orElseThrow();
        assertThat(stored.state()).isEqualTo("DELIVERED");
        var queueRow = queueRepository.find(stored.queueItemId(), activeUser.getId()).orElseThrow();
        assertThat(queueRow.delivery()).isEqualTo(AiChatQueueRepository.DELIVERY_STEER);

        // Release parent iteration 1 -> parent picks up the steer notification at iteration 2 boundary in the SAME run!
        releaseParentIter1.countDown();
        long deadline = System.currentTimeMillis() + 10_000;
        AiChatRuns.Snapshot parentFinal = null;
        while (System.currentTimeMillis() < deadline) {
            parentFinal = runs.snapshot(parentRun.runId());
            if (parentFinal.finalized()) break;
            Thread.sleep(30);
        }
        assertThat(parentFinal).isNotNull();
        assertThat(parentFinal.status()).isEqualTo("COMPLETED");
        assertThat(parentSteerReceived.get()).isEqualTo(1);

        // Restart replay & UNKNOWN / WAITING_INPUT safety checks:
        assertThat(notifications.record(parent.getId(), "c_unk", "r_unk", activeUser.getId(), "127.0.0.1",
                "operations", "unk", "UNKNOWN", "never")).isNull();
        assertThat(notifications.record(parent.getId(), "c_wait", "r_wait", activeUser.getId(), "127.0.0.1",
                "operations", "wait", "WAITING_INPUT", "never")).isNull();
        assertThat(notifications.record(parent.getId(), "c_int", "r_int", activeUser.getId(), "127.0.0.1",
                "operations", "int", "INTERRUPTED", "never")).isNull();

        // Simulate a PENDING notification surviving process restart: replay delivers once and never re-runs child.
        jdbc.update("INSERT INTO ai_chat_subagent_notification "
                + "(notification_id,parent_session_id,child_session_id,child_run_id,user_id,source_ip,agent_name,description,terminal_status,result_body,state) "
                + "VALUES ('subnotif_restart_1',?,'c_restart','r_restart',?,'127.0.0.1','operations','after restart','COMPLETED','replayed result','PENDING')",
                parent.getId(), activeUser.getId());
        assertThat(notifications.replayPending()).isEqualTo(1);
        assertThat(notifications.replayPending()).isZero();
        var replayed = notifications.findByChildRunId("r_restart").orElseThrow();
        assertThat(replayed.state()).isEqualTo("DELIVERED");
        assertThat(replayed.queueItemId()).isNotNull();
    }
}
