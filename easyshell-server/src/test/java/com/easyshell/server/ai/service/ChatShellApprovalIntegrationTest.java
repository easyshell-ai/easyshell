package com.easyshell.server.ai.service;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Model stub and loopback Agent; real HTTP approval, dispatch, result validation and recovery. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ChatShellApprovalIntegrationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final String CHAT = "/api/v1/ai/chat";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String mysqlUrl = System.getenv("EASYSHELL_CHAT_PROOF_MYSQL_URL");
        if (mysqlUrl != null) {
            if (!mysqlUrl.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]{2,5}/easyshell_chat_proof_[a-f0-9]{12}"
                    + "\\?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC")) {
                throw new IllegalArgumentException("An isolated loopback database is required for the chat proof");
            }
            registry.add("spring.datasource.url", () -> mysqlUrl);
            registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
            registry.add("spring.datasource.username", () -> "chat_proof");
            registry.add("spring.datasource.password", () -> System.getenv("EASYSHELL_CHAT_PROOF_MYSQL_PASSWORD"));
            registry.add("spring.flyway.locations", () -> "classpath:db/finalmigration");
            registry.add("spring.jpa.mapping-resources", () -> "db/final-schema/chat-orm.xml");
            return;
        }
        String url = TemplateH2Database.newUrl(";MODE=MySQL");
        registry.add("spring.datasource.url", () -> url);
    }

    @TestBean
    DispatchConfirmationHmac dispatchConfirmationHmac;

    static DispatchConfirmationHmac dispatchConfirmationHmac() {
        return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
    }

    @MockitoBean StringRedisTemplate redis;
    @MockitoBean ChatModelFactory models;
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired AgentRepository agents;
    @Autowired DispatchConfirmationRepository confirmations;
    @Autowired DispatchConfirmationService approvals;
    @Autowired PlatformTransactionManager transactions;
    @Autowired HostIdentityService identities;
    @Autowired AgentWebSocketHandler agentHandler;
    @Autowired JwtUtils jwt;
    @Autowired AiChatContinuationService continuations;
    @Autowired AgenticConfigService settings;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void approvalDispatchesOneJobAndTheResumedModelReadsItsReceipt() throws Exception {
        setTracePersistence(true);
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String agentId = "ag-chat-receipt-" + suffix;
        String marker = "chat-receipt-" + suffix;
        String script = "printf '%s' " + marker;
        User actor = createActor(suffix);
        createAgent(agentId);
        String bearer = jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L);
        var receipt = new CompletableFuture<String>();
        var modelRead = new AtomicReference<String>();
        configureModel(agentId, script, receipt, modelRead);

        var agentFrames = new LinkedBlockingQueue<JsonNode>();
        WebSocket socket = connectAgent(agentId, agentFrames);
        try {
            await().atMost(TIMEOUT).until(() -> agentHandler.isAgentConnected(agentId));
            JsonNode started = request(bearer, CHAT + "/runs", Map.of(
                    "message", "Run the read-only Shell script and read its output.",
                    "targetAgentIds", List.of(agentId), "enableTools", true, "skipPlanning", true));
            String sessionId = started.required("sessionId").asText();
            String originRunId = started.required("runId").asText();
            String session = CHAT + "/sessions/" + sessionId;
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(
                    jdbc.queryForObject("SELECT status FROM ai_chat_run_snapshot WHERE run_id=?",
                            String.class, originRunId)).isEqualTo("WAITING_INPUT"));
            JsonNode pending = request(bearer, session + "/approvals", null).required(0);
            String approvalId = pending.required("id").asText();
            JsonNode pendingInvocation = invocationForApproval(bearer, session, approvalId);
            String invocationId = pendingInvocation.required("invocationId").asText();
            assertThat(pendingInvocation.path("executionStatus").asText()).isEqualTo("PENDING_CONFIRMATION");
            assertThat(pendingInvocation.path("originRunId").asText()).isEqualTo(originRunId);
            assertThat(pendingInvocation.path("dispatchedTaskId").asText()).isEmpty();
            JsonNode origin = request(bearer, CHAT + "/runs/" + originRunId, null);
            assertThat(StreamSupport.stream(origin.path("events").spliterator(), false)
                    .map(frame -> frame.path("event"))
                    .anyMatch(event -> "TOOL_CALL".equals(event.path("type").asText())
                            && invocationId.equals(event.path("callId").asText()))).isTrue();
            assertThat(StreamSupport.stream(request(bearer, session + "/trace", null).spliterator(), false)
                    .anyMatch(row -> "tool_call".equals(row.path("role").asText())
                            && invocationId.equals(row.path("invocationId").asText()))).isTrue();
            assertThat(countTasks(actor.getId())).isEqualTo(1);
            assertThat(countJobs(agentId)).isZero();
            assertThat(agentFrames).isEmpty();

            HttpRequest decision = buildRequest(bearer, CHAT + "/approve/" + approvalId, Map.of());
            var first = http.sendAsync(decision, HttpResponse.BodyHandlers.ofString());
            var second = http.sendAsync(decision, HttpResponse.BodyHandlers.ofString());
            continuations.repairOrphanedWaitingRuns();
            var decisions = List.of(first.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS),
                    second.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            assertThat(decisions).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 409);
            var accepted = json.readTree(decisions.stream().filter(decided -> decided.statusCode() == 200)
                    .findFirst().orElseThrow().body()).path("data");
            assertThat(accepted.path("suspendedRunId").asText()).isEqualTo(originRunId);

            JsonNode execute = agentFrames.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(execute).isNotNull();
            assertThat(execute.path("type").asText()).isEqualTo("execute");
            assertThat(execute.path("script").asText()).isEqualTo(script);
            String taskId = execute.required("taskId").asText();
            String jobId = execute.required("jobId").asText();
            assertThat(taskId).isNotEqualTo(approvalId).isEqualTo(jdbc.queryForObject(
                    "SELECT dispatched_task_id FROM dispatch_confirmation WHERE pending_task_id=?",
                    String.class, approvalId));

            // Only run the fixed local fixture after verifying that the Agent got exactly that script.
            Process process = new ProcessBuilder("sh", "-c", script).start();
            String output;
            try {
                assertThat(process.waitFor(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
            socket.sendText(json.writeValueAsString(Map.of("type", "result", "jobId", jobId,
                    "status", 2, "exitCode", process.exitValue(), "output", output)), true).join();
            await().atMost(TIMEOUT).untilAsserted(() -> {
                JsonNode detail = request(bearer, "/api/v1/task/" + taskId, null);
                assertThat(detail.path("task").path("status").asInt(-1)).isEqualTo(2);
                JsonNode job = detail.path("jobs").required(0);
                assertThat(job.path("exitCode").asInt(-1)).isZero();
                assertThat(job.path("output").asText()).isEqualTo(marker);
            });
            receipt.complete(taskId);

            await().atMost(TIMEOUT).untilAsserted(() -> {
                assertThat(modelRead.get()).contains(marker);
                assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_turn WHERE session_id=?",
                        String.class, sessionId)).isEqualTo("COMPLETED");
                assertThat(continuations.findByWaitRef(approvalId).state()).isEqualTo("RESUMED");
            });
            JsonNode modelOutput = json.readTree(modelRead.get());
            assertThat(modelOutput.path("taskId").asText()).isEqualTo(taskId);
            assertThat(modelOutput.path("jobs").required(0).path("exitCode").asInt(-1)).isZero();
            String successor = continuations.findByWaitRef(approvalId).successorRunId();
            assertThat(successor).isNotBlank().isNotEqualTo(originRunId);
            if (accepted.hasNonNull("resumedRunId")) {
                assertThat(accepted.path("resumedRunId").asText()).isEqualTo(successor);
            }

            JsonNode history = request(bearer, session + "/approval-history", null);
            JsonNode approval = StreamSupport.stream(history.spliterator(), false)
                    .filter(row -> approvalId.equals(row.path("taskId").asText())).findFirst().orElseThrow();
            assertThat(approval.path("dispatchedTaskId").asText()).isEqualTo(taskId);
            assertThat(approval.path("runId").asText()).isEqualTo(originRunId);
            assertThat(approval.path("assistantMessageId").asLong()).isPositive();
            assertThat(approval.path("state").asText()).isEqualTo("SUCCESS");
            JsonNode finishedInvocation = invocationForApproval(bearer, session, approvalId);
            assertThat(finishedInvocation.path("invocationId").asText()).isEqualTo(invocationId);
            assertThat(finishedInvocation.path("dispatchedTaskId").asText()).isEqualTo(taskId);
            assertThat(finishedInvocation.path("executionStatus").asText()).isEqualTo("SUCCESS");
            assertThat(finishedInvocation.path("receiptAvailable").asBoolean()).isTrue();
            assertThat(request(bearer, session + "/messages", null).toString())
                    .contains("Receipt checked", invocationId, approvalId);

            continuations.repairOrphanedWaitingRuns();
            assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_run_snapshot WHERE run_id=?",
                    String.class, originRunId)).isEqualTo("WAITING_INPUT");
            assertThat(countTasks(actor.getId())).isEqualTo(2);
            assertThat(countJobs(agentId)).isEqualTo(1);
            assertThat(agentFrames).isEmpty();
        } finally {
            receipt.cancel(false);
            socket.abort();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"REJECTED", "EXPIRED"})
    void aNegativeDecisionDoesNotDispatchThePausedCallOrItsSibling(String outcome) throws Exception {
        setTracePersistence(false);
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String agentId = "ag-chat-decision-" + suffix;
        User actor = createActor(suffix);
        createAgent(agentId);
        String bearer = jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L);
        ChatModel model = mock(ChatModel.class);
        var responses = new AtomicReference<List<ToolResponseMessage.ToolResponse>>();
        String pausedArgs = json.writeValueAsString(Map.of("scriptContent", "printf '%s' paused-" + suffix,
                "agentIds", List.of(agentId)));
        String laterArgs = json.writeValueAsString(Map.of("scriptContent", "echo later-" + suffix,
                "agentIds", List.of(agentId)));
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
            if (last instanceof ToolResponseMessage tool) {
                responses.set(tool.getResponses());
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("Decision checked")))));
            }
            var calls = List.of(new AssistantMessage.ToolCall("provider-paused", "function", "executeScript", pausedArgs),
                    new AssistantMessage.ToolCall("provider-later", "function", "executeScript", laterArgs));
            return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                    .toolCalls(calls).build()))));
        });
        resolveModel(model);

        JsonNode started = request(bearer, CHAT + "/runs", Map.of(
                "message", "Run the two read-only Shell scripts.",
                "targetAgentIds", List.of(agentId), "enableTools", true, "skipPlanning", true));
        String sessionId = started.required("sessionId").asText();
        String originRunId = started.required("runId").asText();
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(
                jdbc.queryForObject("SELECT status FROM ai_chat_run_snapshot WHERE run_id=?",
                        String.class, originRunId)).isEqualTo("WAITING_INPUT"));
        String session = CHAT + "/sessions/" + sessionId;
        String approvalId = request(bearer, session + "/approvals", null)
                .required(0).required("id").asText();
        if ("EXPIRED".equals(outcome)) {
            // Set the signed deadline on only this isolated test row; the real expiry scheduler owns the decision.
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                var confirmation = confirmations.lockByPendingTaskId(approvalId).orElseThrow();
                confirmation.setExpiresAt(LocalDateTime.now().minusSeconds(1).truncatedTo(ChronoUnit.MICROS));
                confirmation.setIntentHmac(dispatchConfirmationHmac.sign(confirmation));
            });
            approvals.expirePending();
        } else {
            request(bearer, CHAT + "/reject/" + approvalId, Map.of());
        }
        var repeatedDecision = http.send(buildRequest(bearer, CHAT + "/approve/" + approvalId, Map.of()),
                HttpResponse.BodyHandlers.discarding());
        assertThat(repeatedDecision.statusCode()).isEqualTo(409);

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(responses.get()).isNotNull().extracting(ToolResponseMessage.ToolResponse::id)
                    .containsExactly("provider-paused", "provider-later");
            assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_turn WHERE session_id=?",
                    String.class, sessionId)).isEqualTo("COMPLETED");
        });
        assertThat(json.readTree(responses.get().get(0).responseData()).path("status").asText()).isEqualTo(outcome);
        assertThat(json.readTree(responses.get().get(1).responseData()).path("status").asText()).isEqualTo("NOT_EXECUTED");
        JsonNode invocation = invocationForApproval(bearer, session, approvalId);
        assertThat(invocation.path("executionStatus").asText()).isEqualTo(outcome);
        assertThat(invocation.path("dispatchedTaskId").asText()).isEmpty();
        assertThat(request(bearer, session + "/trace", null).size()).isZero();
        assertThat(countTasks(actor.getId())).isEqualTo(1);
        assertThat(countJobs(agentId)).isZero();
    }

    private void configureModel(String agentId, String script, CompletableFuture<String> receipt,
                                AtomicReference<String> modelRead) throws Exception {
        ChatModel model = mock(ChatModel.class);
        String args = json.writeValueAsString(Map.of("scriptContent", script, "agentIds", List.of(agentId)));
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
            if (!(last instanceof ToolResponseMessage tool)) {
                return Flux.just(response("call-dispatch", "executeScript", args));
            }
            var result = tool.getResponses().get(0);
            if ("call-dispatch".equals(result.id())) {
                JsonNode dispatch = json.readTree(result.responseData());
                assertThat(dispatch.path("status").asText()).isEqualTo("DISPATCHED");
                String taskId = receipt.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                assertThat(dispatch.path("taskId").asText()).isEqualTo(taskId);
                return Flux.just(response("call-read", "getTaskOutput",
                        json.writeValueAsString(Map.of("taskId", taskId))));
            }
            assertThat(result.id()).isEqualTo("call-read");
            modelRead.set(result.responseData());
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("Receipt checked")))));
        });
        resolveModel(model);
    }

    private void resolveModel(ChatModel model) {
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "receipt"));
        when(models.getContextWindowSize(any())).thenReturn(32_000);
    }

    private static ChatResponse response(String id, String name, String args) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, args))).build())));
    }

    private User createActor(String suffix) {
        User actor = new User();
        actor.setUsername("chat-receipt-" + suffix);
        actor.setPassword("{noop}unused");
        actor.setRole("super_admin");
        actor.setStatus(1);
        users.saveAndFlush(actor);
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES (?,0)", actor.getId());
        jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
        return actor;
    }

    private void createAgent(String agentId) {
        Agent agent = new Agent();
        agent.setId(agentId);
        agent.setHostname("chat-receipt-loopback");
        agent.setIp("127.0.0.1");
        agent.setOs("linux");
        agent.setStatus(1);
        agent.observeHeartbeat(Instant.now());
        agents.saveAndFlush(agent);
        identities.initializeExisting(List.of(agentId));
    }

    private long countJobs(String agentId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE agent_id=?", Long.class, agentId);
    }

    private long countTasks(Long actorId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM task WHERE created_by=?", Long.class, actorId);
    }

    private void setTracePersistence(boolean enabled) {
        String key = "ai.iteration.persistence.enabled";
        assertThat(jdbc.update("UPDATE system_config SET config_value=? WHERE config_key=?",
                Boolean.toString(enabled), key)).isEqualTo(1);
        settings.invalidate(key);
    }

    private JsonNode invocationForApproval(String bearer, String session, String approvalId) throws Exception {
        return StreamSupport.stream(request(bearer, session + "/shell-invocations", null).spliterator(), false)
                .filter(row -> approvalId.equals(row.path("approvalTaskId").asText())).findFirst().orElseThrow();
    }

    private JsonNode request(String token, String path, Object body) throws Exception {
        var response = http.send(buildRequest(token, path, body), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path).isEqualTo(200);
        JsonNode envelope = json.readTree(response.body());
        assertThat(envelope.path("code").asInt()).as("%s: %s", path, envelope.path("message")).isEqualTo(200);
        return envelope.path("data");
    }

    private HttpRequest buildRequest(String token, String path, Object body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(TIMEOUT).header("Authorization", "Bearer " + token);
        if (body != null) {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            if (path.endsWith("/runs")) builder.header("Idempotency-Key", UUID.randomUUID().toString());
        }
        return builder.build();
    }

    private WebSocket connectAgent(String agentId, LinkedBlockingQueue<JsonNode> frames) throws Exception {
        return http.newWebSocketBuilder().header("Authorization", "Bearer " + jwt.generateBoundAgentToken(agentId, 1))
                .connectTimeout(TIMEOUT).buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws/agent/" + agentId),
                        new WebSocket.Listener() {
                            private final StringBuilder message = new StringBuilder();

                            @Override
                            public CompletableFuture<Void> onText(WebSocket socket, CharSequence data, boolean last) {
                                message.append(data);
                                if (last) {
                                    try {
                                        frames.add(json.readTree(message.toString()));
                                    } catch (java.io.IOException invalid) {
                                        return CompletableFuture.failedFuture(invalid);
                                    }
                                    message.setLength(0);
                                }
                                socket.request(1);
                                return CompletableFuture.completedFuture(null);
                            }
                        }).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }
}
