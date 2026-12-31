package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ModelReply;
import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.easyshell.server.monitor.service.MonitorCustomReadOnlyScript;
import com.easyshell.server.monitor.service.MonitorProbeExecutor;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.support.AiLifecycleDatabase;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false",
        "easyshell.ai.ops.wakeup-ms=250", "easyshell.ai.ops.collector-approval-ms=500",
        "easyshell.ai.ops.repair-reconcile-ms=500",
        // Keep private draft replies from consuming another test's model mock.
        "easyshell.chat.draft-receipt-interval-ms=3600000"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AiOpsNetworkLifecycleIntegrationTest {
    private static final String OPS = "/api/v1/ai/ops";
    private static final Duration TIMEOUT = Duration.ofSeconds(25);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        AiLifecycleDatabase.OPS.configure(registry);
    }

    @TestBean DispatchConfirmationHmac dispatchConfirmationHmac;
    static DispatchConfirmationHmac dispatchConfirmationHmac() {
        return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
    }

    @MockitoBean StringRedisTemplate redis;
    @MockitoBean ChatModelFactory models;
    @MockitoSpyBean AiChatContinuationService continuations;
    @MockitoSpyBean MonitorProbeExecutor executor;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired AgentRepository agents;
    @Autowired ClusterRepository clusters;
    @Autowired ClusterMembershipService memberships;
    @Autowired TransactionTemplate transactions;
    @Autowired AiOpsTargets opsTargets;
    @Autowired AiOpsNativeMonitors nativeMonitors;
    @Autowired AiOpsNativeMonitorAccess nativeAccess;
    @Autowired AiOpsPlans opsPlans;
    @Autowired MonitorTriggerCommands monitorTriggers;
    @Autowired com.easyshell.server.ai.capability.SessionToolBindings bindings;
    @Autowired AiOpsAutoApproval opsAutoApproval;
    @Autowired com.easyshell.server.ai.service.AiChatService chat;
    @Autowired AiOpsFollowUps followUps;
    @MockitoSpyBean AiOpsIncidentContext incidentContext;
    @Autowired AiOpsRules opsRules;
    @Autowired SessionMutationLease sessionMutationLease;
    @Autowired com.easyshell.server.service.DispatchConfirmationService confirmations;
    @Autowired HostIdentityService identities;
    @MockitoSpyBean AgentWebSocketHandler agentHandler;
    @Autowired JwtUtils jwt;
    @LocalServerPort int port;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void planReceiptIsActorScopedAndStaleFormsCannotRestoreApprovals() throws Exception {
        String owner = createActorToken();
        String peer = createActorToken();
        String key = UUID.randomUUID().toString();
        String create = OPS + "/plans";
        String receipt = create + "/submission/" + key;
        var body = new java.util.HashMap<String, Object>(Map.of("name", "Watch", "objective", "Observe uptime",
                "networkTargets", List.of("https://example.test"), "autoConfigure", false, "enabled", false));
        var submission = Map.of("Idempotency-Key", key);
        var accepted = submitPlan(owner, create, body, submission, 200);
        long id = accepted.required("id").asLong();
        String path = create + "/" + id;
        long version = accepted.required("version").asLong();
        assertThat(accepted.required("approvalRevision").asLong()).isZero();
        assertThat(accepted.required("autoApproveLevels")).isEmpty();
        assertThat(accepted.has("monitoring")).isFalse();
        assertThat(request(owner, path, null)).isEqualTo(accepted);
        assertThat(request(owner, create, null).required(0)).isEqualTo(accepted);
        assertThat(withoutMonitoring(monitoring(owner, receipt, 0, 0))).isEqualTo(accepted);
        assertThat(send(peer, receipt, null).statusCode()).isEqualTo(404);
        body.put("name", " Watch ");
        assertThat(submitPlan(owner, create, body, submission, 200)).isEqualTo(accepted);
        assertThat(submitPlan(peer, create, body, submission, 200).required("id").asLong()).isNotEqualTo(id);
        assertThat(submitPlan(owner, create, body, Map.of("Idempotency-Key", UUID.randomUUID().toString()), 200)
                .required("id").asLong()).isNotEqualTo(id);
        body.put("name", "Rename from a stale tab");
        body.put("autoApproveLevels", List.of("HIGH"));
        submitPlan(owner, create, body, submission, 409);

        // Neither the plan version nor the approval revision can stand in for the other.
        String current = Long.toString(version);
        submitPlan(owner, path, body, Map.of("X-Approval-Revision", "0"), 409);
        submitPlan(owner, path, body, Map.of("X-Plan-Version", Long.toString(version + 1), "X-Approval-Revision", "0"), 409);
        submitPlan(owner, path, body, Map.of("X-Plan-Version", current), 409);
        assertThat(send(owner, path + "/auto-approve", Map.of("version", version, "levels", List.of("HIGH")))
                .statusCode()).isEqualTo(409);
        var enabled = submitPlan(owner, path, body, Map.of("X-Plan-Version", current, "X-Approval-Revision", "0"), 200);
        assertThat(enabled.required("approvalRevision").asLong()).isOne();
        assertThat(enabled.required("version").asLong()).isEqualTo(version);
        assertThat(enabled.required("autoApproveLevels").required(0).asText()).isEqualTo("HIGH");
        assertThat(enabled.required("incidentScriptLevels")).isEmpty();
        var off = request(owner, path + "/auto-approve",
                Map.of("version", version, "levels", List.of(), "approvalRevision", 1));
        assertThat(off.required("approvalRevision").asLong()).isEqualTo(2);
        body.put("name", "Late rename");
        var stale = Map.of("X-Plan-Version", current, "X-Approval-Revision", "1");
        submitPlan(owner, path, body, stale, 409);
        body.put("enabled", true);
        submitPlan(owner, path, body, stale, 409);
        assertThat(send(owner, path + "/auto-approve", Map.of("version", version, "levels", List.of("LOW"),
                "approvalRevision", 1)).statusCode()).isEqualTo(409);
        body.put("enabled", false);
        body.remove("autoApproveLevels");
        submitPlan(owner, path, body, Map.of(), 409);
        var renamed = submitPlan(owner, path, body, Map.of("X-Plan-Version", current), 200);
        assertThat(renamed.required("approvalRevision").asLong()).isEqualTo(2);
        assertThat(renamed.required("version").asLong()).isEqualTo(version);
        assertThat(renamed.required("autoApproveLevels")).isEmpty();
        assertThat(withoutMonitoring(monitoring(owner, receipt, 0, 0))).isEqualTo(renamed);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start WHERE plan_id=?", Integer.class, id)).isZero();
    }

    private JsonNode monitoring(String token, String receipt, int active, int sampled) throws Exception {
        var result = request(token, receipt, null);
        assertThat(result.required("monitoring")).isEqualTo(json.createObjectNode()
                .put("activeRules", active).put("sampledRules", sampled));
        return result;
    }

    private JsonNode withoutMonitoring(JsonNode receipt) {
        return ((ObjectNode) receipt).without("monitoring");
    }

    private JsonNode submitPlan(String token, String path, Object body, Map<String, String> headers, int status) throws Exception {
        var request = authenticatedRequest(token, path).header("Content-Type", "application/json")
                .method(path.endsWith("/plans") ? "POST" : "PUT",
                        HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        headers.forEach(request::header);
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s: %s", path, response.body()).isEqualTo(status);
        return json.readTree(response.body()).path("data");
    }

    @Test
    void legacyMonitorAndRuleEndpointsRequireThePlanOwnerEvenForVisibleHosts() throws Exception {
        var owner = createActorToken();
        var peer = createActorToken();
        String host = "ops-private-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        var plan = request(owner, OPS + "/plans", Map.of("name", "Private", "objective", "Observe",
                "targetType", "agent", "targetIds", List.of(host), "enabled", true, "autoConfigure", false));
        String path = OPS + "/plans/" + plan.required("id").asLong();
        assertThat(request(peer, OPS + "/plans", null)).isEmpty();
        assertThat(request(owner, OPS + "/plans", null).required(0).required("wakeEnabled").asBoolean()).isTrue();
        for (var resource : List.of("/rules", "/monitors")) {
            assertThat(request(owner, path + resource, null)).isEmpty();
            assertThat(send(peer, path + resource, null).statusCode()).isEqualTo(403);
            assertThat(send(peer, path + resource + "/1/run", Map.of()).statusCode()).isEqualTo(403);
        }
        assertThat(send(peer, path + "/run", Map.of()).statusCode()).isEqualTo(403);
        var delete = authenticatedRequest(peer, path).DELETE().build();
        assertThat(http.send(delete, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
        assertThat(request(owner, path, null).required("id")).isEqualTo(plan.required("id"));
    }

    @Test
    void pendingConfigurationOwnsItsSelectionBeforeCommitAndRollsBackTogether() {
        long actor = createActor().getId();
        var reservation = transactions.execute(status -> {
            var input = new AiOpsModels.PlanInput("Reservation", "Watch availability", null,
                    List.of(), List.of(), true, false, List.of(), null, null, List.of(),
                    List.of("https://fixture.invalid/health"), true);
            var plan = opsPlans.create(actor, input);
            String session = plan.initializationSessionId();
            assertThat(jdbc.queryForObject("SELECT status FROM ai_ops_start WHERE session_id=? AND run_id IS NULL",
                    String.class, session)).isEqualTo("PENDING");
            var selection = bindings.current(session);
            assertThat(selection.revision()).isOne();
            assertThat(selection.tools()).extracting(tool -> tool.capabilityKey()).hasSize(18)
                    .contains("describeOpsPlan", "findOpsMonitorSources", "listOpsNetworkMonitors", "notebook")
                    .doesNotContain("listOpsRules", "toolCatalog", "manageTools");
            var empty = bindings.replace(session, selection.revision(), List.of());
            assertThat(bindings.open(session, selection.tools())).isEqualTo(empty);
            status.setRollbackOnly();
            return session;
        });
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_session WHERE id=?", reservation)).isEmpty();
        assertThat(jdbc.queryForList("SELECT plan_id FROM ai_ops_start WHERE session_id=?", reservation)).isEmpty();
        assertThat(jdbc.queryForList("SELECT revision FROM ai_chat_session_tool_binding WHERE session_id=?", reservation)).isEmpty();
    }

    @Test
    void manualRunReusesOneActiveConfigurationAndPreservesTheLiteralObjective() throws Exception {
        String token = createActorToken();
        String host = "ops-manual-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        String objective = "@record:ops:42";
        var model = mock(ChatModel.class);
        var subscribed = new CompletableFuture<Prompt>();
        var reply = Sinks.<ChatResponse>one();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            return reply.asMono().doOnSubscribe(ignored -> subscribed.complete(prompt)).flux();
        });
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "configuration"));
        when(models.getContextWindowSize(any())).thenReturn(32_000);

        var plan = submitPlan(token, OPS + "/plans", Map.of("name", "Manual setup", "objective", objective,
                "targetType", "agent", "targetIds", List.of(host), "enabled", true, "autoConfigure", false),
                Map.of("Idempotency-Key", UUID.randomUUID().toString()), 200);
        long id = plan.required("id").asLong();
        long actor = plan.required("actorId").asLong();
        assertThat(plan.required("objective").asText()).isEqualTo(objective);
        assertThat(plan.path("initializationSessionId").asText(null)).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_start WHERE plan_id=?", Integer.class, id)).isZero();

        var launch = authenticatedRequest(token, OPS + "/plans/" + id + "/run")
                .header("X-Plan-Version", plan.required("version").asText())
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        String session;
        String run;
        try {
            var start = runConfiguration(launch);
            session = start.required("sessionId").asText();
            assertThat(start.required("status").asText()).isEqualTo("PENDING");
            var prompt = subscribed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertManualConfiguration(prompt, plan, host, objective);
            run = jdbc.queryForObject("SELECT run_id FROM ai_ops_start WHERE session_id=? AND status='RUNNING'",
                    String.class, session);
            assertThat(run).isNotBlank();
            var reused = runConfiguration(launch);
            assertThat(reused.required("sessionId").asText()).isEqualTo(session);
            assertThat(reused.required("runId").asText()).isEqualTo(run);
            assertThat(reused.required("status").asText()).isEqualTo("RUNNING");
        } finally {
            reply.tryEmitValue(new ChatResponse(List.of(new Generation(new AssistantMessage("No changes made.")))));
        }
        awaitCompleted(session);
        assertRecoveredModel(token, session, "configuration");
        verify(model).stream(any(Prompt.class));
        verify(agentHandler, never()).dispatchJobDetailed(eq(host), any(), any(), anyInt(), anyLong(), anyBoolean());
        assertThat(jdbc.queryForList("SELECT id FROM ai_ops_plan WHERE actor_id=?", Long.class, actor)).containsExactly(id);
        assertThat(jdbc.queryForList("SELECT session_id FROM ai_ops_start WHERE plan_id=?", String.class, id))
                .containsExactly(session);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_turn WHERE session_id=?", Integer.class, session)).isOne();
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_run_attempt WHERE session_id=?", String.class, session))
                .containsExactly(run);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_shell_invocation WHERE session_id=?",
                Integer.class, session)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM task WHERE created_by=?", Integer.class, actor)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE agent_id=?", Integer.class, host)).isZero();
    }

    private JsonNode runConfiguration(HttpRequest launch) throws Exception {
        var response = http.send(launch, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s", response.body()).isEqualTo(200);
        var envelope = json.readTree(response.body());
        assertThat(envelope.required("code").asInt()).as("%s", response.body()).isEqualTo(200);
        return envelope.required("data");
    }

    private void assertManualConfiguration(Prompt prompt, JsonNode plan, String host, String objective)
            throws Exception {
        assertThat(prompt.getInstructions().stream().filter(UserMessage.class::isInstance)).hasSize(1);
        assertThat(prompt.getSystemMessage().getText()).contains(BuiltinPrompt.CONFIGURATION.content())
                .doesNotContain(objective, BuiltinPrompt.INCIDENT.content());
        var task = json.readTree(prompt.getUserMessage().getText());
        var start = task.required("start");
        assertThat(start.required("action").asText()).isEqualTo("CONFIGURE_EXISTING_PLAN");
        assertThat(start.required("trigger").asText()).isEqualTo("MANUAL_RUN");
        assertThat(start.required("requestedBy").asText()).isEqualTo("PLAN_OWNER");
        assertThat(start.required("actingAs").asText()).isEqualTo("PLAN_OWNER");
        assertThat(start.required("runner").asText()).isEqualTo("OPS_WORKER");
        assertThat(start.required("planId")).isEqualTo(plan.required("id"));
        assertThat(start.required("planVersion")).isEqualTo(plan.required("version"));
        var scope = task.required("scope");
        assertThat(scope.required("mode").asText()).isEqualTo("BUILD");
        assertThat(scope.required("generalShell")).isEqualTo(json.getNodeFactory().booleanNode(false));
        assertThat(scope.required("networkTargets")).isEqualTo(json.createArrayNode());
        assertThat(scope.required("hosts")).hasSize(1);
        var target = scope.required("hosts").required(0);
        assertThat(target.required("id").asText()).isEqualTo(host);
        assertThat(target.required("generation").asLong()).isEqualTo(identities.activeGeneration(host).orElseThrow());
        assertThat(task.required("input").required("kind").asText()).isEqualTo("TASK_START");
        assertThat(task.required("input").required("objective").asText()).isEqualTo(objective);

        // The restricted core still describes executeScript, but the configuration cannot dispatch it.
        assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks())
                .extracting(tool -> tool.getToolDefinition().name()).containsExactlyInAnyOrder(
                        "askUser", "delegateTask", "notebook", "sessionTodos", "findFiles", "readFile", "searchKnowledge",
                        "readKnowledgeBlock", "webSearch", "fetchUrl", "utilities", "listHosts", "listClusters", "executeScript",
                        "getTaskDetail", "toolCatalog", "manageTools", "describeOpsPlan", "findOpsMonitorSources", "listOpsRules");
    }

    @Test
    void configurationQuestionKeepsTheSameSessionUntilItsResumedTurnCompletes() throws Exception {
        String token = createActorToken();
        String host = "ops-ask-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        var model = mock(ChatModel.class);
        var prompts = new ConcurrentLinkedQueue<Prompt>();
        var done = new ChatResponse(List.of(new Generation(new AssistantMessage("Configuration complete."))));
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            prompts.add(prompt);
            if (prompts.size() > 1) return Flux.just(done);
            return Flux.just(toolCall("ops-config-question", "askUser",
                    Map.of("question", "Which retention period?", "options", List.of("One week", "One month"))));
        });
        when(model.call(any(Prompt.class))).thenReturn(done);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "configuration"));
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        var plan = request(token, OPS + "/plans", Map.of("name", "Configuration wait", "objective", "Pick retention",
                "targetType", "agent", "targetIds", List.of(host), "enabled", true));
        String planPath = OPS + "/plans/" + plan.required("id").asLong();
        String session = plan.required("initializationSessionId").asText();
        assertThat(plan.required("configuration").required("status").asText()).isEqualTo("PENDING");
        var savedSession = request(token, "/api/v1/ai/chat/sessions/" + session, null).required("session");
        assertThat(savedSession.required("id").asText()).isEqualTo(session);
        assertThat(savedSession.required("title").asText()).isEqualTo("Operations plan configuration: Configuration wait");
        String setupPath = OPS + "/configurations/" + session;
        assertThat(request(token, setupPath, null).path("planName").asText()).isEqualTo("Configuration wait");
        var other = send(createActorToken(), setupPath, null);
        assertThat(json.readTree(other.body()).path("code").asInt()).isEqualTo(404);
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(
                request(token, planPath, null).path("configuration").path("status").asText()).isEqualTo("WAITING"));
        var stillWaiting = request(token, planPath + "/run", Map.of());
        assertThat(stillWaiting.required("sessionId").asText()).isEqualTo(session);
        assertThat(stillWaiting.required("status").asText()).isEqualTo("WAITING");
        var question = request(token, "/api/v1/ai/chat/questions?sessionId=" + session, null).required(0);

        var edited = opsPlans.update(plan.required("actorId").asLong(), plan.required("id").asLong(),
                new AiOpsModels.PlanInput("Renamed while waiting", "Pick retention", "agent", List.of(host), List.of(),
                        true, true, List.of("inapp"), null, null, null));
        assertThat(edited.name()).isEqualTo("Renamed while waiting");
        assertThat(edited.notifyCompleted()).isTrue();
        assertThat(edited.version()).isEqualTo(plan.required("version").asLong());
        assertThat(edited.configuration().sessionId()).isEqualTo(session);
        assertThat(edited.configuration().status()).isEqualTo("WAITING");
        assertThat(request(token, "/api/v1/ai/chat/questions?sessionId=" + session, null).required(0)).isEqualTo(question);

        var firstSend = sendChatRun(token, session, "Start over");
        var secondSend = sendChatRun(token, session, "Do something else");
        for (var send : List.of(firstSend, secondSend)) {
            assertThat(json.readTree(send.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).body()).path("code").asInt())
                    .isEqualTo(409);
        }
        assertThat(request(token, "/api/v1/ai/chat/questions?sessionId=" + session, null).required(0)).isEqualTo(question);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_attempt WHERE session_id=?", Integer.class, session))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message WHERE session_id=? AND role='user'",
                Integer.class, session)).isEqualTo(1);
        assertThat(prompts).hasSize(1);
        var task = json.readTree(prompts.element().getUserMessage().getText());
        assertThat(task.at("/start/trigger").asText()).isEqualTo("AUTO_CONFIGURE");
        assertThat(task.at("/start/planId")).isEqualTo(plan.required("id"));
        assertThat(task.at("/input/objective").asText()).isEqualTo("Pick retention");

        request(token, "/api/v1/ai/chat/questions/" + question.required("id").asText() + "/answer",
                Map.of("action", "ANSWER", "values", List.of("One week"), "expectedVersion", question.required("version").asLong()));
        await().atMost(TIMEOUT).untilAsserted(() -> {
            var setup = request(token, planPath, null).required("configuration");
            assertThat(setup.required("status").asText()).isEqualTo("COMPLETED");
            String finalRunId = setup.required("runId").asText();
            assertThat(finalRunId).isNotEqualTo(stillWaiting.required("runId").asText());
            assertThat(request(token, "/api/v1/ai/chat/runs/" + finalRunId, null).path("content").asText())
                    .contains("Configuration complete.");
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_attempt WHERE session_id=?", Integer.class, session))
                .isEqualTo(2);
        assertThat(prompts).hasSize(2);
        for (Prompt prompt : prompts) {
            assertThat(json.readTree(prompt.getUserMessage().getText())).isEqualTo(task);
            assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks())
                    .extracting(tool -> tool.getToolDefinition().name()).contains("describeOpsPlan", "askUser");
        }
        var responses = List.copyOf(prompts).get(1).getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream())
                .filter(response -> "ops-config-question".equals(response.id())).toList();
        assertThat(responses).hasSize(1);
        assertThat(responses.get(0).name()).isEqualTo("askUser");
        var answer = json.readTree(responses.get(0).responseData());
        assertThat(answer.required("questionId")).isEqualTo(question.required("id"));
        assertThat(answer.required("status").asText()).isEqualTo("ANSWERED");
        assertThat(answer.at("/answer/values")).isEqualTo(json.valueToTree(List.of("One week")));
        await().atMost(TIMEOUT).until(() -> !sessionMutationLease.isHeld(session));
        var followUp = sendChatRun(token, session, "Thanks").get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        assertThat(json.readTree(followUp.body()).path("code").asInt()).isEqualTo(200);
        await().atMost(TIMEOUT).until(() -> !sessionMutationLease.isHeld(session));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void disablingWakeOrPlanClosesTheConfigurationQuestionAndItsRun(boolean wakeOnly) throws Exception {
        String token = createActorToken();
        String host = "ops-cancel-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(toolCall("setup", "askUser",
                Map.of("question", "Which interval?", "options", List.of("5m", "10m")))));
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "configuration"));
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        var created = request(token, OPS + "/plans", Map.of("name", "Question cancellation", "objective", "Pick interval",
                "targetType", "agent", "targetIds", List.of(host), "enabled", true));
        long planId = created.required("id").asLong();
        String session = created.required("initializationSessionId").asText();
        String questions = "/api/v1/ai/chat/questions";
        await().atMost(TIMEOUT).until(() -> "WAITING".equals(opsPlans.detail(planId).configuration().status())
                && !sessionMutationLease.isHeld(session));
        var original = request(token, questions + "?sessionId=" + session, null).required(0);
        String id = original.required("id").asText();
        String run = "/api/v1/ai/chat/runs/" + original.required("runId").asText();
        assertThat(request(token, run, null).required("status").asText()).isEqualTo("WAITING_INPUT");
        var plan = opsPlans.detail(planId);
        if (wakeOnly) {
            monitorTriggers.wake(plan.actorId(), planId, plan.wakeVersion(), false);
        } else {
            opsPlans.setEnabled(plan.actorId(), new AiOpsModels.PlanSwitch(false, List.of(new AiOpsModels.PlanRevision(
                    planId, plan.version(), plan.wakeVersion(), plan.approvalRevision()))));
        }
        assertThat(request(token, OPS + "/configurations/" + session, null).at("/configuration/status").asText())
                .isEqualTo("CANCELLED");
        assertThat(request(token, questions + "?sessionId=" + session, null)).isEmpty();
        var snapshot = request(token, "/api/v1/ai/chat/sessions/" + session + "/snapshot?includeWork=false", null);
        assertThat(snapshot.required("questions")).isEmpty();
        var history = request(token, questions + "/history?sessionId=" + session, null);
        assertThat(snapshot.required("history")).isEqualTo(history);
        assertThat(history.required(0).required("id").asText()).isEqualTo(id);
        assertThat(history.required(0).required("state").asText()).isEqualTo("CANCELLED");
        var decision = send(token, questions + "/" + id + "/answer", Map.of("action", "ANSWER",
                "values", List.of("5m"), "expectedVersion", original.required("version").asLong()));
        assertThat(json.readTree(decision.body()).path("code").asInt()).isEqualTo(409);
        assertThat(continuations.findByWaitRef(id).state()).isEqualTo("CANCELLED");
        assertThat(request(token, run, null).required("status").asText()).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_turn WHERE session_id=?", String.class, session))
                .isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_attempt WHERE session_id=?", Integer.class, session))
                .isOne();
    }

    @Test
    void openingAConfigurationWithoutAModelKeepsItsGoalReadableAndCannotStartAClientRun() throws Exception {
        String token = createActorToken();
        String goal = "Check HTTP availability";
        when(models.resolveModel(any(), any())).thenThrow(new IllegalStateException("No model"));
        assertThatThrownBy(() -> models.resolveModel(null, null)).isInstanceOf(IllegalStateException.class);
        var plan = request(token, OPS + "/plans", Map.of("name", "Unavailable model", "objective", goal,
                "networkTargets", List.of("https://status.example.test/health"), "enabled", true));
        String session = plan.required("initializationSessionId").asText();

        var response = sendChatRun(token, session, goal).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        assertThat(json.readTree(response.body()).path("code").asInt()).isEqualTo(409);
        await().atMost(TIMEOUT).untilAsserted(() -> {
            var setup = request(token, OPS + "/configurations/" + session, null);
            assertThat(setup.path("objective").asText()).isEqualTo(goal);
            assertThat(setup.path("configuration").path("status").asText()).isEqualTo("FAILED");
            assertThat(setup.path("configuration").path("error").asText()).isEqualTo("AI_OPS_MODEL_UNAVAILABLE");
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_run_attempt WHERE session_id=?", Integer.class, session))
                .isZero();
    }

    @Test
    void membershipUnderRemovalCannotAuthorizeASendClaim() throws Exception {
        String host = "ops-race-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        long clusterId = createCluster(host);
        long actor = createActor().getId();
        var plan = new AiOpsModels.PlanInput("Membership race", "Check scope", "cluster",
                List.of(String.valueOf(clusterId)), List.of(), true, false, List.of(), null, null, List.of());
        assertThat(Boolean.TRUE.equals(transactions.execute(tx -> opsTargets.lockSendTarget(plan, actor, host)))).isTrue();

        var removed = new CompletableFuture<Void>();
        var commit = new CompletableFuture<Void>();
        var deletion = CompletableFuture.runAsync(() -> transactions.executeWithoutResult(tx -> {
            memberships.removeAgent(clusterId, host);
            removed.complete(null);
            commit.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join();
        }));
        try {
            removed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThatThrownBy(() -> transactions.execute(tx -> opsTargets.lockSendTarget(plan, actor, host)))
                    .isInstanceOf(OpsAdmissionBusy.class);
        } finally {
            commit.complete(null);
            deletion.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }
        assertThat(Boolean.FALSE.equals(transactions.execute(tx -> opsTargets.lockSendTarget(plan, actor, host)))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configurationCreatesTrialsAndEnablesAManagedProbeThroughTheClusterAndAgent(boolean custom) throws Exception {
        String token = createActorToken();
        String host = "ops-rule-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        long clusterId = createCluster(host);
        var frames = new LinkedBlockingQueue<JsonNode>();
        WebSocket agent = connectAgent(host, frames);
        try {
            await().atMost(TIMEOUT).until(() -> agentHandler.isAgentConnected(host));
            String collector = custom ? AiOpsCollectors.CUSTOM_SHELL : MonitorReadOnlyProbeScripts.DISK_ROOT_PERCENT;
            String source = "awk 'NR == 1 { print $1 / 3600 }' /proc/uptime";
            var definition = new java.util.HashMap<String, Object>(Map.of(
                    "name", custom ? "Uptime" : "Root usage", "collector", collector, "comparator", "GTE",
                    "threshold", 75, "intervalSeconds", 86400, "timeoutSeconds", 5, "enabled", false,
                    "reason", "Check the requested signal"));
            if (custom) {
                definition.put("scriptContent", source);
                definition.put("metricUnit", "h");
            }
            var model = mock(ChatModel.class);
            var trialFinished = new CompletableFuture<Void>();
            var ruleId = new CompletableFuture<Long>();
            var done = new ChatResponse(List.of(new Generation(new AssistantMessage("Monitoring is active."))));
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                var response = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                        .map(ToolResponseMessage.class::cast).reduce((previous, latest) -> latest);
                if (response.isEmpty()) {
                    if (ruleId.isDone()) return Flux.just(done);
                    if (!custom) return Flux.just(toolCall("initial-read", "describeOpsPlan", Map.of()));
                    return Flux.just(bindGroup(prompt, "ops.rules"));
                }
                var tool = response.orElseThrow().getResponses().get(0);
                return switch (tool.name()) {
                    case "describeOpsPlan" -> {
                        assertThat(json.readTree(tool.responseData()).required("hosts").has(host)).isTrue();
                        yield Flux.just(toolCall("disk-threshold", "askUser", Map.of("question", "Root usage threshold?",
                                "options", List.of("75%", "85%"))));
                    }
                    case "askUser" -> {
                        assertThat(json.readTree(tool.responseData()).at("/answer/values/0").asText()).isEqualTo("75%");
                        assertThat(prompt.getInstructions()).anySatisfy(message -> {
                            assertThat(message.getMetadata()).containsEntry("easyshellReference", "current configuration scope at resume");
                            assertThat(message.getText()).contains(host, "\"hostWritesAllowed\":true");
                        });
                        yield Flux.just(toolCall("fresh-rules", "listOpsRules", Map.of()));
                    }
                    case "listOpsRules" -> {
                        assertThat(tool.responseData()).isEqualTo("[]");
                        yield Flux.just(bindGroup(prompt, "ops.rules"));
                    }
                    case "manageTools" -> {
                        assertBound(prompt, tool, "createOpsRule", "tryOpsRule", "readOpsRuleSample", "setOpsRuleEnabled");
                        yield Flux.just(toolCall("create-collector", "createOpsRule", Map.of("rule", definition)));
                    }
                    case "createOpsRule" -> {
                        var created = json.readTree(tool.responseData());
                        assertThat(created.at("/collectorTrial/status").asText()).isEqualTo("TRIAL_REQUIRED");
                        assertThat(frames).isEmpty();
                        long id = created.required("id").asLong();
                        ruleId.complete(id);
                        yield Flux.just(toolCall("trial-collector", "tryOpsRule", Map.of("ruleId", id, "agentId", host)));
                    }
                    case "tryOpsRule" -> {
                        trialFinished.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                        yield Flux.just(toolCall("read-trial", "readOpsRuleSample", Map.of("ruleId", ruleId.join(), "agentId", host)));
                    }
                    case "readOpsRuleSample" -> {
                        var reading = json.readTree(tool.responseData());
                        assertThat(reading.required("status").asText()).isEqualTo("HEALTHY");
                        assertThat(reading.required("observedAt").isTextual()).isTrue();
                        assertThat(reading.at("/metrics/value/value").asDouble()).isEqualTo(42);
                        assertThat(reading.at("/metrics/value/unit").asText()).isEqualTo(custom ? "h" : "%");
                        yield Flux.just(toolCall("enable-collector", "setOpsRuleEnabled",
                                Map.of("ruleId", ruleId.join(), "enabled", true, "reason", "Trial produced a valid value")));
                    }
                    default -> Flux.just(done);
                };
            });
            when(model.call(any(Prompt.class))).thenReturn(done);
            when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "collector"));
            when(models.getContextWindowSize(any())).thenReturn(32_000);
            var plan = request(token, OPS + "/plans", Map.of("name", "Cluster capacity",
                    "objective", custom ? "Investigate uptime of 75 hours or more" : "Monitor disk usage",
                    "targetType", "cluster", "targetIds", List.of(String.valueOf(clusterId)), "enabled", true));
            String planPath = OPS + "/plans/" + plan.required("id").asLong();
            assertThat(request(token, planPath + "/hosts", null)).isEqualTo(json.valueToTree(List.of(host)));
            if (!custom) {
                String questions = "/api/v1/ai/chat/questions";
                String session = plan.required("initializationSessionId").asText();
                var pending = await().atMost(TIMEOUT).until(() -> request(token, questions + "?sessionId=" + session, null),
                        rows -> rows.size() == 1).required(0);
                assertThat(frames).isEmpty();
                request(token, questions + "/" + pending.required("id").asText() + "/answer", Map.of(
                        "action", "ANSWER", "values", List.of("75%"), "expectedVersion", pending.required("version").asLong()));
            }
            var trial = frames.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(trial).isNotNull();
            assertThat(trial.path("script").asText()).isEqualTo(custom
                    ? MonitorCustomReadOnlyScript.compile(source) : MonitorReadOnlyProbeScripts.script(collector));
            returnSuccess(agent, trial, "42\n");
            long id = ruleId.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_ops_rule_instance i JOIN monitor_probe_run r ON r.probe_id=i.probe_id
                    WHERE i.rule_id=? AND r.status='HEALTHY' AND r.trusted=FALSE
                    """, Integer.class, id)).isEqualTo(1));
            trialFinished.complete(null);
            await().atMost(TIMEOUT).untilAsserted(() -> {
                assertThat(request(token, planPath, null).path("configuration").path("status").asText()).isEqualTo("COMPLETED");
                assertThat(request(token, planPath + "/rules", null).required(0).required("enabled").asBoolean()).isTrue();
            });
            var sampling = frames.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(sampling).isNotNull();
            returnSuccess(agent, sampling, custom ? "80\n" : "42\n");
            if (custom) {
                await().atMost(TIMEOUT).untilAsserted(() -> {
                    var incidentRows = incidents(token, plan.required("id").asLong());
                    assertThat(incidentRows).hasSize(1);
                    var trigger = incidentRows.required(0).required("trigger");
                    assertThat(trigger.required("value").asDouble()).isEqualTo(80);
                    assertThat(trigger.required("unit").asText()).isEqualTo("h");
                });
                awaitCompleted(incidents(token, plan.required("id").asLong()).required(0).required("sessionId").asText());
            }
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_ops_rule_instance i JOIN monitor_probe_observation o ON o.probe_id=i.probe_id
                    WHERE i.rule_id=? AND i.agent_id=? AND i.generation=1
                    """, Integer.class, id, host)).isEqualTo(custom ? 0 : 1));
        } finally {
            agent.abort();
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "true, true"})
    void authoredShellTrialsOnlyAfterOwnerOrPlanApproval(boolean automatic, boolean followUp) throws Exception {
        runCollector(automatic, followUp, false);
    }

    @Test
    void earlyCollectorDecisionSurvivesConsentReplacementBeforeSuspension() throws Exception {
        runCollector(false, false, true);
    }

    private record CollectorPlan(JsonNode plan, String key) {}

    private CollectorPlan confirmCollectorDraft(String token, String host) throws Exception {
        var response = sendChatRun(token, Map.of("message", "Prepare an idle time monitor", "targetAgentIds", List.of(host),
                "autoApprove", Map.of("mode", "BACKEND", "levels", List.of("HIGH")))).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        var turn = json.readTree(response.body()).required("data");
        String origin = turn.required("sessionId").asText();
        awaitCompleted(origin);
        var evidence = request(token, "/api/v1/ai/chat/sessions/" + origin + "/evidence?runId="
                + turn.required("runId").asText(), null);
        var forms = evidence.required("items").valueStream().filter(item -> "FORM".equals(item.path("kind").asText())).toList();
        assertThat(forms).hasSize(1);
        var draft = forms.get(0).required("value");
        assertThat(draft.required("type").asText()).isEqualTo("OPS_PLAN");
        String key = draft.required("id").asText();
        String path = "/api/v1/ai/chat/drafts/" + key;
        ObjectNode fields = draft.required("fields").deepCopy();
        fields.put("objective", "Watch idle seconds").put("enabled", true);
        var saved = submitPlan(token, path, Map.of("version", draft.required("version"), "fields", fields), Map.of(), 200);
        assertThat(request(token, OPS + "/plans", null)).isEmpty();
        ObjectNode input = saved.required("fields").deepCopy();
        var plan = submitPlan(token, OPS + "/plans", input.put("autoConfigure", true), Map.of("Idempotency-Key", key,
                "X-Chat-Draft", key, "X-Chat-Draft-Version", saved.required("version").asText()), 200);
        assertThat(request(token, path, null).required("businessId")).isEqualTo(plan.required("id"));
        assertThat(plan.required("objective").asText()).isEqualTo("Watch idle seconds");
        assertThat(plan.required("initializationSessionId").asText()).isNotBlank().isNotEqualTo(origin);
        assertThat(plan.required("autoApproveLevels")).isEmpty();
        return new CollectorPlan(plan, key);
    }

    private void runCollector(boolean automatic, boolean followUp, boolean early) throws Exception {
        String token = createActorToken();
        String host = "ops-approved-collector-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        var frames = new LinkedBlockingQueue<JsonNode>();
        WebSocket agent = connectAgent(host, frames);
        var beforeWait = new CompletableFuture<String>();
        var release = new CompletableFuture<Void>();
        try {
            await().atMost(TIMEOUT).until(() -> agentHandler.isAgentConnected(host));
            if (early) {
                doAnswer(invocation -> {
                    beforeWait.complete(invocation.getArgument(5, String.class));
                    release.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                    return invocation.callRealMethod();
                }).when(continuations).createWaitingWithFingerprint(any(), any(), any(), eq("MAIN"),
                        eq("RISK_CONFIRMATION"), any(), eq("create-custom"), eq("createOpsRule"), any(), any(), any());
            }
            String script = "awk 'NR == 1 { printf \"%.2f\\n\", $2 }' /proc/uptime";
            assertThat(MonitorCustomReadOnlyScript.accepts(script)).isFalse();
            var model = mock(ChatModel.class);
            boolean fromChat = !automatic && !early;
            var proposeNext = new java.util.concurrent.atomic.AtomicBoolean(!followUp);
            var resumed = new CompletableFuture<JsonNode>();
            var done = new ChatResponse(List.of(new Generation(new AssistantMessage("Monitoring is configured."))));
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                var provided = ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                        .map(callback -> callback.getToolDefinition().name()).toList();
                if (proposeNext.get()) {
                    var last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
                    if (fromChat && !provided.contains("describeOpsPlan")) {
                        if (!(last instanceof ToolResponseMessage tools)) {
                            return Flux.just(toolCall("bind-group", "manageTools",
                                    Map.of("operation", "bind", "ids", List.of("prepareOpsPlan"))));
                        }
                        assertBound(prompt, tools.getResponses().get(0), "prepareOpsPlan");
                        return Flux.just(toolCall("idle-plan", "prepareOpsPlan",
                                Map.of("name", "Idle observation", "objective", "Monitor idle time")));
                    }
                    if (!(last instanceof ToolResponseMessage tools)) {
                        assertThat(provided).contains("manageTools").doesNotContain("createOpsRule");
                        return Flux.just(bindGroup(prompt, "ops.rules"));
                    }
                    assertBound(prompt, tools.getResponses().get(0), "createOpsRule");
                    proposeNext.set(false);
                    return Flux.just(toolCall("create-custom", "createOpsRule", Map.of("rule", Map.of(
                            "name", "Idle time", "collector", "CUSTOM_SHELL", "scriptContent", script, "metricUnit", "s",
                            "comparator", "GT", "threshold", 1, "intervalSeconds", 86400,
                            "enabled", true, "reason", "Observe the isolated host"))));
                }
                var receipt = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                        .map(ToolResponseMessage.class::cast).flatMap(message -> message.getResponses().stream())
                        .filter(answer -> "create-custom".equals(answer.id()) && "createOpsRule".equals(answer.name()))
                        .findFirst();
                if (receipt.isPresent()) resumed.complete(json.readTree(receipt.get().responseData()));
                return Flux.just(done);
            });
            when(model.call(any(Prompt.class))).thenReturn(done);
            when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "collector"));
            when(models.getContextWindowSize(any())).thenReturn(32_000);
            if (fromChat) when(models.getChatModel(any())).thenReturn(model);
            var draft = fromChat ? confirmCollectorDraft(token, host) : null;
            String key = fromChat ? draft.key() : UUID.randomUUID().toString();
            String receiptPath = OPS + "/plans/submission/" + key;
            var plan = fromChat ? draft.plan()
                    : submitPlan(token, OPS + "/plans", Map.of("name", "Idle observation", "objective", "Watch idle seconds",
                    "targetType", "agent", "targetIds", List.of(host), "enabled", true,
                    "autoApproveLevels", automatic ? List.of("LOW", "MEDIUM", "HIGH") : List.of()),
                    Map.of("Idempotency-Key", key), 200);
            long id = plan.required("id").asLong();
            String path = OPS + "/plans/" + id;
            String session = plan.required("initializationSessionId").asText();
            long actor = plan.required("actorId").asLong();
            if (early) {
                String task = beforeWait.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                long original = jdbc.queryForObject("""
                        SELECT rule_id FROM ai_ops_collector_consent WHERE plan_id=? AND pending_task_id=?
                        """, Long.class, id, task);
                assertThat(continuations.findByWaitRef(task)).isNull();
                transactions.executeWithoutResult(tx -> {
                    confirmations.confirm(task, actor);
                    opsRules.update(id, original, actor, new AiOpsModels.RuleInput("Idle time", "CUSTOM_SHELL",
                            "GT", 1d, 43200, 10, true, null, null, null, script, "s"), null);
                });
                String replacement = jdbc.queryForObject(
                        "SELECT pending_task_id FROM ai_ops_collector_consent WHERE rule_id=?", String.class, original);
                assertThat(replacement).isNotEqualTo(task);
                release.complete(null);
                var answer = resumed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                assertThat(answer.required("status").asText()).isEqualTo("COLLECTOR_APPROVED");
                assertThat(answer.required("confirmationTaskId").asText()).isEqualTo(task);
                assertThat(answer.required("ruleId").asLong()).isEqualTo(original);
                awaitCompleted(session);
                assertThat(jdbc.queryForList("""
                        SELECT w.answer_json FROM ai_chat_input i
                        JOIN ai_chat_continuation w ON w.session_id=i.session_id AND w.wait_ref=i.source_ref
                            AND w.suspended_run_id=i.run_id AND w.user_id=i.execution_user_id AND w.state='RESUMED'
                        JOIN ai_chat_run_attempt a ON a.run_id=i.run_id AND a.status='SUSPENDED'
                        JOIN ai_chat_run_attempt b ON b.turn_id=a.turn_id AND b.run_id=w.successor_run_id
                            AND b.attempt_no=a.attempt_no+1 AND b.status='COMPLETED'
                        WHERE i.session_id=? AND i.source_ref=? AND i.decision='ONCE' AND i.requested_by=?
                            AND i.continuation_id IS NULL AND i.input_kind='APPROVAL' AND i.delivery='DECISION'
                        """, String.class, session, task, actor)).containsExactly(answer.toString());
                assertThat(jdbc.queryForObject("SELECT status FROM dispatch_confirmation WHERE pending_task_id=?",
                        String.class, replacement)).isEqualTo("pending");
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE agent_id=?", Integer.class, host)).isZero();
                assertThat(frames).isEmpty();
                return;
            }
            String followUpRun = null;
            if (followUp) {
                await().atMost(TIMEOUT).until(() -> "COMPLETED".equals(opsPlans.detail(id).configuration().status())
                        && !sessionMutationLease.isHeld(session));
                proposeNext.set(true);
                var response = sendChatRun(token, session, "Add a daily idle time collector")
                        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                var submitted = json.readTree(response.body()).required("data");
                assertThat(submitted.required("sessionId").asText()).isEqualTo(session);
                followUpRun = submitted.required("runId").asText();
            }
            await().atMost(TIMEOUT).untilAsserted(() -> {
                if (!automatic) assertThat(request(token, path, null).path("configuration").path("status").asText()).isEqualTo("WAITING");
                assertThat(jdbc.queryForList("SELECT pending_task_id FROM ai_ops_collector_consent WHERE plan_id=?",
                        String.class, id)).hasSize(1);
            });
            String approval = jdbc.queryForObject("SELECT pending_task_id FROM ai_ops_collector_consent WHERE plan_id=?",
                    String.class, id);
            assertThat(request(token, "/api/v1/task/" + approval, null).path("task").path("name").asText())
                    .isEqualTo("[AI Ops recurring collection / Every 86400s] Idle time");
            if (!automatic) {
                var other = request(token, OPS + "/plans", Map.of("name", "Different plan", "objective", "Separate scope",
                        "targetType", "agent", "targetIds", List.of(host), "enabled", true, "autoConfigure", false,
                        "autoApproveLevels", List.of("LOW", "MEDIUM", "HIGH")));
                assertThat(other.required("id").asLong()).isNotEqualTo(id);
                opsAutoApproval.reconcile();
                var pendingRule = request(token, path + "/rules", null).required(0);
                assertThat(pendingRule.path("approvalStatus").asText()).isEqualTo("pending");
                assertThat(pendingRule.required("activeInstanceCount").asInt()).isZero();
                monitoring(token, receiptPath, 0, 0);
                assertThat(pendingRule.path("collectorTrial").isNull()).isTrue();
                assertThatThrownBy(() -> confirmations.confirmAutomatically(approval, actor,
                        plan.required("initializationSessionId").asText(), 1))
                        .hasMessage("Confirmation requires a personal decision");
                assertThatThrownBy(() -> confirmations.confirmForOpsPlan(approval, actor))
                        .hasMessage("Confirmation requires a personal decision");
                assertThat(frames.poll(300, TimeUnit.MILLISECONDS)).isNull();
                request(token, "/api/v1/ai/chat/approve/" + approval, Map.of("decision", "ONCE"));
            }
            var receipt = resumed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(receipt.required("status").asText()).isEqualTo("COLLECTOR_APPROVED");
            assertThat(receipt.required("ruleId").asLong()).isEqualTo(jdbc.queryForObject(
                    "SELECT rule_id FROM ai_ops_collector_consent WHERE pending_task_id=?", Long.class, approval));
            assertApprovalHandoff(session, approval, actor, automatic ? "AUTO_OPS_PLAN" : "ONCE", receipt);
            if (followUp) {
                assertThat(jdbc.queryForObject("""
                        SELECT v.origin_run_id FROM ai_chat_shell_invocation v
                        JOIN ai_ops_start s ON s.session_id=v.session_id AND s.status='COMPLETED'
                        JOIN ai_chat_run_attempt origin ON origin.run_id=s.run_id
                        JOIN ai_chat_run_attempt later ON later.run_id=v.origin_run_id AND later.turn_id<>origin.turn_id
                        WHERE v.session_id=? AND v.approval_task_id=?
                        """, String.class, session, approval)).isEqualTo(followUpRun);
            }
            JsonNode draftRun = frames.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(draftRun).isNotNull();
            assertThat(draftRun.path("script").asText()).isEqualTo(script);
            var runningRule = request(token, path + "/rules", null).required(0);
            assertThat(runningRule.required("collectorTrial").required("status").asText()).isEqualTo("RUNNING");
            assertThat(runningRule.required("activeInstanceCount").asInt()).isZero();
            monitoring(token, receiptPath, 0, 0);
            if (automatic && followUp) {
                settleTrialAcrossPlanLock(agent, draftRun, id);
            } else {
                returnSuccess(agent, draftRun, "2\n");
            }
            await().atMost(TIMEOUT).untilAsserted(() -> {
                var rule = request(token, path + "/rules", null).required(0);
                assertThat(rule.path("approvalStatus").asText()).isEqualTo("approved");
                assertThat(rule.path("enabled").asBoolean()).isTrue();
                assertThat(rule.required("activeInstanceCount").asInt()).isEqualTo(1);
                assertThat(rule.path("collectorTrial").isNull()).isTrue();
            });
            JsonNode periodicRun = frames.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(periodicRun).isNotNull();
            assertThat(periodicRun.path("script").asText()).isEqualTo(script);
            monitoring(token, receiptPath, 1, 0);
            returnSuccess(agent, periodicRun, "3\n");
            await().atMost(TIMEOUT).untilAsserted(() -> {
                var rows = incidents(token, id);
                assertThat(rows).hasSize(1);
                assertThat(rows.required(0).required("trigger").required("value").asDouble()).isEqualTo(3);
            });
            awaitCompleted(incidents(token, id).required(0).required("sessionId").asText());
            monitoring(token, receiptPath, 1, 1);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM monitor_probe_observation o
                    JOIN ai_ops_rule_instance i ON i.probe_id=o.probe_id WHERE i.plan_id=?
                    """, Integer.class, id)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE task_id=?", Integer.class, approval)).isZero();
            if (automatic) {
                long version = plan.required("version").asLong();
                long revision = plan.required("approvalRevision").asLong();
                assertThatThrownBy(() -> opsPlans.setApprovals(actor + 1, id, new AiOpsModels.ApprovalSettings(version, List.of(), revision)))
                        .hasMessage("ACCESS_DENIED");
                assertThatThrownBy(() -> opsPlans.setApprovals(actor, id, new AiOpsModels.ApprovalSettings(version, List.of("BANNED"), revision)))
                        .hasMessage("AI_OPS_APPROVAL_LEVELS_INVALID");
                assertThatThrownBy(() -> opsPlans.setApprovals(actor, id, new AiOpsModels.ApprovalSettings(version + 1, List.of(), revision)))
                        .hasMessage("AI_OPS_PLAN_CHANGED");
                var disabled = request(token, path + "/auto-approve",
                        Map.of("version", version, "levels", List.of(), "approvalRevision", revision));
                assertThat(disabled.required("levels")).isEmpty();
                assertThat(disabled.required("approvalRevision").asLong()).isEqualTo(revision + 1);
                assertThat(opsPlans.detail(id).autoApproveLevels()).isEmpty();
                return;
            }

            long ruleId = request(token, path + "/rules", null).required(0).required("id").asLong();
            var edited = opsRules.update(id, ruleId, actor, new AiOpsModels.RuleInput("Idle time", "CUSTOM_SHELL",
                    "GT", 1d, 43200, 10, true, null, null, null, script, "s"), null);
            assertThat(edited.enabled()).isFalse();
            assertThat(edited.approvalStatus()).isEqualTo("pending");
            assertThat(edited.activeInstanceCount()).isZero();
            monitoring(token, receiptPath, 0, 0);
            assertThat(edited.collectorTrial()).isNull();
            String replacement = jdbc.queryForObject("SELECT pending_task_id FROM ai_ops_collector_consent WHERE rule_id=?",
                    String.class, ruleId);
            assertThat(replacement).isNotEqualTo(approval);
            opsRules.advanceApprovedCollector(id, ruleId, approval);
            assertThat(jdbc.queryForObject("SELECT completed FROM ai_ops_collector_consent WHERE rule_id=?",
                    Boolean.class, ruleId)).isFalse();
            assertThatThrownBy(() -> opsRules.run(id, ruleId, new AiOpsModels.RunRule(host), null))
                    .hasMessage("AI_OPS_COLLECTOR_APPROVAL_REQUIRED");
            transactions.executeWithoutResult(tx -> {
                confirmations.confirm(replacement, actor);
                var awaitingTrial = opsRules.detail(id, ruleId, null);
                assertThat(awaitingTrial.collectorTrial().status()).isEqualTo(AiOpsModels.CollectorTrialStatus.PENDING);
                assertThat(awaitingTrial.activeInstanceCount()).isZero();
                // The scheduler cannot see these synthetic readings before the transaction commits.
                assertThat(jdbc.update("""
                        INSERT INTO monitor_probe_run(probe_id,probe_version,status,started_at,finished_at,result_json)
                        SELECT p.id,p.version,'HEALTHY',TIMESTAMPADD(MICROSECOND,1,c.decided_at),
                               TIMESTAMPADD(MICROSECOND,2,c.decided_at),?
                        FROM ai_ops_rule_instance i JOIN monitor_probe p ON p.id=i.probe_id
                        JOIN dispatch_confirmation c ON c.pending_task_id=?
                        WHERE i.rule_id=?
                        """, "{\"value\":{\"value\":2,\"unit\":\"s\"}}", replacement, ruleId)).isEqualTo(1);
                var passed = opsRules.detail(id, ruleId, null);
                assertThat(passed.collectorTrial().status()).isEqualTo(AiOpsModels.CollectorTrialStatus.PASSED);
                assertThat(passed.activeInstanceCount()).isZero();
                assertThat(jdbc.update("""
                        INSERT INTO monitor_probe_run(probe_id,probe_version,status,started_at,finished_at,error_code)
                        SELECT p.id,p.version,'UNKNOWN',TIMESTAMPADD(MICROSECOND,3,c.decided_at),
                               TIMESTAMPADD(MICROSECOND,4,c.decided_at),'TASK_6'
                        FROM ai_ops_rule_instance i JOIN monitor_probe p ON p.id=i.probe_id
                        JOIN dispatch_confirmation c ON c.pending_task_id=?
                        WHERE i.rule_id=?
                        """, replacement, ruleId)).isEqualTo(1);
            });
            opsRules.advanceApprovedCollector(id, ruleId, replacement);
            var unknown = request(token, path + "/rules/" + ruleId, null);
            assertThat(unknown.required("collectorTrial").required("status").asText()).isEqualTo("UNKNOWN");
            assertThat(unknown.required("collectorTrial").required("errorCode").asText()).isEqualTo("TASK_6");
            assertThat(unknown.required("activeInstanceCount").asInt()).isZero();
            assertThat(frames.poll(300, TimeUnit.MILLISECONDS)).isNull();

            opsRules.update(id, ruleId, actor, new AiOpsModels.RuleInput("Idle time", "CUSTOM_SHELL",
                    "GT", 1d, 21600, 10, false, null, null, null, script, "s"), null);
            String nextApproval = jdbc.queryForObject("SELECT pending_task_id FROM ai_ops_collector_consent WHERE rule_id=?",
                    String.class, ruleId);
            opsPlans.update(actor, id, new AiOpsModels.PlanInput("Idle observation", "Paused test", "agent",
                    List.of(host), List.of(), false, false, List.of(), null, null, null));
            var scopeChanged = request(token, path + "/rules/" + ruleId, null);
            var paused = monitoring(token, receiptPath, 0, 0);
            assertThat(paused.required("enabled").asBoolean()).isFalse();
            assertThat(paused.required("version").asLong()).isGreaterThan(plan.required("version").asLong());
            assertThat(paused.required("submittedVersion")).isEqualTo(plan.required("version"));
            assertThat(paused.required("initializationSessionId").asText()).isEqualTo(session);
            assertThat(scopeChanged.required("collectorTrial").required("status").asText()).isEqualTo("SCOPE_CHANGED");
            assertThat(scopeChanged.required("activeInstanceCount").asInt()).isZero();
            assertThatThrownBy(() -> confirmations.confirm(nextApproval, actor))
                    .hasMessage("AI_OPS_COLLECTOR_APPROVAL_SCOPE_CHANGED");
            confirmations.reject(nextApproval, actor);
            assertThat(frames.poll(300, TimeUnit.MILLISECONDS)).isNull();
        } finally {
            release.complete(null);
            agent.abort();
        }
    }

    @Test
    void endpointOnlyConfigurationTrialsTheExactRevisionAndWakesWithoutAHost() throws Exception {
        String token = createActorToken();
        String endpoint = "https://native-ops.example.test/health";
        doReturn(new MonitorProbeExecutor.Outcome("UNHEALTHY", "Synthetic response", "HTTP_STATUS",
                Map.of("status_code", new MonitorProbeExecutor.Metric("status_code", 503d, "code"))))
                .when(executor).execute(argThat(probe -> probe.isManaged() && endpoint.equals(probe.getTarget())));
        var model = mock(ChatModel.class);
        var created = new CompletableFuture<Long>();
        var done = new ChatResponse(List.of(new Generation(new AssistantMessage("Monitoring is active."))));
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var response = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                    .map(ToolResponseMessage.class::cast).reduce((previous, latest) -> latest);
            if (response.isEmpty()) {
                if (created.isDone()) return Flux.just(done);
                return Flux.just(bindGroup(prompt, "ops.network"));
            }
            var tool = response.orElseThrow().getResponses().get(0);
            if ("manageTools".equals(tool.name())) {
                assertBound(prompt, tool, "createOpsNetworkMonitor", "tryOpsNetworkMonitor", "inspectOpsNetworkMonitor",
                        "setOpsNetworkMonitorEnabled");
                return Flux.just(toolCall("create-native", "createOpsNetworkMonitor", Map.of("monitor", Map.of(
                        "name", "HTTP errors", "kind", "HTTP", "target", endpoint, "metric", "status_code",
                        "comparator", "GTE", "threshold", 500, "intervalSeconds", 86400, "timeoutSeconds", 5,
                        "reason", "Monitor the selected health endpoint"))));
            }
            return switch (tool.name()) {
                case "createOpsNetworkMonitor" -> {
                    var result = json.readTree(tool.responseData());
                    long probeId = result.required("monitor").required("probeId").asLong();
                    assertThat(result.path("monitor").path("enabled").asBoolean()).isFalse();
                    created.complete(probeId);
                    yield Flux.just(toolCall("try-native", "tryOpsNetworkMonitor", Map.of("probeId", probeId)));
                }
                case "tryOpsNetworkMonitor" -> {
                    long probeId = created.join();
                    await().atMost(TIMEOUT).untilAsserted(() -> {
                        assertThat(jdbc.queryForObject("""
                                SELECT COUNT(*) FROM monitor_probe_run WHERE probe_id=? AND status='UNHEALTHY' AND trusted=FALSE
                                """, Integer.class, probeId)).isEqualTo(1);
                        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_incident WHERE probe_id=?",
                                Integer.class, probeId)).isZero();
                    });
                    yield Flux.just(toolCall("inspect-native", "inspectOpsNetworkMonitor", Map.of("probeId", probeId)));
                }
                case "inspectOpsNetworkMonitor" -> {
                    var result = json.readTree(tool.responseData());
                    assertThat(result.path("trialPassed").asBoolean()).isTrue();
                    assertThat(result.at("/sample/metrics/status_code/value").isNumber()).isTrue();
                    yield Flux.just(toolCall("enable-native", "setOpsNetworkMonitorEnabled", Map.of(
                            "probeId", created.join(), "enabled", true, "reason", "Current revision measured status")));
                }
                default -> Flux.just(done);
            };
        });
        when(model.call(any(Prompt.class))).thenReturn(done);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "native"));
        when(models.getContextWindowSize(any())).thenReturn(32_000);

        String key = UUID.randomUUID().toString();
        String receiptPath = OPS + "/plans/submission/" + key;
        JsonNode plan = submitPlan(token, OPS + "/plans", Map.of("name", "Native endpoint", "objective",
                "Watch errors; https://ignored.example.test is mentioned only in the goal.",
                "networkTargets", List.of(" HTTPS://NATIVE-OPS.example.test/health ", endpoint)),
                Map.of("Idempotency-Key", key), 200);
        assertThat(plan.required("networkTargets")).hasSize(1);
        assertThat(plan.required("networkTargets").required(0).asText()).isEqualTo(endpoint);
        assertThat(plan.required("probeIds")).isEmpty();
        long planId = plan.required("id").asLong();
        String path = OPS + "/plans/" + planId + "/monitors";
        assertThatThrownBy(() -> json.readValue("""
                {"target":"https://native-ops.example.test/health","configJson":{"url":"https://different.example.test"}}
                """, AiOpsModels.NativeMonitorInput.class))
                .hasMessageContaining("Unsupported native monitor field: configJson");
        long probeId = created.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        awaitCompleted(plan.required("initializationSessionId").asText());
        JsonNode owned = request(token, path, null).required(0);
        assertThat(owned.path("enabled").asBoolean()).isTrue();
        assertThat(owned.path("owned").asBoolean()).isTrue();
        assertThat(owned.required("triggerEligible").asBoolean()).isTrue();
        assertThat(owned.path("target").asText()).isEqualTo(endpoint);
        assertThat(request(token, "/api/v1/monitor/probes", null))
                .anyMatch(probe -> probe.path("id").asLong() == probeId && probe.path("managed").asBoolean());
        await().atMost(TIMEOUT).untilAsserted(() -> {
            var rows = incidents(token, planId);
            assertThat(rows).hasSize(1);
            var incident = rows.required(0);
            assertThat(incident.path("target").asText()).isEqualTo(endpoint);
            assertThat(incident.path("hostId").asText(null)).isNull();
            assertThat(incident.path("trigger").path("probeId").asLong()).isEqualTo(probeId);
        });
        awaitCompleted(incidents(token, planId).required(0).required("sessionId").asText());

        monitoring(token, receiptPath, 1, 1);
        var original = request(token, path + "/" + probeId, null);
        assertThat(original.required("monitor").required("triggerEligible").asBoolean()).isTrue();
        long activeVersion = original.required("probeVersion").asLong();
        var activation = original.required("changes").required(0);
        assertThat(activation.required("action").asText()).isEqualTo("ENABLE");
        assertThat(activation.required("trial").required("probeVersion").asLong()).isLessThan(activeVersion);
        assertThat(nativeAccess.permits(probeId, activeVersion)).isTrue();
        assertThat(nativeAccess.permits(probeId, activeVersion - 1)).isFalse();

        long actor = plan.required("actorId").asLong();
        var sessionId = plan.required("initializationSessionId").asText();
        var config = new AiToolContext(actor, "ai-ops", sessionId, new AiToolContext.Global())
                .withLinks(ChatSessionLinks.read(jdbc, sessionId));
        var outOfScope = new AiOpsModels.NativeMonitorInput("Other", "HTTP", "https://ignored.example.test",
                "status_code", "GTE", 500d, 60, 5, "Outside the saved endpoints");
        assertThatThrownBy(() -> nativeMonitors.update(0, probeId, actor, outOfScope, config))
                .isInstanceOf(BusinessException.class).hasMessage("AI_OPS_NATIVE_MONITOR_SCOPE_UNAVAILABLE");
        nativeMonitors.lock(planId, probeId, actor, new AiOpsModels.LockRule(true));
        assertThatThrownBy(() -> nativeMonitors.delete(0, probeId, actor, "Locked", config))
                .isInstanceOf(BusinessException.class).hasMessage("AI_OPS_NATIVE_MONITOR_USER_LOCKED");
        assertThatThrownBy(() -> opsPlans.create(actor, new AiOpsModels.PlanInput("Other plan", "Watch", null,
                List.of(), List.of(probeId), false, false, List.of(), null, null, null)))
                .isInstanceOf(BusinessException.class).hasMessage("AI_OPS_NETWORK_PROBE_NOT_FOUND");

        var current = opsPlans.detail(planId);
        var kept = opsPlans.setEnabled(actor, new AiOpsModels.PlanSwitch(false, List.of(new AiOpsModels.PlanRevision(
                planId, current.version(), current.wakeVersion(), current.approvalRevision())))).get(0);
        assertThat(kept.networkTargets()).containsExactly(endpoint);
        var suspended = nativeMonitors.detail(planId, probeId, null);
        assertThat(suspended.monitor().enabled()).isFalse();
        assertThat(suspended.monitor().triggerEligible()).isFalse();
        monitoring(token, receiptPath, 0, 0);
        assertThat(suspended.probeVersion()).isGreaterThan(activeVersion);
        assertThat(nativeAccess.permits(probeId, suspended.probeVersion())).isFalse();
        assertThat(incidents(token, planId).required(0).path("status").asText()).isEqualTo("RETIRED");
        opsPlans.setEnabled(actor, new AiOpsModels.PlanSwitch(true, List.of(new AiOpsModels.PlanRevision(
                planId, kept.version(), kept.wakeVersion(), kept.approvalRevision()))));
        var resumed = nativeMonitors.detail(planId, probeId, null);
        assertThat(resumed.monitor().enabled()).isTrue();
        assertThat(resumed.probeVersion()).isGreaterThan(suspended.probeVersion());

        var newRevision = nativeMonitors.update(planId, probeId, actor, new AiOpsModels.NativeMonitorInput(
                "Response time", "HTTP", endpoint, "response_ms", "GT", 1000d, 86400, 5, "Check latency"), null);
        assertThat(newRevision.probeVersion()).isGreaterThan(resumed.probeVersion());
        assertThat(newRevision.monitor().enabled()).isFalse();
        monitoring(token, receiptPath, 0, 0);
        assertThat(newRevision.trialPassed()).isFalse();
        var enable = new AiOpsModels.EnableRule(true, "A prior trial and other metric cannot qualify");
        assertThatThrownBy(() -> nativeMonitors.enabled(planId, probeId, actor, enable, null))
                .isInstanceOf(BusinessException.class).hasMessage("AI_OPS_NATIVE_MONITOR_TRIAL_REQUIRED");
        var queued = nativeMonitors.run(planId, probeId, null);
        assertThat(queued.probeVersion()).isEqualTo(newRevision.probeVersion());
        await().atMost(TIMEOUT).untilAsserted(() -> {
            var trial = nativeMonitors.detail(planId, probeId, null);
            assertThat(trial.sample()).isNotNull();
            assertThat(trial.sample().probeVersion()).isEqualTo(queued.probeVersion());
            assertThat(trial.sample().status()).as("run=%s error=%s", trial.sample().runId(), trial.sample().errorCode())
                    .isEqualTo("UNHEALTHY");
            assertThat(trial.sample().observedAt()).isNotNull();
            assertThat(trial.trialPassed()).isFalse();
        });
        assertThatThrownBy(() -> nativeMonitors.enabled(planId, probeId, actor, enable, null))
                .isInstanceOf(BusinessException.class).hasMessage("AI_OPS_NATIVE_MONITOR_TRIAL_REQUIRED");

        opsPlans.update(actor, planId, new AiOpsModels.PlanInput("Native endpoint", "New port", null,
                List.of(), List.of(), false, false, List.of(), null, null, null, List.of("example.test:443")));
        assertThat(nativeAccess.permits(probeId, newRevision.probeVersion())).isFalse();
        assertThat(request(token, path, null)).isEmpty();
        assertThat(request(token, path + "/" + probeId, null).path("retired").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe_run WHERE probe_id=?",
                Integer.class, probeId)).isGreaterThanOrEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "BANDWIDTH"})
    void existingNetworkProbeWakesOnceAndRecurrenceUsesANewReadOnlySession(String kind) throws Exception {
        int jobsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM job", Integer.class);
        var advertisedTools = new ConcurrentLinkedQueue<String>();
        var investigationPrompts = new ConcurrentLinkedQueue<Prompt>();
        var model = mock(ChatModel.class);
        ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage("Only an observation."))));
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            if (prompt.getOptions() instanceof ToolCallingChatOptions options) {
                options.getToolCallbacks().forEach(tool -> {
                    if ("readOpsIncident".equals(tool.getToolDefinition().name())) investigationPrompts.add(prompt);
                    if ("executeScript".equals(tool.getToolDefinition().name())) {
                        assertThat(tool).isInstanceOf(com.easyshell.server.ai.capability.CapabilityRegistry.OutsideScope.class);
                    }
                    advertisedTools.add(tool.getToolDefinition().name());
                });
            }
            return Flux.just(response);
        });
        when(model.call(any(Prompt.class))).thenReturn(response);
        when(models.getChatModel(any())).thenReturn(model);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "monitor"));
        when(models.getContextWindowSize(any())).thenReturn(32_000);

        var fixtureStatus = new AtomicInteger(200);
        HttpServer fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/service", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(fixtureStatus.get(), 1);
                exchange.getResponseBody().write('x');
            }
        });
        fixture.start();
        try {
            String token = createActorToken();
            String endpoint = "http://127.0.0.1:" + fixture.getAddress().getPort() + "/service";
            JsonNode probe = request(token, "/api/v1/monitor/probes", Map.of(
                    "name", "Loopback " + kind, "kind", kind, "target", endpoint, "intervalSeconds", 86400));
            long probeId = probe.required("id").asLong();
            JsonNode plan = request(token, OPS + "/plans", Map.of(
                    "name", "Network operations test", "objective", "Diagnose HTTP errors",
                    "targetIds", List.of(), "probeIds", List.of(probeId), "enabled", true));
            long planId = plan.required("id").asLong();

            sampleNetwork(token, probeId, fixtureStatus, 200, kind);
            assertThat(incidents(token, planId)).isEmpty();

            sampleNetwork(token, probeId, fixtureStatus, 503, kind);
            await().atMost(TIMEOUT).untilAsserted(() -> {
                assertThat(incidents(token, planId).size()).isEqualTo(1);
                assertThat(launchedIncidents(planId)).isEqualTo(1);
            });
            JsonNode first = incidents(token, planId).required(0);
            String firstSession = first.required("sessionId").asText();
            awaitCompleted(firstSession);
            assertRecoveredModel(token, firstSession, "monitor");
            assertThat(request(token, "/api/v1/ai/chat/sessions/" + firstSession, null).path("session").path("title").asText())
                    .isEqualTo("Operations incident investigation: Network operations test");
            var prompt = investigationPrompts.element();
            assertThat(prompt.getSystemMessage().getText()).contains(BuiltinPrompt.INCIDENT.content())
                    .doesNotContain("Diagnose HTTP errors", BuiltinPrompt.CONFIGURATION.content());
            var task = json.readTree(prompt.getUserMessage().getText());
            assertThat(task.at("/input/kind").asText()).isEqualTo("TASK_START");
            assertThat(task.at("/input/objective").asText()).isEqualTo("Diagnose HTTP errors");
            assertThat(task.required("incidentId")).isEqualTo(first.required("id"));
            assertThat(task.required("boundHost")).isEqualTo(json.createObjectNode());
            assertThat(task.at("/evidence/trigger/probeId").asLong()).isEqualTo(probeId);
            var evidence = task.required("evidence");
            assertThat(evidence.required("insufficientSamples").booleanValue())
                    .isEqualTo(evidence.required("trend").required("samples").asLong() < 2);

            sampleNetwork(token, probeId, fixtureStatus, 503, kind);
            assertThat(incidents(token, planId).size()).isEqualTo(1);
            assertThat(launchedIncidents(planId)).isEqualTo(1);

            sampleNetwork(token, probeId, fixtureStatus, 200, kind);
            await().atMost(TIMEOUT).untilAsserted(() -> {
                JsonNode recovered = incidents(token, planId).required(0);
                assertThat(recovered.path("status").asText()).isEqualTo("RECOVERED");
                assertThat(recovered.required("sessionId").asText()).isEqualTo(firstSession);
            });

            sampleNetwork(token, probeId, fixtureStatus, 502, kind);
            await().atMost(TIMEOUT).untilAsserted(() -> {
                assertThat(incidents(token, planId).size()).isEqualTo(2);
                assertThat(launchedIncidents(planId)).isEqualTo(2);
            });
            JsonNode recurrence = incidents(token, planId).required(0);
            assertThat(recurrence.required("previousSessionId").asText()).isEqualTo(firstSession);
            String recurrenceSession = recurrence.required("sessionId").asText();
            assertThat(recurrenceSession).isNotEqualTo(firstSession);
            awaitCompleted(recurrenceSession);
            assertThat(advertisedTools).contains("executeScript", "readOpsIncident")
                    .doesNotContain("createTask", "proposeOpsRepair", "reuseOpsRepair", "listOpsRepairExperience");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job", Integer.class)).isEqualTo(jobsBefore);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_chat_notification WHERE session_id IN (?,?) AND kind='RUN_COMPLETED'
                    """, Integer.class, firstSession, recurrenceSession)).isZero();
        } finally {
            fixture.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void approvedRepairIsReusedOnlyAfterAnIndependentRetest(boolean automatic) throws Exception {
        String token = createActorToken();
        String host = "ops-agent-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        var frames = new LinkedBlockingQueue<JsonNode>();
        WebSocket agent = connectAgent(host, frames);
        var mainStatus = new AtomicInteger(200);
        var causeStatus = new AtomicInteger(200);
        var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/symptom", exchange -> {
            try (exchange) { exchange.sendResponseHeaders(mainStatus.get(), -1); }
        });
        fixture.createContext("/cause", exchange -> {
            try (exchange) { exchange.sendResponseHeaders(causeStatus.get(), -1); }
        });
        fixture.start();
        try {
            await().atMost(TIMEOUT).until(() -> agentHandler.isAgentConnected(host));
            String base = "http://127.0.0.1:" + fixture.getAddress().getPort();
            long symptom = probe(token, base + "/symptom", 500);
            long cause = probe(token, base + "/cause", 600);
            // Both probes are due immediately. Finish their healthy baseline before inducing the incident.
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                    SELECT COUNT(DISTINCT r.probe_id) FROM monitor_probe_run r
                    JOIN monitor_metric_point m ON m.probe_id=r.probe_id AND m.run_id=r.id
                    WHERE r.probe_id IN (?,?) AND r.status='HEALTHY' AND r.trusted=TRUE AND r.finished_at IS NOT NULL
                      AND m.metric_key='status_code' AND m.value_double=200
                    """, Integer.class, symptom, cause)).isEqualTo(2));
            var firstCause = new CompletableFuture<Void>();
            var resumed = new CompletableFuture<JsonNode>();
            var samplesReady = new LinkedBlockingQueue<Boolean>();
            var originalExperience = new java.util.concurrent.atomic.AtomicLong();
            String script = "printf '%s' operations-repair-fixture";
            var proposals = new AtomicInteger();
            var model = mock(ChatModel.class);
            when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("repair").build());
            ChatResponse explanation = new ChatResponse(List.of(new Generation(new AssistantMessage("Review the recorded evidence."))));
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                var last = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                        .map(ToolResponseMessage.class::cast).reduce((previous, latest) -> latest);
                if (last.isPresent() && !"manageTools".equals(last.get().getResponses().get(0).name())) {
                    var result = last.get().getResponses().get(0);
                    if ("repair-test".equals(result.id()) && "proposeOpsRepair".equals(result.name())) {
                        resumed.complete(json.readTree(result.responseData()));
                    }
                    if (!"listOpsRepairExperience".equals(result.name())) return Flux.just(explanation);
                    assertThat(result.responseData()).doesNotContain("authorization", "releaseBasis");
                    var local = json.readTree(result.responseData()).required("experiences").required(0);
                    assertThat(local.required("hostId").asText()).isEqualTo(host);
                    originalExperience.compareAndSet(0, local.required("id").asLong());
                    assertThat(local.required("id").asLong()).isEqualTo(originalExperience.get());
                    return Flux.just(toolCall("reuse-test", "reuseOpsRepair", Map.of("experienceId", originalExperience.get())));
                }
                if (!(prompt.getOptions() instanceof ToolCallingChatOptions options)
                        || options.getToolCallbacks().stream().noneMatch(tool -> "readOpsIncident".equals(tool.getToolDefinition().name()))) {
                    return Flux.just(explanation);
                }
                if (last.isEmpty()) {
                    var bound = json.readTree(prompt.getUserMessage().getText()).required("boundHost");
                    assertThat(bound.required("id").asText()).isEqualTo(host);
                    assertThat(bound.required("generation").asLong()).isEqualTo(identities.activeGeneration(host).orElseThrow());
                    return Flux.just(bindGroup(prompt, "ops.repair"));
                }
                assertBound(prompt, last.get().getResponses().get(0), "proposeOpsRepair", "listOpsRepairExperience", "reuseOpsRepair");
                if (proposals.getAndIncrement() == 0) {
                    assertThat(options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()))
                            .contains("executeScript", "getTaskDetail", "listOpsRepairExperience");
                    firstCause.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                    return Flux.just(toolCall("repair-test", "proposeOpsRepair", Map.of(
                            "title", "Recover fixture", "cause", "Independent cause endpoint is unavailable",
                            "scriptContent", script,
                            "before", List.of(condition(symptom, "GTE", 500), condition(cause, "EQ", 503)),
                            "after", List.of(condition(symptom, "LT", 400), condition(cause, "LT", 400)))));
                }
                assertThat(samplesReady.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                return Flux.just(toolCall("experience-test", "listOpsRepairExperience", Map.of()));
            });
            when(model.call(any(Prompt.class))).thenReturn(explanation);
            when(models.getChatModel(any())).thenReturn(model);
            when(models.getChatModel(any(), any())).thenReturn(model);
            when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "repair"));
            when(models.getContextWindowSize(any())).thenReturn(32_000);

            JsonNode plan = request(token, OPS + "/plans", Map.of(
                    "name", "Repair test", "objective", "Recover the service if the known cause is present",
                    "targetType", "agent", "targetIds", List.of(host), "probeIds", List.of(symptom, cause),
                    "networkProbes", List.of(Map.of("probeId", symptom, "agentId", host),
                            Map.of("probeId", cause, "agentId", host)), "enabled", true));
            long planId = plan.required("id").asLong();
            sample(token, symptom, mainStatus, 503);
            sample(token, cause, causeStatus, 503);
            firstCause.complete(null);

            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_ops_repair_attempt a
                    JOIN ai_chat_continuation c ON c.wait_ref=a.pending_task_id
                    WHERE a.plan_id=? AND a.state='PENDING' AND c.state='WAITING'
                    """, Integer.class, planId)).as(() -> "proposals=" + proposals.get() + ", returned=" + resumed.isDone()
                    + ", starts=" + jdbc.queryForList("SELECT status,error FROM ai_ops_start WHERE plan_id=?", planId)
                    + ", attempts=" + jdbc.queryForList("""
                            SELECT a.state AS attempt,c.state AS continuation FROM ai_ops_repair_attempt a
                            LEFT JOIN ai_chat_continuation c ON c.wait_ref=a.pending_task_id WHERE a.plan_id=?
                            """, planId)
                    + ", samples=" + jdbc.queryForList("""
                            SELECT id,probe_id,status,trusted FROM monitor_probe_run
                            WHERE probe_id IN (?,?) ORDER BY id DESC LIMIT 6
                            """, symptom, cause)).isEqualTo(1));
            JsonNode first = incidents(token, planId).required(0);
            String session = first.required("sessionId").asText();
            String pending = jdbc.queryForObject(
                    "SELECT pending_task_id FROM ai_ops_repair_attempt WHERE session_id=?", String.class, session);
            assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_continuation WHERE wait_ref=?", String.class, pending))
                    .isEqualTo("WAITING");
            assertThat(frames).isEmpty();

            assertThat(opsPlans.detail(planId).firingIncidents()).isEqualTo(1);
            assertThat(opsPlans.list(plan.required("actorId").asLong()).stream().filter(item -> item.id() == planId).findFirst().orElseThrow()
                    .firingIncidents()).isEqualTo(1);
            if (automatic) {
                long actor = plan.required("actorId").asLong();
                long version = plan.required("version").asLong();
                String risk = jdbc.queryForObject("SELECT risk_level FROM dispatch_confirmation WHERE pending_task_id=?",
                        String.class, pending);
                String otherRisk = "HIGH".equals(risk) ? "LOW" : "HIGH";
                var changed = opsPlans.setApprovals(actor, planId, new AiOpsModels.ApprovalSettings(version,
                        List.of(otherRisk), plan.required("approvalRevision").asLong()));
                assertThatThrownBy(() -> confirmations.confirmForOpsPlan(pending, actor))
                        .hasMessage("Confirmation requires a personal decision");
                request(token, OPS + "/plans/" + planId + "/auto-approve",
                        Map.of("version", version, "levels", List.of(risk), "approvalRevision", changed.approvalRevision()));
                opsAutoApproval.reconcile();
            } else {
                request(token, "/api/v1/ai/chat/approve/" + pending, Map.of("decision", "ALWAYS"));
            }
            JsonNode firstJob = frames.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(firstJob).isNotNull();
            assertThat(firstJob.path("script").asText()).isEqualTo(script);
            var receipt = resumed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(receipt.required("status").asText()).isEqualTo("DISPATCHED");
            assertThat(receipt.required("taskId").asText()).isEqualTo(firstJob.required("taskId").asText());
            assertApprovalHandoff(session, pending, plan.required("actorId").asLong(),
                    automatic ? "AUTO_OPS_PLAN" : "ALWAYS", receipt);
            if (automatic) {
                assertThat(jdbc.queryForObject("SELECT authorization_id FROM ai_ops_repair_attempt WHERE session_id=?",
                        Long.class, session)).isNull();
                mainStatus.set(200);
                causeStatus.set(200);
                returnSuccess(agent, firstJob);
                waitForReceipt(firstJob.path("jobId").asText());
                await().atMost(TIMEOUT).untilAsserted(() -> assertThat(opsPlans.detail(planId).firingIncidents()).isZero());
                return;
            }
            long grant = jdbc.queryForObject(
                    "SELECT authorization_id FROM ai_ops_repair_attempt WHERE session_id=?", Long.class, session);
            assertThat(grantState(grant)).isEqualTo("PENDING");
            mainStatus.set(200);
            causeStatus.set(200);
            returnSuccess(agent, firstJob);
            waitForReceipt(firstJob.path("jobId").asText());
            // The scheduled interval is 24 hours. Only a fresh probe run requested by the
            // accepted receipt can activate the authorization within this test window.
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(grantState(grant)).isEqualTo("ACTIVE"));
            assertThat(request(token, OPS + "/incidents?planId=" + planId + "&repairStatus=VERIFIED", null)
                    .required(0).required("repairStatus").asText()).isEqualTo("VERIFIED");
            assertThat(request(token, OPS + "/incidents?planId=" + planId + "&repairStatus=UNKNOWN", null)).isEmpty();
            JsonNode page = request(token, OPS + "/incidents/page?planId=" + planId + "&repairStatus=VERIFIED&eventStatus=RECOVERED", null);
            assertThat(page.required("counts").required("RECOVERED").asLong()).isOne();
            assertThat(page.required("items").required(0).required("sessionId").asText()).isEqualTo(session);

            var blocked = contendWithSnapshotWrite(host);
            sample(token, symptom, mainStatus, 503);
            sample(token, cause, causeStatus, 503);
            samplesReady.add(true);
            var contention = blocked.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(contention.result().outcome()).isEqualTo(AgentWebSocketHandler.DispatchOutcome.NOT_SENT);
            assertThat(contention.result().failure()).isEqualTo(AgentWebSocketHandler.DispatchFailure.OPS_ADMISSION_BUSY);
            assertThat(contention.attempts()).isZero();
            JsonNode reusedJob = frames.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(reusedJob).isNotNull();
            assertThat(reusedJob.required("jobId").asText()).isEqualTo(contention.jobId());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt WHERE job_id=?",
                    Integer.class, contention.jobId())).isOne();
            assertThat(reusedJob.path("script").asText()).isEqualTo(script);
            assertThat(reusedJob.path("jobId").asText()).isNotEqualTo(firstJob.path("jobId").asText());
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_ops_repair_attempt WHERE plan_id=? AND pending_task_id IS NOT NULL
                    """, Integer.class, planId)).isEqualTo(1);
            mainStatus.set(200);
            causeStatus.set(200);
            returnSuccess(agent, reusedJob);
            waitForReceipt(reusedJob.path("jobId").asText());
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_ops_repair_attempt WHERE plan_id=? AND state='VERIFIED'
                    """, Integer.class, planId)).isEqualTo(2));

            sample(token, symptom, mainStatus, 503);
            sample(token, cause, causeStatus, 200);
            samplesReady.add(true);
            awaitCompleted(incidents(token, planId).required(0).required("sessionId").asText());
            sample(token, symptom, mainStatus, 200);

            assertThat(jdbc.update("""
                    UPDATE script SET version=version+1,content='printf updated'
                    WHERE id=(SELECT a.script_id FROM ai_ops_repair_authorization g
                              JOIN ai_ops_repair_asset a ON a.id=g.asset_id WHERE g.id=?)
                    """, grant)).isEqualTo(1);
            sample(token, symptom, mainStatus, 503);
            sample(token, cause, causeStatus, 503);
            samplesReady.add(true);
            awaitCompleted(incidents(token, planId).required(0).required("sessionId").asText());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_repair_attempt WHERE plan_id=?", Integer.class, planId))
                    .isEqualTo(2);
            assertThat(frames).isEmpty();
        } finally {
            agent.abort();
            fixture.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,RESUME", "true,RESUME", "true,DELETE_RACE", "true,DELETE_ASK", "true,CANCELLED",
            "false,RECOVER", "false,PAUSE", "false,STALE", "false,RESTORE", "false,FAILED"})
    void aFreshBreachAfterFailedVerificationAdmitsOneReadOnlyReviewEvenAfterDeletion(boolean deleted, String action) throws Exception {
        String token = createActorToken();
        String host = "ops-agent-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        var status = new AtomicInteger(200);
        var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/health", exchange -> {
            try (exchange) { exchange.sendResponseHeaders(status.get(), -1); }
        });
        fixture.start();
        try {
            long probe = probe(token, "http://127.0.0.1:" + fixture.getAddress().getPort() + "/health", 500);
            // Manual runs do not consume the probe's first scheduled slot. Only explicit samples may cross verification.
            jdbc.update("UPDATE monitor_probe SET next_run_at=TIMESTAMPADD(DAY,1,NOW()) WHERE id=?", probe);
            sample(token, probe, status, 200);
            var model = mock(ChatModel.class);
            var done = ModelReply.completed(new AssistantMessage("Review recorded."));
            var prompts = new ConcurrentLinkedQueue<Prompt>();
            boolean deletingAsk = "DELETE_ASK".equals(action);
            var ask = new java.util.concurrent.atomic.AtomicBoolean(deletingAsk);
            when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("diagnosis").build());
            when(model.stream(any(Prompt.class))).thenAnswer(call -> {
                Prompt prompt = call.getArgument(0);
                prompts.add(prompt);
                if (prompt.getOptions() instanceof ToolCallingChatOptions tools && tools.getToolCallbacks().stream()
                        .anyMatch(tool -> "readOpsIncident".equals(tool.getToolDefinition().name())) && ask.getAndSet(false)) {
                    return Flux.just(toolCall("incident-ask", "askUser",
                            Map.of("question", "Which service?", "options", List.of("API", "Web"))));
                }
                return Flux.just(done);
            });
            when(model.call(any(Prompt.class))).thenReturn(done);
            when(models.getChatModel(any())).thenReturn(model);
            when(models.getChatModel(any(), any())).thenReturn(model);
            when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "diagnosis"));
            when(models.getContextWindowSize(any())).thenReturn(32_000);
            var plan = request(token, OPS + "/plans", Map.of("name", "Review", "objective", "Review the service",
                    "targetType", "agent", "targetIds", List.of(host), "probeIds", List.of(probe),
                    "networkProbes", List.of(Map.of("probeId", probe, "agentId", host)), "enabled", true));
            long id = plan.required("id").asLong();
            long actor = plan.required("actorId").asLong();
            sample(token, probe, status, 503);
            await().atMost(TIMEOUT).untilAsserted(() -> {
                var latest = opsPlans.detail(id).latestIncident();
                assertThat(latest).isNotNull();
                assertThat(latest.investigationStatus()).as("ask pending in model: %s", ask.get())
                        .isEqualTo(deletingAsk ? "WAITING" : "COMPLETED");
            });
            var initial = opsPlans.detail(id).latestIncident();
            var session = initial.sessionId();
            await().atMost(TIMEOUT).until(() -> !sessionMutationLease.isHeld(session));
            prompts.clear();
            jdbc.update("""
                    INSERT INTO ai_ops_repair_attempt(incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,
                        generation,scope_revision,state,intent_json,before_json,created_at,receipt_at,checked_at)
                    SELECT i.id,?,i.plan_id,i.session_id,i.actor_id,i.agent_id,i.generation,
                        CONCAT(s.plan_version,':',i.binding_version,':',i.probe_version,':',s.plan_version,':',s.run_id),
                        'NOT_VERIFIED','{}','[]',NOW(),TIMESTAMPADD(MINUTE,-31,NOW()),NOW()
                    FROM ai_ops_incident i JOIN ai_ops_start s ON s.incident_id=i.id WHERE i.id=?
                    """, UUID.randomUUID().toString(), initial.id());
            if (deletingAsk) {
                var pending = request(token, "/api/v1/ai/chat/questions?sessionId=" + session, null).required(0);
                var delete = authenticatedRequest(token, "/api/v1/ai/chat/sessions/" + session
                        + "?cancelIncidentAskRunId=" + pending.required("runId").asText()).DELETE().build();
                assertThat(http.send(delete, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
                await().atMost(TIMEOUT).until(() -> "CANCELLED".equals(opsPlans.detail(id).latestIncident().investigationStatus()));
            } else if ("DELETE_RACE".equals(action)) {
                var delete = new java.util.concurrent.atomic.AtomicBoolean(true);
                doAnswer(call -> {
                    if (delete.getAndSet(false)) chat.deleteSession(session, actor);
                    return call.callRealMethod();
                }).when(incidentContext).canStart(any(), argThat(row -> row != null && row.id() == initial.id()));
            } else if (deleted) {
                chat.deleteSession(session, actor);
                jdbc.update("UPDATE ai_ops_start SET status=? WHERE incident_id=?",
                        "CANCELLED".equals(action) ? "CANCELLED" : "INTERRUPTED", initial.id());
            }
            if ("FAILED".equals(action)) jdbc.update("UPDATE ai_ops_start SET status='FAILED' WHERE incident_id=?", initial.id());
            if ("RESTORE".equals(action)) {
                var update = new com.easyshell.server.ai.model.dto.AiChatSessionUpdateRequest();
                update.setArchived(true);
                chat.updateSession(session, update, actor, "test");
                sample(token, probe, status, 502);
                followUps.sweep();
                await().atMost(TIMEOUT).untilAsserted(() ->
                        assertThat(opsPlans.detail(id).latestIncident().followUpStatus()).isEqualTo("CANCELLED"));
                update.setArchived(false);
                chat.updateSession(session, update, actor, "test");
            }
            followUps.sweep();
            assertThat(prompts).isEmpty();
            var blocker = UUID.randomUUID().toString();
            if (!deleted) {
                jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status) VALUES(?,?,?,'WAITING_APPROVAL')",
                        blocker, session, actor);
            }
            sample(token, probe, status, 504);
            if (deleted) followUps.sweep();
            if ("CANCELLED".equals(action)) {
                await().atMost(TIMEOUT).untilAsserted(() ->
                        assertThat(opsPlans.detail(id).latestIncident().followUpStatus()).isEqualTo("CANCELLED"));
                assertThat(prompts).isEmpty();
                return;
            }
            if (!deleted) {
                for (String state : List.of("WAITING_APPROVAL", "WAITING_QUESTION", "RUNNING")) {
                    jdbc.update("UPDATE ai_chat_turn SET status=? WHERE id=?", state, blocker);
                    dueNow(initial.id());
                    followUps.sweep();
                    assertThat(opsPlans.detail(id).latestIncident().followUpStatus()).isEqualTo("PENDING");
                    assertThat(prompts).isEmpty();
                }
                switch (action) {
                    case "RECOVER" -> sample(token, probe, status, 200);
                    case "PAUSE" -> monitorTriggers.wake(actor, id, opsPlans.detail(id).wakeVersion(), false);
                    case "STALE" -> jdbc.update("UPDATE ai_ops_repair_attempt SET scope_revision='stale' WHERE incident_id=?", initial.id());
                    default -> sample(token, probe, status, 507);
                }
                jdbc.update("DELETE FROM ai_chat_turn WHERE id=?", blocker);
                dueNow(initial.id());
                CompletableFuture.allOf(CompletableFuture.runAsync(followUps::sweep),
                        CompletableFuture.runAsync(followUps::sweep)).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                if (!List.of("RESUME", "RESTORE", "FAILED").contains(action)) {
                    await().atMost(TIMEOUT).untilAsserted(() ->
                            assertThat(opsPlans.detail(id).latestIncident().followUpStatus()).isEqualTo("CANCELLED"));
                    assertThat(prompts).isEmpty();
                    return;
                }
            }
            await().atMost(TIMEOUT).untilAsserted(() ->
                    assertThat(opsPlans.detail(id).latestIncident().followUpStatus()).isEqualTo("COMPLETED"));
            var reviewed = opsPlans.detail(id).latestIncident();
            assertThat(reviewed.id()).isEqualTo(initial.id());
            assertThat(reviewed.repairStatus()).isEqualTo("NOT_VERIFIED");
            assertThat(reviewed.value()).isEqualTo(deleted ? 504 : 507);
            var detail = request(token, OPS + "/incidents/" + initial.id(), null);
            assertThat(detail.at("/latest/value").asDouble()).isEqualTo(reviewed.value());
            assertThat(detail.at("/progress/sessionId").asText()).isEqualTo(reviewed.sessionId());
            assertThat(reviewed.sessionId()).isNotNull();
            assertThat(reviewed.sessionId().equals(session)).isEqualTo(!deleted);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ai_chat_input WHERE session_id=? AND input_kind='OPS_FOLLOW_UP'
                        AND source_ref=? AND requested_by IS NULL
                    """, Integer.class, reviewed.sessionId(), "ops:" + initial.id())).isOne();
            var path = OPS + "/sessions/" + reviewed.sessionId() + "/plan-approval";
            var policy = request(token, path, null);
            assertThat(policy.at("/incident/id").asLong()).isEqualTo(initial.id());
            assertThat(policy.hasNonNull("approvals")).isEqualTo(!deleted && !"FAILED".equals(action));
            assertThat(send(createActorToken(), path, null).statusCode()).isEqualTo(404);
            assertThat(prompts).hasSize(1);
            var review = prompts.element();
            assertThat(review.getUserMessage().getText()).contains("NOT_VERIFIED", "504");
            if (!deleted) assertThat(review.getUserMessage().getText()).contains("507");
            if (review.getOptions() instanceof ToolCallingChatOptions tools) assertThat(tools.getToolCallbacks()).isEmpty();
            var messages = request(token, "/api/v1/ai/chat/sessions/" + reviewed.sessionId() + "/messages", null);
            assertThat(messages.findValuesAsText("taskOrigin")).containsOnlyOnce("OPS_FOLLOW_UP");
            assertThat(messages.get(messages.size() - 1).required("role").asText()).isEqualTo("assistant");
            assertThat(messages.get(messages.size() - 1).required("content").asText()).isEqualTo("Review recorded.");
            await().atMost(TIMEOUT).until(() -> !sessionMutationLease.isHeld(reviewed.sessionId()));
            jdbc.update("UPDATE ai_chat_message SET content='' WHERE id=?", messages.get(messages.size() - 1).required("id").asLong());
            assertThat(opsPlans.detail(id).latestIncident().followUpStatus()).isEqualTo("NO_REPORT");
            chat.deleteSession(reviewed.sessionId(), actor);
            sample(token, probe, status, 505);
            followUps.sweep();
            assertThat(opsPlans.detail(id).latestIncident().sessionId()).isNull();
            assertThat(prompts).hasSize(1);
        } finally {
            fixture.stop(0);
        }
    }

    private void dueNow(long incident) {
        jdbc.update("UPDATE ai_ops_follow_up SET due_at=TIMESTAMPADD(SECOND,-1,NOW()) WHERE incident_id=?", incident);
    }

    @Test
    void aHostIncidentResumesTheOriginalScriptExactlyOnceUnderThePlanPolicy() throws Exception {
        String token = createActorToken();
        String host = "ops-agent-" + UUID.randomUUID().toString().substring(0, 8);
        createAgent(host);
        var frames = new LinkedBlockingQueue<JsonNode>();
        WebSocket agent = connectAgent(host, frames);
        var status = new AtomicInteger(200);
        var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/health", exchange -> {
            try (exchange) { exchange.sendResponseHeaders(status.get(), -1); }
        });
        fixture.start();
        try {
            await().atMost(TIMEOUT).until(() -> agentHandler.isAgentConnected(host));
            long probe = probe(token, "http://127.0.0.1:" + fixture.getAddress().getPort() + "/health", 500);
            sample(token, probe, status, 200);
            var resumed = new CompletableFuture<JsonNode>();
            String script = "systemctl is-enabled docker";
            var model = mock(ChatModel.class);
            var done = ModelReply.completed(new AssistantMessage("Observed."));
            when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("diagnosis").build());
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                var last = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                        .map(ToolResponseMessage.class::cast).reduce((previous, latest) -> latest);
                if (last.isPresent()) {
                    var result = last.get().getResponses().get(0);
                    if ("diagnose".equals(result.id())) resumed.complete(json.readTree(result.responseData()));
                    return Flux.just(done);
                }
                if (prompt.getOptions() instanceof ToolCallingChatOptions options && options.getToolCallbacks()
                        .stream().anyMatch(tool -> "readOpsIncident".equals(tool.getToolDefinition().name()))) {
                    return Flux.just(toolCall("diagnose", "executeScript", Map.of("agentIds", List.of(host), "scriptContent", script)));
                }
                return Flux.just(done);
            });
            when(model.call(any(Prompt.class))).thenReturn(done);
            when(models.getChatModel(any())).thenReturn(model);
            when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "diagnosis"));
            when(models.getContextWindowSize(any())).thenReturn(32_000);
            var plan = request(token, OPS + "/plans", Map.of("name", "Diagnostics", "objective", "Investigate failures",
                    "targetType", "agent", "targetIds", List.of(host), "probeIds", List.of(probe),
                    "networkProbes", List.of(Map.of("probeId", probe, "agentId", host)), "enabled", true,
                    "incidentScriptLevels", List.of("LOW", "MEDIUM"),
                    "autoApproveLevels", List.of("LOW", "MEDIUM")));
            long id = plan.required("id").asLong();
            sample(token, probe, status, 503);
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(incidents(token, id).size()).isOne());
            String session = incidents(token, id).required(0).required("sessionId").asText();
            var job = frames.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(job).as("waits=%s", jdbc.queryForList(
                    "SELECT state,pending_tool_name FROM ai_chat_continuation WHERE session_id=?", session)).isNotNull();
            assertThat(job.required("script").asText()).isEqualTo(script);
            returnSuccess(agent, job);
            var receipt = resumed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            String pending = receipt.required("confirmationTaskId").asText();
            assertThat(jdbc.queryForObject("SELECT risk_level FROM dispatch_confirmation WHERE pending_task_id=?",
                    String.class, pending)).isEqualTo("MEDIUM");
            assertApprovalHandoff(session, pending, plan.required("actorId").asLong(), "AUTO_OPS_PLAN", receipt);
            awaitCompleted(session);
            var path = OPS + "/sessions/" + session + "/plan-approval";
            assertThat(request(token, path, null).required("approvals").required("levels")).isEqualTo(plan.required("autoApproveLevels"));
            assertThat(send(createActorToken(), path, null).statusCode()).isEqualTo(404);
            opsAutoApproval.reconcile();
            assertThat(frames).isEmpty();
            sample(token, probe, status, 200);
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(request(token, path, null).hasNonNull("approvals")).isFalse());
        } finally {
            agent.abort();
            fixture.stop(0);
        }
    }

    private record BlockedClaim(String jobId, AgentWebSocketHandler.DispatchResult result, int attempts) {}

    private CompletableFuture<BlockedClaim> contendWithSnapshotWrite(String host) {
        var blocked = new CompletableFuture<BlockedClaim>();
        // Hold only the original snapshot, on a separate connection, during the first real send claim.
        doAnswer(call -> {
            Job job = call.getArgument(1);
            try (var writer = jdbc.getDataSource().getConnection()) {
                writer.setAutoCommit(false);
                try (var lock = writer.prepareStatement("""
                        SELECT run_id FROM ai_chat_run_snapshot WHERE run_id=(
                            SELECT s.run_id FROM ai_ops_start s JOIN ai_ops_repair_attempt a ON a.session_id=s.session_id
                            WHERE a.dispatched_task_id=? AND a.pending_task_id IS NULL) FOR UPDATE
                        """)) {
                    lock.setString(1, job.getTaskId());
                    try (var rows = lock.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                    }
                    var result = (AgentWebSocketHandler.DispatchResult) call.callRealMethod();
                    int attempts = jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt WHERE job_id=?",
                            Integer.class, job.getId());
                    blocked.complete(new BlockedClaim(job.getId(), result, attempts));
                    return result;
                } finally {
                    writer.rollback();
                }
            } catch (Throwable failure) {
                blocked.completeExceptionally(failure);
                throw failure;
            }
        }).doCallRealMethod().when(agentHandler).dispatchJobDetailed(eq(host), any(), any(), anyInt(), anyLong(), anyBoolean());
        return blocked;
    }

    private long probe(String token, String target, int threshold) throws Exception {
        return request(token, "/api/v1/monitor/probes", Map.of("name", target, "kind", "HTTP", "target", target,
                "intervalSeconds", 86400, "alertJson",
                json.writeValueAsString(Map.of("metric", "status_code", "comparator", "GTE", "threshold", threshold))))
                .required("id").asLong();
    }

    private void assertApprovalHandoff(String session, String task, long actor, String decision, JsonNode receipt)
            throws Exception {
        assertThat(receipt.required("confirmationTaskId").asText()).isEqualTo(task);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_input WHERE source_ref=? AND delivery='DECISION'",
                Integer.class, task)).isOne();
        boolean automatic = "AUTO_OPS_PLAN".equals(decision);
        var answers = jdbc.queryForList("""
                SELECT w.answer_json FROM ai_chat_input i
                JOIN ai_chat_continuation w ON w.id=i.continuation_id AND w.wait_ref=i.source_ref
                    AND w.session_id=i.session_id AND w.user_id=i.execution_user_id AND w.suspended_run_id=i.run_id
                JOIN ai_chat_shell_invocation v ON v.approval_task_id=w.wait_ref AND v.session_id=w.session_id
                    AND v.actor_user_id=w.user_id AND v.origin_run_id=i.run_id AND v.tool_name=w.pending_tool_name
                JOIN ai_chat_run_attempt a ON a.run_id=i.run_id AND a.session_id=i.session_id
                JOIN ai_chat_run_attempt b ON b.run_id=w.successor_run_id AND b.session_id=i.session_id
                    AND b.turn_id=a.turn_id AND b.attempt_no=a.attempt_no+1
                WHERE i.session_id=? AND i.source_ref=? AND i.execution_user_id=? AND i.decision=? AND i.input_kind=?
                    AND w.state='RESUMED' AND w.wait_kind='RISK_CONFIRMATION' AND a.status='SUSPENDED'
                    AND i.delivery='DECISION' AND i.message_id IS NULL AND i.queue_item_id IS NULL
                """ + (automatic ? " AND i.requested_by IS NULL" : " AND i.requested_by=i.execution_user_id"),
                String.class, session, task, actor, decision, automatic ? "APPROVAL_AUTO" : "APPROVAL");
        assertThat(answers).hasSize(1);
        assertThat(json.readTree(answers.get(0))).isEqualTo(receipt);
    }

    private static Map<String, Object> condition(long probeId, String operator, int threshold) {
        return Map.of("probeId", probeId, "metric", "status_code", "operator", operator, "threshold", threshold);
    }

    private ChatResponse bindGroup(Prompt prompt, String group) throws Exception {
        var callbacks = ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks();
        assertThat(callbacks).extracting(tool -> tool.getToolDefinition().name()).contains("manageTools");
        if (!"ops.repair".equals(group)) {
            assertThat(callbacks).filteredOn(tool -> "executeScript".equals(tool.getToolDefinition().name()))
                    .singleElement().isInstanceOf(com.easyshell.server.ai.capability.CapabilityRegistry.OutsideScope.class);
        }
        return toolCall("bind-group", "manageTools", Map.of("operation", "bind", "groupIds", List.of(group)));
    }

    private void assertBound(Prompt prompt, ToolResponseMessage.ToolResponse result, String... expected) throws Exception {
        assertThat(result.id()).isEqualTo("bind-group");
        assertThat(json.readTree(result.responseData()).required("status").asText()).isEqualTo("NEXT_STEP");
        assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks())
                .extracting(tool -> tool.getToolDefinition().name()).contains(expected);
    }

    private ChatResponse toolCall(String id, String name, Map<String, ?> arguments) throws Exception {
        return ModelReply.completed(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, json.writeValueAsString(arguments))))
                .build());
    }

    private String grantState(long id) {
        return jdbc.queryForObject("SELECT state FROM ai_ops_repair_authorization WHERE id=?", String.class, id);
    }

    private void settleTrialAcrossPlanLock(WebSocket agent, JsonNode execute, long plan) throws Exception {
        String job = execute.required("jobId").asText();
        var locked = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var owner = CompletableFuture.runAsync(() -> transactions.executeWithoutResult(tx -> {
            jdbc.queryForObject("SELECT id FROM ai_ops_plan WHERE id=? FOR UPDATE", Long.class, plan);
            locked.complete(null);
            release.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join();
        }));
        try {
            locked.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            returnSuccess(agent, execute, "2\n");
            waitForReceipt(job);
            await().atMost(TIMEOUT).untilAsserted(() -> {
                var row = jdbc.queryForMap("""
                        SELECT r.status,r.error_code,r.dispatch_state FROM monitor_probe_run r
                        JOIN monitor_probe_dispatch d ON d.run_id=r.id WHERE d.job_id=?
                        """, job);
                assertThat(row.get("error_code")).isNotNull();
            });
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM monitor_probe_run r JOIN monitor_probe_dispatch d ON d.run_id=r.id
                    WHERE d.job_id=? AND r.status='RUNNING' AND r.dispatch_state='BOUND'
                        AND r.error_code='OPS_ADMISSION_BUSY' AND r.next_check_at IS NOT NULL AND r.result_json IS NULL
                    """, Integer.class, job)).isOne();
        } finally {
            release.complete(null);
            owner.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private void returnSuccess(WebSocket agent, JsonNode execute) throws Exception {
        returnSuccess(agent, execute, "operations-repair-fixture");
    }

    private void returnSuccess(WebSocket agent, JsonNode execute, String output) throws Exception {
        agent.sendText(json.writeValueAsString(Map.of("type", "result", "jobId", execute.required("jobId").asText(),
                "status", 2, "exitCode", 0, "output", output)), true).join();
    }

    private void waitForReceipt(String jobId) {
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT status FROM job WHERE id=?", Integer.class, jobId)).isEqualTo(2));
    }

    private void createAgent(String agentId) {
        Agent agent = new Agent();
        agent.setId(agentId);
        agent.setHostname("ops-test-agent");
        agent.setIp("127.0.0.1");
        agent.setOs("linux");
        agent.setStatus(1);
        agent.observeHeartbeat(Instant.now());
        agents.saveAndFlush(agent);
        identities.initializeExisting(List.of(agentId));
    }

    private long createCluster(String host) {
        var cluster = new Cluster();
        cluster.setName(host);
        long id = clusters.saveAndFlush(cluster).getId();
        memberships.addAgents(id, List.of(host));
        return id;
    }

    private WebSocket connectAgent(String agentId, LinkedBlockingQueue<JsonNode> frames) throws Exception {
        return http.newWebSocketBuilder().header("Authorization", "Bearer " + jwt.generateBoundAgentToken(agentId, 1))
                .connectTimeout(TIMEOUT).buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws/agent/" + agentId),
                        new WebSocket.Listener() {
                            private final StringBuilder buffer = new StringBuilder();

                            @Override
                            public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                                buffer.append(data);
                                if (last) {
                                    try {
                                        var frame = json.readTree(buffer.toString());
                                        if ("execute".equals(frame.path("type").asText())) frames.add(frame);
                                    } catch (java.io.IOException invalid) {
                                        return CompletableFuture.failedFuture(invalid);
                                    }
                                    buffer.setLength(0);
                                }
                                socket.request(1);
                                return CompletableFuture.completedFuture(null);
                            }
                        }).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }

    private JsonNode incidents(String token, long planId) throws Exception {
        return request(token, OPS + "/incidents?planId=" + planId, null);
    }

    private int launchedIncidents(long planId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM ai_ops_start
                WHERE plan_id=? AND incident_id IS NOT NULL AND run_id IS NOT NULL
                """, Integer.class, planId);
    }

    private void assertRecoveredModel(String token, String session, String expected) throws Exception {
        String path = "/api/v1/ai/chat/sessions/" + session;
        var recovery = request(token, path + "/recovery", null);
        assertThat(recovery.required("messages").findValuesAsText("actualModel")).containsExactly(expected);
        var events = recovery.required("run").required("presentationEvents");
        assertThat(events.findValuesAsText("actualModel")).containsExactly(expected);
        assertThat(events.findValuesAsText("type")).contains("MODEL_USED");
        assertThat(request(token, path + "/messages/page", null).required("items").findValuesAsText("actualModel"))
                .containsExactly(expected);
    }

    private void awaitCompleted(String sessionId) {
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM ai_chat_turn WHERE session_id=? AND status='COMPLETED'
                """, Integer.class, sessionId)).isEqualTo(1));
    }

    private void sample(String token, long probeId, AtomicInteger fixtureStatus, int status) throws Exception {
        sampleNetwork(token, probeId, fixtureStatus, status, "HTTP");
    }

    private void sampleNetwork(String token, long probeId, AtomicInteger fixtureStatus, int status, String kind) throws Exception {
        fixtureStatus.set(status);
        boolean bandwidth = "BANDWIDTH".equals(kind);
        String metric = bandwidth ? "success_percent" : "status_code";
        int value = bandwidth ? (status == 200 ? 100 : 0) : status;
        long previousRun = jdbc.queryForObject(
                "SELECT COALESCE(MAX(id),0) FROM monitor_probe_run WHERE probe_id=?", Long.class, probeId);
        request(token, "/api/v1/monitor/probes/" + probeId + "/run", Map.of());
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM monitor_metric_point
                WHERE probe_id=? AND run_id>? AND metric_key=? AND value_double=?
                """, Integer.class, probeId, previousRun, metric, value)).isPositive());
    }

    private String createActorToken() {
        User actor = createActor();
        return jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L);
    }

    private User createActor() {
        User actor = new User();
        actor.setUsername("ai-ops-test-" + UUID.randomUUID().toString().substring(0, 8));
        actor.setPassword("{noop}unused");
        actor.setRole("super_admin");
        actor.setStatus(1);
        users.saveAndFlush(actor);
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES (?,0)", actor.getId());
        jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
        return actor;
    }

    private JsonNode request(String token, String path, Object body) throws Exception {
        var response = send(token, path, body);
        assertThat(response.statusCode()).as("%s: %s", path, response.body()).isEqualTo(200);
        JsonNode envelope = json.readTree(response.body());
        assertThat(envelope.path("code").asInt()).as("%s: %s", path, envelope.path("message")).isEqualTo(200);
        return envelope.path("data");
    }

    private CompletableFuture<HttpResponse<String>> sendChatRun(String token, String session, String message) throws Exception {
        return sendChatRun(token, Map.of("sessionId", session, "message", message));
    }

    private CompletableFuture<HttpResponse<String>> sendChatRun(String token, Map<String, ?> body) throws Exception {
        return http.sendAsync(authenticatedRequest(token, "/api/v1/ai/chat/runs")
                .header("Content-Type", "application/json").header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder authenticatedRequest(String token, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token).timeout(TIMEOUT);
    }

    private HttpResponse<String> send(String token, String path, Object body) throws Exception {
        var builder = authenticatedRequest(token, path);
        if (body != null) {
            builder.header("Content-Type", "application/json")
                    .method(path.endsWith("/auto-approve") ? "PUT" : "POST",
                            HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
