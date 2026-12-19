package com.easyshell.server.ai.service;

import com.easyshell.server.ai.ModelReply;
import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.capability.SessionToolBindings;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.tool.WorkflowDraftTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * End-to-end persistence regression for P0 global BUILD sub-agent startup and resume.
 * Exercises real Spring wiring: AiSessionAccess, WorkflowDraftApplicationService, WorkflowDraftTool,
 * AiDelegatedSessionWriter, AiDelegatedSessionService, OrchestratorEngine, AiChatContinuationService,
 * AiChatQuestionService, and AiChatService.resumeChatRun on H2/Flyway with a simulated ChatModel.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.jpa.hibernate.ddl-auto=none")
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class GlobalSubAgentStartupTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl();
        registry.add("spring.datasource.url", () -> url);
    }

    private static final Set<String> WORKFLOW_DRAFT_TOOLS = Set.of(
            "createWorkflowDraft", "readWorkflow", "validateWorkflowDefinition", "saveWorkflowDraft");

    @MockitoBean private StringRedisTemplate stringRedisTemplate;
    @MockitoBean private ChatModelFactory chatModelFactory;
    @MockitoBean private ResourceAgentService resourceAgentService;
    // A resumed child can enqueue a separate parent turn. Keep it from using the next test's model stub.
    @MockitoBean private SubagentTerminalNotificationService subagentNotifications;

    @Autowired private UserRepository userRepository;
    @Autowired private AiChatSessionRepository sessionRepository;
    @Autowired private AiChatMessageRepository messageRepository;
    @Autowired private AiDelegatedSessionService delegatedSessions;
    @Autowired private SessionToolBindings bindings;
    @Autowired private OrchestratorEngine engine;
    @Autowired private AiSessionAccess sessionAccess;
    @Autowired private AiChatRuns runs;
    @Autowired private AiChatContinuationService continuations;
    @Autowired private AiChatQuestionService questionService;
    @Autowired private AiChatService chatService;
    @Autowired private JdbcTemplate jdbc;

    private User activeUser;

    @BeforeEach
    void setUpUser() {
        // Unknown capacity is distinct from the numeric mock default of zero (tools disabled).
        when(chatModelFactory.maxTools(any(), any())).thenReturn(null);
        String username = "subagent_p0_" + UUID.randomUUID().toString().substring(0, 8);
        User user = new User();
        user.setUsername(username);
        user.setPassword("{noop}unused");
        user.setRole("USER");
        user.setStatus(1);
        activeUser = userRepository.save(user);
    }

    private AiChatSession createGlobalParentSession() {
        AiChatSession parent = new AiChatSession();
        parent.setId("chat_p0_" + UUID.randomUUID().toString().substring(0, 12));
        parent.setUserId(activeUser.getId());
        parent.setTitle("Global parent");
        return sessionRepository.save(parent);
    }

    private AgentDefinition operationsDefinition() {
        AgentDefinition def = new AgentDefinition();
        def.setName("operations");
        def.setSystemPrompt("You are an operations sub-agent.");
        def.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        def.setModelProvider("mock");
        def.setModelName("mock-model");
        def.setMaxIterations(5);
        return def;
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private AiChatRuns.Snapshot awaitFinalized(String runId) {
        return await().atMost(10, TimeUnit.SECONDS)
                .until(() -> runs.snapshot(runId), AiChatRuns.Snapshot::finalized);
    }

    private static ChatResponse toolCallResponse(String callId, String toolName, String argsJson) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", toolName, argsJson)))
                .build();
        return ModelReply.completed(message);
    }

    @Test
    void globalBuildSubAgentEntersSessionAndIterationAndCompletesReadOnlyStep() {
        AiChatSession parent = createGlobalParentSession();
        AiToolContext parentContext = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);

        ChatModel model = mock(ChatModel.class);
        AtomicInteger calls = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            int step = calls.incrementAndGet();
            if (step == 1) {
                return Flux.just(toolCallResponse("call-calc-1", "utilities",
                        "{\"operation\":\"calculate\",\"arguments\":{\"expression\":\"19+23\"}}"));
            }
            Prompt prompt = inv.getArgument(0);
            String history = prompt.getInstructions().toString();
            assertThat(history).contains("42");
            return Flux.just(textResponse("Read-only calculation confirmed: 42"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));

        var receipt = delegatedSessions.delegate(parentContext, operationsDefinition(), "read-only check", "Compute 19+23");
        assertThat(jdbc.queryForList("""
                SELECT m.content FROM ai_chat_input i JOIN ai_chat_message m ON m.id=i.message_id
                    AND m.session_id=i.session_id AND m.role='user'
                JOIN ai_chat_run_attempt a ON a.session_id=i.session_id AND a.run_id=i.run_id
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.user_id=i.execution_user_id
                JOIN ai_chat_session s ON s.id=i.session_id AND s.parent_session_id=i.source_ref
                WHERE i.session_id=? AND i.source_ref=? AND i.run_id=? AND i.execution_user_id=?
                    AND i.input_kind='DELEGATION' AND i.delivery='DIRECT' AND i.requested_by IS NULL
                """, String.class, receipt.childSessionId(), parent.getId(), receipt.runId(), activeUser.getId()))
                .containsExactly("Compute 19+23");
        var snapshot = awaitFinalized(receipt.runId());
        var result = delegatedSessions.result(parentContext, receipt.runId());
        assertThat(result.childSessionId()).isEqualTo(receipt.childSessionId());
        assertThat(result.status()).isEqualTo("COMPLETED");
        assertThat(result.content()).contains("Read-only calculation confirmed: 42");
        assertThat(calls.get()).isEqualTo(2);
        var traces = jdbc.queryForList("""
                SELECT e.card_json FROM ai_chat_evidence_ref e JOIN ai_chat_run_attempt a
                  ON e.session_id=a.session_id AND e.run_id=a.run_id AND e.turn_id=a.turn_id
                  AND e.message_id=a.assistant_message_id
                WHERE e.session_id=? AND e.run_id=? AND e.kind='TRACE' AND e.answer_final=TRUE ORDER BY e.id
                """, String.class, receipt.childSessionId(), receipt.runId());
        assertThat(traces).hasSize(2).allSatisfy(trace -> assertThat(trace).contains("utilities", "provided", "schemaBytes")
                .doesNotContain("19+23", "expression"));

        List<String> eventTypes = snapshot.events().stream()
                .map(e -> e.event().path("type").asText())
                .toList();
        assertThat(eventTypes).contains("SESSION", "ITERATION_START", "TOOL_CALL", "TOOL_RESULT", "CONTENT", "DONE");
        assertThat(eventTypes).doesNotContain("ERROR");

        // Child session remains read-only for direct user admission (requireUserWritable intact).
        AiChatSession persistedChild = sessionRepository.findById(result.childSessionId()).orElseThrow();
        assertThat(persistedChild.getParentSessionId()).isEqualTo(parent.getId());
        assertThatThrownBy(() -> sessionAccess.requireRunnable(result.childSessionId(), activeUser.getId()))
                .isInstanceOf(ChatAdmissionRejection.class)
                .hasMessageContaining("read-only");

        // Sub-agent tool set never registers top-level-only workflow draft tools.
        AiToolContext childContext = new AiToolContext(
                activeUser.getId(), "127.0.0.1", result.childSessionId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);
        List<String> subAgentTools = engine.subAgentToolNames(childContext, operationsDefinition().getPermissions());
        assertThat(subAgentTools).contains("utilities").doesNotContainAnyElementsOf(WORKFLOW_DRAFT_TOOLS);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void globalBuildSubAgentSuspendsForQuestionAndResumesWithConsistentToolSet(boolean thinking) throws Exception {
        AiChatSession parent = createGlobalParentSession();
        AiToolContext parentContext = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);

        ChatModel model = mock(ChatModel.class);
        if (thinking) when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder()
                .baseUrl("https://api.deepseek.com/v1").model("deepseek-v4-pro").build());
        AtomicInteger calls = new AtomicInteger();
        var resumed = new AtomicReference<Prompt>();
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            int step = calls.incrementAndGet();
            if (step == 1) {
                var ask = toolCallResponse("call-ask-1", "askUser",
                        "{\"question\":\"Proceed with check?\",\"options\":[\"yes\",\"no\"]}");
                if (!thinking) return Flux.just(ask);
                var reasoning = AssistantMessage.builder().reasoning(ReasoningPart.of("private pre-pause reasoning")).build();
                return Flux.just(new ChatResponse(List.of(new Generation(reasoning))), ask);
            }
            resumed.set(inv.getArgument(0));
            return Flux.just(textResponse("Sub-agent resumed and finished after confirmation."));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));

        var definition = operationsDefinition();
        definition.setReasoningEffort("low");
        var receipt = delegatedSessions.delegate(parentContext, definition, "interactive check",
                "Ask user before finishing", null, List.of("listRecentTasks"), List.of());
        awaitFinalized(receipt.runId());
        var suspended = delegatedSessions.result(parentContext, receipt.runId());
        assertThat(suspended.childSessionId()).isEqualTo(receipt.childSessionId());
        assertThat(suspended.status()).isEqualTo("WAITING_INPUT");
        assertThatThrownBy(() -> delegatedSessions.delegate(parentContext, definition, "more", "do not insert",
                receipt.childSessionId(), List.of(), List.of())).isInstanceOf(AiDelegatedSessionService.Rejected.class);
        assertThat(messageRepository.findBySessionIdOrderByCreatedAtAsc(receipt.childSessionId()))
                .extracting(AiChatMessage::getContent).doesNotContain("do not insert");
        var continuation = continuations.findActiveBySession(suspended.childSessionId());
        assertThat(continuation).isNotNull();
        assertThat(continuation.loopKind()).isEqualTo("SUBAGENT");
        assertThat(continuation.waitKind()).isEqualTo("QUESTION");
        assertThat(continuation.state()).isEqualTo(AiChatContinuationService.WAITING);
        assertThat(continuations.payload(continuation).loop().reasoningEffort()).isEqualTo("low");
        definition.setReasoningEffort("high");

        // Answer the persisted question -> transitions continuation to READY -> resumes via AiChatService.resumeChatRun.
        var answerResult = questionService.answer(
                continuation.waitRef(),
                new AiChatQuestionService.AnswerRequest("ANSWER", List.of("yes"), null, 1L),
                activeUser.getId(),
                "127.0.0.1");

        String resumedRunId = answerResult.resumedRunId();
        if (resumedRunId == null) {
            var claimed = continuations.claimReady(continuation.id());
            assertThat(claimed).isNotNull();
            resumedRunId = chatService.resumeChatRun(claimed.id());
        }
        assertThat(resumedRunId).isNotBlank();

        // Wait for the resumed child run to finalize cleanly (not STALE and not FAILED).
        var finalSnapshot = awaitFinalized(resumedRunId);
        assertThat(finalSnapshot.status()).isEqualTo("COMPLETED");
        assertThat(finalSnapshot.content()).contains("Sub-agent resumed and finished after confirmation.");
        assertThat(ChatModelFactory.replaysOpenAiToolReasoning(resumed.get().getOptions())).isEqualTo(thinking);
        var history = resumed.get().getInstructions();
        assertThat(provided(resumed.get())).hasSize(18).contains("listRecentTasks", "manageTools", "notebook");
        if (thinking) {
            assertThat(((OpenAiChatOptions) resumed.get().getOptions()).getReasoningEffort()).isEqualTo("low");
            assertThat(history).noneMatch(m -> m instanceof AssistantMessage || m instanceof ToolResponseMessage);
            assertThat(history.toString()).doesNotContain("Proceed with check?", "private pre-pause reasoning");
            assertThat(history.stream().filter(m -> "pending askUser answer".equals(
                    m.getMetadata().get(ContinuationPayload.REFERENCE))).map(Message::getText).toList())
                    .singleElement().asString().contains("call-ask-1", "\"values\":[\"yes\"]");
            assertThat(history.stream().filter(m -> "prior tool outcomes".equals(
                    m.getMetadata().get(ContinuationPayload.REFERENCE))).map(Message::getText).toList())
                    .singleElement().asString().contains("call-ask-1", "askUser", "ANSWERED").doesNotContain("yes");
        } else {
            assertThat(history.stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                    .flatMap(m -> m.getResponses().stream()).map(ToolResponseMessage.ToolResponse::responseData).toList())
                    .singleElement().asString().contains("\"yes\"");
        }

        var updatedContinuation = continuations.find(continuation.id());
        assertThat(updatedContinuation.state()).isEqualTo(AiChatContinuationService.RESUMED);
        assertThat(updatedContinuation.successorRunId()).isEqualTo(resumedRunId);
        continuations.repairOrphanedWaitingRuns();
        assertThat(runs.snapshot(updatedContinuation.suspendedRunId()).status()).isEqualTo("WAITING_INPUT");
        assertThat(calls.get()).isEqualTo(2);
    }

    private static List<String> provided(Prompt prompt) {
        return ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                .map(callback -> callback.getToolDefinition().name()).toList();
    }

    @Test void explicitNewChildSelectionAndIdleFollowUpUseOnlyTheChildTranscriptAndBindings() {
        var parent = createGlobalParentSession();
        var context = new AiToolContext(activeUser.getId(), "ip", parent.getId(), new AiToolContext.Global());
        var empty = bindings.open(parent.getId(), List.of());
        var secret = new AiChatMessage();
        secret.setSessionId(parent.getId());
        secret.setRole("user");
        secret.setContent("private-parent-only");
        messageRepository.save(secret);
        var model = mock(ChatModel.class);
        var prompts = new java.util.concurrent.CopyOnWriteArrayList<Prompt>();
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            prompts.add(inv.getArgument(0));
            return Flux.just(switch (prompts.size()) {
                case 1 -> toolCallResponse("unbind", "manageTools", "{\"operation\":\"unbind\",\"ids\":[\"listHosts\"]}");
                case 2 -> textResponse("child evidence");
                default -> textResponse("follow-up done");
            });
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        var agent = operationsDefinition();
        var initial = delegatedSessions.delegate(context, agent, "task", "first child request token=private", null,
                List.of("listRecentTasks"), List.of("clusters.manual"));
        assertThat(awaitFinalized(initial.runId()).status()).isEqualTo("COMPLETED");
        String id = initial.childSessionId();
        assertThat(provided(prompts.get(0))).contains("listHosts", "askUser", "delegateTask", "notebook", "sessionTodos",
                "findFiles", "readFile", "readKnowledgeBlock", "utilities", "listRecentTasks", "getClusterDetail",
                "toolCatalog", "manageTools").doesNotContain("getHostMetrics", "calculate");
        assertThat(provided(prompts.get(1))).doesNotContain("listHosts");
        var selected = bindings.open(id, List.of());
        assertThat(selected.revision()).isEqualTo(2);
        var unrelated = new AiToolContext(activeUser.getId(), "ip", createGlobalParentSession().getId(), context.scope());
        for (var caller : List.of(unrelated, context.withExecutionMode(ChatExecutionMode.PLAN))) {
            assertThatThrownBy(() -> delegatedSessions.delegate(caller, agent, "another", "wrong target", id,
                    List.of(), List.of())).isInstanceOf(AiDelegatedSessionService.Rejected.class);
        }
        assertThatThrownBy(() -> delegatedSessions.delegate(context, agent, "task", "wrong selection", id,
                List.of("listHosts"), List.of())).isInstanceOf(AiDelegatedSessionService.Rejected.class);
        var next = delegatedSessions.delegate(context, agent, "again", "second child request", id, List.of(), List.of());
        assertThat(next.childSessionId()).isEqualTo(id);
        assertThat(next.runId()).isNotEqualTo(initial.runId());
        assertThat(awaitFinalized(next.runId()).status()).isEqualTo("COMPLETED");
        assertThat(prompts).hasSize(3);
        assertThat(provided(prompts.get(2))).isEqualTo(provided(prompts.get(1)));
        assertThat(prompts.get(2).getInstructions()).extracting(Message::getText)
                .containsSubsequence("first child request token=***", "child evidence", "second child request")
                .doesNotContain("private-parent-only", "wrong selection", "wrong target");
        var inputs = jdbc.queryForList("""
                SELECT message_id FROM ai_chat_input WHERE session_id=? AND execution_user_id=?
                  AND input_kind='DELEGATION' AND source_ref=? AND run_id IN (?,?) ORDER BY id
                """, Long.class, id, activeUser.getId(), parent.getId(), initial.runId(), next.runId());
        assertThat(inputs).hasSize(2).doesNotContain(secret.getId());
        for (int i = 0; i < prompts.size(); i++) {
            assertThat(prompts.get(i).getInstructions()).extracting(Message::getText)
                    .contains("first child request token=***").doesNotContain("first child request token=private", "private-parent-only");
            var ids = prompts.get(i).getInstructions().stream()
                    .map(message -> message.getMetadata().get(ContinuationPayload.USER_MESSAGE_ID))
                    .filter(java.util.Objects::nonNull).toList();
            assertThat(ids).isEqualTo(i < 2 ? List.of(inputs.get(0)) : inputs);
        }
        assertThat(bindings.open(id, List.of())).isEqualTo(selected);
        assertThat(bindings.open(parent.getId(), List.of())).isEqualTo(empty);
    }

    @Test void invalidOrOversizedSelectionsRollBackTheWholeChildAdmission() {
        var parent = createGlobalParentSession();
        var context = new AiToolContext(activeUser.getId(), "ip", parent.getId(), new AiToolContext.Global());
        var agent = operationsDefinition();
        agent.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"},{\"tool\":\"getHostMetrics\",\"action\":\"deny\"}]");
        assertThatThrownBy(() -> delegatedSessions.delegate(context, agent, "a", "invalid", null,
                List.of("listRecentTasks", "getHostMetrics"), List.of())).isInstanceOf(AiDelegatedSessionService.Rejected.class)
                .hasCauseInstanceOf(ChatAdmissionRejection.class);
        when(chatModelFactory.maxTools(any(), any())).thenReturn(17);
        assertThatThrownBy(() -> delegatedSessions.delegate(context, agent, "b", "oversize", null,
                List.of("listRecentTasks"), List.of())).isInstanceOf(AiDelegatedSessionService.Rejected.class)
                .hasCauseInstanceOf(com.easyshell.server.ai.capability.TurnToolContext.OfferTooLarge.class);
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_session WHERE parent_session_id=?", parent.getId())).isEmpty();
        org.mockito.Mockito.verify(chatModelFactory, org.mockito.Mockito.never()).resolveModel(any(), any());
    }

    private AiToolContext createChild(AiToolContext parent, String description, String prompt) {
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> Flux.just(textResponse("done")));
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        var result = delegatedSessions.delegate(parent, operationsDefinition(), description, prompt);
        assertThat(awaitFinalized(result.runId()).status()).isEqualTo("COMPLETED");
        return new AiToolContext(parent.userId(), parent.sourceIp(), result.childSessionId(),
                parent.scope(), parent.executionMode());
    }

    @Test
    void topLevelGlobalBuildStillRegistersWorkflowDraftToolsAndPlanAndBoundPathsDoNotRegress() {
        AiChatSession parent = createGlobalParentSession();

        // 1. Top-level global BUILD session still registers all 4 trusted workflow draft tools.
        AiToolContext topLevelBuild = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.BUILD);
        ToolCallback[] topCallbacks = engine.executionCallbacks(topLevelBuild, true);
        List<String> draftToolNames = Arrays.stream(topCallbacks)
                .filter(WorkflowDraftTool::isTrustedCallback)
                .map(cb -> cb.getToolDefinition().name())
                .toList();
        assertThat(draftToolNames).containsExactlyInAnyOrderElementsOf(WORKFLOW_DRAFT_TOOLS);
        assertThat(Arrays.stream(topCallbacks).map(callback -> callback.getToolDefinition().name()))
                .contains("addHost", "requestRemoveHost");

        // 2. Calling executionCallbacks(child, true) directly still fails closed via requireUserWritable.
        AiToolContext buildChild = createChild(topLevelBuild, "child", "prompt");
        assertThatThrownBy(() -> engine.executionCallbacks(buildChild, true))
                .isInstanceOf(ChatAdmissionRejection.class)
                .hasMessageContaining("read-only");

        // 3. PLAN mode child session still registers read-only plan tools without draft tools or failures.
        AiToolContext topLevelPlan = new AiToolContext(
                activeUser.getId(), "127.0.0.1", parent.getId(), new AiToolContext.Global(), ChatExecutionMode.PLAN);
        AiToolContext planChild = createChild(topLevelPlan, "plan child", "analyze");
        List<String> planChildTools = engine.subAgentToolNames(planChild, operationsDefinition().getPermissions());
        assertThat(planChildTools).contains("utilities", "executeScript").doesNotContainAnyElementsOf(WORKFLOW_DRAFT_TOOLS);
        assertThat(planChildTools.stream().filter("searchKnowledge"::equals)).hasSize(1);

        // 4. Bound resource scope child session does not regress.
        String resourceAgentId = "res_p0_" + UUID.randomUUID().toString().substring(0, 8);
        String hostId = "agent_p0_" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO resource_ai_agent(id, resource_type, resource_id, resource_generation, display_name, template_key, archived, created_at) "
                + "VALUES (?, 'HOST', ?, 1, 'Host P0', 'operations', FALSE, NOW(6))", resourceAgentId, hostId);
        var scope = new ResourceScope(resourceAgentId, ResourceType.HOST, hostId, 1, activeUser.getId(), "127.0.0.1",
                List.of(new ResourceScope.HostTarget(hostId, 1)));
        when(resourceAgentService.requireExactReadScopeInCurrentTransaction(scope)).thenReturn(scope);
        when(resourceAgentService.revalidateReadScope(scope)).thenReturn(scope);
        when(resourceAgentService.requireExactReadScopesInCurrentTransaction(List.of(scope))).thenReturn(List.of(scope));
        when(resourceAgentService.revalidateReadScopes(List.of(scope))).thenReturn(List.of(scope));
        AiChatSession boundParent = new AiChatSession();
        boundParent.setId("chat_p0_bound_" + UUID.randomUUID().toString().substring(0, 8));
        boundParent.setUserId(activeUser.getId());
        boundParent.setResourceAgentId(resourceAgentId);
        boundParent.setTitle("Bound parent");
        sessionRepository.save(boundParent);
        AiToolContext boundContext = new AiToolContext(
                activeUser.getId(), "127.0.0.1", boundParent.getId(), new AiToolContext.Resource(scope), ChatExecutionMode.BUILD);
        AiToolContext boundChild = createChild(boundContext, "bound child", "inspect");
        List<String> boundChildTools = engine.subAgentToolNames(boundChild, operationsDefinition().getPermissions());
        assertThat(boundChildTools).isNotEmpty().doesNotContainAnyElementsOf(WORKFLOW_DRAFT_TOOLS);
    }
}
