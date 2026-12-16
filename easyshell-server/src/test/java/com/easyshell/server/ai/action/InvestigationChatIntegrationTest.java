package com.easyshell.server.ai.action;

import com.easyshell.server.ai.model.vo.ChatTargetRef;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.service.AiChatQueueRepository;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.SessionDeliveryGate;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.support.AiLifecycleDatabase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class InvestigationChatIntegrationTest {
    private static final String REQUEST = "Start a security investigation";
    private static final String REVIEW = "How many security investigations started yesterday?";
    private static final String INVESTIGATION = "prepareSecurityInvestigation";
    private static final String PLAN = "prepareOpsPlan";
    private static final String OBJECTIVE = "Review security on the selected host";
    private static final String SCOPE = "Recent activity";
    private static final Duration TIMEOUT = Duration.ofSeconds(25);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        AiLifecycleDatabase.SCAN.configure(registry);
    }

    @TestBean DispatchConfirmationHmac dispatchConfirmationHmac;
    static DispatchConfirmationHmac dispatchConfirmationHmac() {
        return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
    }

    @MockitoBean StringRedisTemplate redis;
    @MockitoBean ChatModelFactory models;
    @MockitoBean AgentConnectionProbe connections;
    @Autowired JdbcTemplate jdbc;
    @Autowired AiChatQueueRepository queue;
    @Autowired SessionDeliveryGate delivery;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired JwtUtils jwt;
    @LocalServerPort int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final String key = UUID.randomUUID().toString();
    private final String host = "investigation-" + key.substring(0, 12);
    private final List<Prompt> prompts = new CopyOnWriteArrayList<>();
    private volatile List<String> preparations = List.of(INVESTIGATION);
    private volatile ProviderGate scanProvider = new ProviderGate();
    private volatile ProviderGate pendingAnswer;
    private volatile boolean askDuringScan;
    private volatile boolean readUndatedRecords;
    private long actor;
    private String token;
    private Account reader;

    private record Account(long id, String token) {}

    private Account account(String name) {
        var user = new User();
        user.setUsername(name + "-" + key.substring(0, 12));
        user.setPassword("{noop}unused");
        user.setRole("super_admin");
        user.setStatus(1);
        long id = users.saveAndFlush(user).getId();
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES (?,0)", id);
        return new Account(id, jwt.generateAccessToken(id, user.getUsername(), 0L));
    }

    @BeforeEach
    void prepare() {
        var owner = account("operator");
        actor = owner.id();
        token = owner.token();
        reader = account("reader");
        jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,'fixture-node','192.0.2.7',1)", host);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,7,1)", host);
        when(connections.isConnected(host)).thenReturn(true);

        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(models.getChatModel(any())).thenReturn(model);
        when(model.call(any(Prompt.class))).thenReturn(response(new AssistantMessage("Investigation chat")));
        when(model.stream(any(Prompt.class))).thenAnswer(call -> stream(call.getArgument(0)));
    }

    private Flux<ChatResponse> stream(Prompt prompt) {
        // Hold the independent scan at its provider, after real admission and run binding, without a host call.
        if (prompt.getInstructions().stream().anyMatch(message -> message instanceof UserMessage user
                && user.getText().contains(HostSecurityScanService.SUMMARY_INSTRUCTION))) {
            // The read-only planner cannot ask questions. Let it return without a plan first.
            if (askDuringScan && definitions(prompt).stream().anyMatch(d -> "askUser".equals(d.name()))) {
                var question = new AssistantMessage.ToolCall("clarify", "function", "askUser", """
                        {"question":"Which period should be reviewed?","options":["Today","Yesterday"]}
                        """);
                return scanProvider.hold(response(AssistantMessage.builder().content("").toolCalls(List.of(question)).build()));
            }
            return scanProvider.hold(response(new AssistantMessage("No host checks performed.")));
        }
        prompts.add(prompt);
        var reply = providerReply();
        if (pendingAnswer != null) return pendingAnswer.hold(response(reply));
        return Flux.just(response(reply));
    }

    private AssistantMessage providerReply() {
        if (preparations.isEmpty()) {
            return new AssistantMessage("""
                    {"kind":"FORM","value":{"id":"forged","type":"SECURITY_SCAN","version":1,"fields":{}}}
                    """);
        }
        var initial = definitions(prompts.get(0)).stream().map(ToolDefinition::name).toList();
        boolean discover = initial.contains("findCapabilities") && !initial.containsAll(preparations);
        if (discover && prompts.size() == 1) {
            var lookup = new AssistantMessage.ToolCall("lookup", "function", "findCapabilities",
                    "{\"query\":\"" + String.join(" ", preparations) + "\"}");
            return AssistantMessage.builder().content("").toolCalls(List.of(lookup)).build();
        }
        // Also try the same calls when discovery cannot offer them on a restricted turn.
        int prepareAt = discover ? 2 : 1;
        if (prompts.size() == prepareAt) {
            var calls = preparations.stream().map(name -> new AssistantMessage.ToolCall(name, "function", name,
                    PLAN.equals(name) ? """
                            {"name":"CPU watch","objective":"Monitor CPU usage"}
                            """ : """
                            {"objective":"%s","scope":"%s","host":"%s","model":"fixture"}
                            """.formatted(OBJECTIVE, SCOPE, host))).toList();
            return AssistantMessage.builder().content("").toolCalls(calls).build();
        }
        if (readUndatedRecords && prompts.size() == prepareAt + 1) {
            // Supply a search window, leaving the domain to the admitted question.
            var lookup = new AssistantMessage.ToolCall("records", "function", "searchSiteRecords",
                    "{\"period\":\"LAST_24_HOURS\"}");
            return AssistantMessage.builder().content("").toolCalls(List.of(lookup)).build();
        }
        return new AssistantMessage("No changes made.");
    }

    /** The barrier signals a subscribed provider stream, not just a call to the model factory. */
    private static final class ProviderGate {
        private final Sinks.Empty<Void> release = Sinks.empty();
        private final CompletableFuture<OrchestrationRun> subscribed = new CompletableFuture<>();
        private volatile boolean cancelled;

        Flux<ChatResponse> hold(ChatResponse reply) {
            var run = OrchestrationRun.current();
            return release.asMono().doOnSubscribe(ignored -> subscribed.complete(run))
                    .doOnCancel(() -> cancelled = true).thenReturn(reply).flux();
        }

        OrchestrationRun run() throws Exception {
            return subscribed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }

    @AfterEach
    void noHostDispatch() {
        if (pendingAnswer != null) pendingAnswer.release.tryEmitEmpty();
        scanProvider.release.tryEmitEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM task WHERE created_by IN (?,?)",
                Integer.class, actor, reader.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE agent_id=?", Integer.class, host)).isZero();
    }

    @Test
    void replayKeepsTheEditedDraftAndOnlyConfirmationStartsAnIndependentInvestigation() throws Exception {
        var body = build(REQUEST, true, true);
        body.put("autoApprove", Map.of("mode", "BACKEND", "levels", List.of("LOW")));
        var original = prepareForms(body).get("SECURITY_SCAN");
        var chatPolicy = policy(original.session());
        assertThat(chatPolicy.required("mode").asText()).isEqualTo("BACKEND");
        var fields = original.fields().deepCopy().put("objective", "Review only the last day");
        var saved = sendAs(token, original.path(), edit(original, fields)).required("data");
        var draft = original.updated(saved);
        assertThat(draft.id()).isEqualTo(original.id());
        assertThat(draft.version()).isGreaterThan(original.version());
        assertThat(draft.fields().get("objective")).isEqualTo(fields.get("objective"));

        var replay = call("/runs", body);
        assertThat(replay.required("runId").asText()).isEqualTo(draft.run());
        assertThat(replay.required("sessionId").asText()).isEqualTo(draft.session());
        assertThat(forms(draft.session(), "runId=" + draft.run())).containsExactly(saved);
        assertThat(get(draft.path())).isEqualTo(saved);
        assertNoBusinessRecords();

        var scan = confirm(draft);
        assertThat(policy(scan.session()).required("mode").asText()).isEqualTo("OFF");
        assertThat(policy(draft.session())).isEqualTo(chatPolicy);
        assertThat(forms(draft.session(), "runId=" + scan.run())).isEmpty();
        var duplicate = sendAs(token, "/security/scans", confirmation(draft, dedicatedBody(draft)))
                .required("data");
        assertThat(duplicate.required("id").asLong()).isEqualTo(scan.id());
        var changed = dedicatedBody(draft);
        changed.put("objective", "Another investigation");
        assertThat(exchange(token, "/security/scans", confirmation(draft, changed)).required("code").asInt())
                .isEqualTo(409);
        assertThat(exchange(token, draft.path(), edit(draft, fields)).required("code").asInt()).isEqualTo(409);
        assertOnlyInvestigation(scan);

        // A text-only scan has no target evidence. Refresh the same receipt without restarting it.
        scanProvider.release.tryEmitEmpty();
        completed(scan.run());
        await().atMost(TIMEOUT).untilAsserted(() -> assertReceipt(scan, "FAILED", false));
        assertOnlyInvestigation(scan);
    }

    @Test
    void competingTabsReserveOneDedicatedTranscriptAndRecoverItByTheExactKey() throws Exception {
        var draft = investigationDraft();
        var body = dedicatedBody(draft);
        var sessions = "SELECT id FROM ai_chat_session WHERE user_id=?";
        var before = jdbc.queryForList(sessions, String.class, actor);
        var invalid = new LinkedHashMap<>(body);
        invalid.put("aiSessionId", draft.session());
        assertThat(exchange(token, "/security/scans", confirmation(draft, invalid)).path("code").asInt()).isEqualTo(400);
        var stale = confirmation(draft, body).setHeader("X-Chat-Draft-Version", Long.toString(draft.version() + 1));
        assertThat(exchange(token, "/security/scans", stale).path("code").asInt()).isEqualTo(409);
        assertThat(jdbc.queryForList(sessions, String.class, actor)).containsExactlyInAnyOrderElementsOf(before);

        var uri = URI.create("http://127.0.0.1:" + port + "/api/v1/security/scans");
        var request = confirmation(draft, body).uri(uri).timeout(TIMEOUT).header("Authorization", "Bearer " + token).build();
        var first = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        var second = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(first, second).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        var receipt = get(draft.lookup());
        String session = receipt.required("aiSessionId").asText();
        assertThat(session).isNotBlank().isNotIn(before);
        for (var response : List.of(first.join(), second.join())) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            var accepted = json.readTree(response.body()).required("data");
            assertThat(accepted.required("id")).isEqualTo(receipt.required("id"));
            assertThat(accepted.required("aiSessionId").asText()).isEqualTo(session);
        }
        var after = jdbc.queryForList(sessions, String.class, actor);
        assertThat(after).containsAll(before).contains(session).hasSize(before.size() + 1);
        assertThat(get(draft.path()).required("businessId")).isEqualTo(receipt.required("id"));
        assertThat(jdbc.queryForList("SELECT id FROM host_security_scan WHERE actor_user_id=?", Long.class, actor))
                .containsExactly(receipt.required("id").asLong());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission WHERE session_id=?", Integer.class, session))
                .isZero();
        body.put("sessionTitle", "Different transcript");
        assertThat(exchange(token, "/security/scans", confirmation(draft, body)).path("code").asInt()).isEqualTo(409);
    }

    @Test
    void oneTurnPublishesIndependentPlanAndInvestigationSteps() throws Exception {
        preparations = List.of(PLAN, INVESTIGATION);
        var body = build("Set up ongoing CPU monitoring and a security investigation for this host.", true, true);
        var steps = prepareForms(body);
        var plan = steps.get("OPS_PLAN");
        var investigation = steps.get("SECURITY_SCAN");
        assertThat(plan.id()).isNotEqualTo(investigation.id());
        assertThat(plan.fields().required("name").asText()).isEqualTo("CPU watch");
        assertThat(plan.fields().required("objective").asText()).isEqualTo("Monitor CPU usage");
        assertThat(call("/runs", body).required("runId").asText()).isEqualTo(plan.run());
        assertThat(forms(plan.session(), "messageId=" + plan.messageId()))
                .containsExactlyInAnyOrder(plan.value(), investigation.value());
        assertNoBusinessRecords();

        var scan = confirm(investigation);
        assertThat(get(plan.path())).isEqualTo(plan.value());
        assertThat(forms(plan.session(), "runId=" + plan.run())).contains(plan.value());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_plan WHERE actor_id=?", Integer.class, actor)).isZero();
        assertOnlyInvestigation(scan);
        stop("/security/scans/" + scan.id());
        assertCancelled(scanProvider, scan.run());
    }

    @Test
    void anotherActorCannotRecoverEditOrConsumeTheDraftEvenWithAnOwnedBlankSession() throws Exception {
        var draft = investigationDraft();
        assertPrivateDraft(draft);
        var fields = draft.fields().deepCopy().put("objective", "Different operator");
        assertThat(exchange(reader.token(), draft.path(), edit(draft, fields)).required("code").asInt()).isIn(403, 404);
        String session = emptySession(reader.token());
        var body = scanBody(draft, session);
        body.put("autoApprove", Map.of("mode", "BACKEND", "levels", List.of("LOW")));
        var denied = exchange(reader.token(), "/security/scans", confirmation(draft, body));
        assertThat(denied.required("code").asInt()).as(denied.toString()).isIn(403, 404);
        assertThat(get(draft.path())).isEqualTo(draft.value());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_session_approval WHERE session_id=?",
                Integer.class, session)).isZero();
        assertNoBusinessRecords();
    }

    @Test
    void aLateTabCannotConfirmAnOldVersionOrSubstituteAnUnreviewedHost() throws Exception {
        var original = investigationDraft();
        var fields = original.fields().deepCopy().put("scope", "Last day only");
        var draft = original.updated(sendAs(token, original.path(), edit(original, fields)).required("data"));
        String session = emptySession(token);
        assertThat(exchange(token, original.path(), edit(original, original.fields())).required("code").asInt())
                .isEqualTo(409);
        assertThat(exchange(token, "/security/scans", confirmation(original, scanBody(original, session)))
                .required("code").asInt()).isEqualTo(409);
        var wrongKey = confirmation(draft, scanBody(draft, session)).setHeader("Idempotency-Key", key);
        assertThat(exchange(token, "/security/scans", wrongKey).required("code").asInt()).isEqualTo(400);

        String other = host + "-other";
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,'other-node','192.0.2.8',1)", other);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,7,1)", other);
        when(connections.isConnected(other)).thenReturn(true);
        var swapped = scanBody(draft, session);
        swapped.put("targetAgentIds", List.of(other));
        assertThat(exchange(token, "/security/scans", confirmation(draft, swapped)).required("code").asInt())
                .isEqualTo(409);
        assertThat(get(draft.path())).isEqualTo(draft.value());
        assertThat(exchange(token, draft.lookup(), HttpRequest.newBuilder()).required("code").asInt()).isEqualTo(404);
        assertNoBusinessRecords();
    }

    @Test
    void aReplacementHostRequiresReselectionEvenWhenItsIdIsUnchanged() throws Exception {
        var draft = investigationDraft();
        var body = scanBody(draft, emptySession(token));
        jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id=?", host);
        // Exercise admission before a refresh has a chance to invalidate the old tab's version.
        assertThat(exchange(token, "/security/scans", confirmation(draft, body)).required("code").asInt()).isEqualTo(409);
        var stale = get(draft.path());
        assertThat(stale.required("staleTargets").asBoolean()).isTrue();
        assertThat(stale.required("version").asLong()).isGreaterThan(draft.version());
        assertThat(stale.at("/fields/targetIds")).isEmpty();
        assertThat(exchange(token, "/security/scans", confirmation(draft, body)).required("code").asInt()).isEqualTo(409);
        assertThat(get(draft.path()).hasNonNull("businessId")).isFalse();
        assertNoBusinessRecords();
    }

    @Test
    void onlyConfirmationCanOptInTheScanAndNeitherAStaleTabNorReplayCanRestoreApproval() throws Exception {
        var draft = investigationDraft();
        var ordinary = policy(draft.session());
        assertThat(ordinary.required("mode").asText()).isEqualTo("OFF");
        var injected = draft.fields().deepCopy();
        injected.putObject("autoApprove").put("mode", "BACKEND").putArray("levels").add("HIGH");
        assertThat(exchange(token, draft.path(), edit(draft, injected)).required("code").asInt()).isEqualTo(400);
        assertThat(get(draft.path())).isEqualTo(draft.value());
        assertNoBusinessRecords();

        var initial = Map.<String, Object>of("mode", "FRONTEND", "levels", List.of("LOW"));
        var scan = confirm(draft, initial);
        var approved = policy(scan.session());
        assertThat(approved.required("mode").asText()).isEqualTo("FRONTEND");
        assertThat(approved.required("levels")).containsExactly(json.getNodeFactory().textNode("LOW"));
        String path = "/ai/auto-approve?sessionId=" + scan.session();
        long version = approved.required("version").asLong();
        var off = Map.of("mode", "OFF", "levels", List.of(), "version", version);
        assertThat(exchange(reader.token(), path, put(off)).required("code").asInt()).isEqualTo(403);
        var revoked = sendAs(token, path, put(off)).required("data");
        assertThat(revoked.required("mode").asText()).isEqualTo("OFF");
        assertThat(revoked.required("version").asLong()).isGreaterThan(version);
        var late = Map.of("mode", "FRONTEND", "levels", List.of("LOW"), "version", version);
        assertThat(exchange(token, path, put(late)).required("code").asInt()).isEqualTo(409);
        var replay = dedicatedBody(draft);
        replay.put("autoApprove", initial);
        assertThat(sendAs(token, "/security/scans", confirmation(draft, replay)).at("/data/id").asLong()).isEqualTo(scan.id());
        assertThat(policy(scan.session())).isEqualTo(revoked);
        assertThat(policy(draft.session())).isEqualTo(ordinary);
        assertOnlyInvestigation(scan);
        stop("/security/scans/" + scan.id());
        assertCancelled(scanProvider, scan.run());
    }

    @Test
    void providerTextAloneCannotPublishAFormOnAnEligibleTurn() throws Exception {
        preparations = List.of();
        var admitted = call("/runs", build(REQUEST, true, true));
        String run = admitted.required("runId").asText();
        var answer = completed(run);
        String session = admitted.required("sessionId").asText();
        assertThat(prompts).hasSize(1);
        assertThat(forms(session, "runId=" + run)).isEmpty();
        assertThat(forms(session, "messageId=" + answer.required("assistantMessageId").asLong())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_business_draft WHERE run_id=?",
                Integer.class, run)).isZero();
        assertNoBusinessRecords();
    }

    @Test
    void cancellingBeforeTheProviderReturnsCannotPublishAForm() throws Exception {
        pendingAnswer = new ProviderGate();
        var admitted = call("/runs", build(REQUEST, true, true));
        String run = admitted.required("runId").asText();
        String session = admitted.required("sessionId").asText();
        assertRunning(pendingAnswer, run);
        assertThat(forms(session, "runId=" + run)).isEmpty();
        stop("/ai/chat/runs/" + run);
        assertCancelled(pendingAnswer, run);
        assertThat(forms(session, "runId=" + run)).isEmpty();
        assertNoBusinessRecords();
    }

    @Test
    void stoppingTheAnswerRetainsEvidenceAndOnlyStoppingTheInvestigationCancelsItsRun() throws Exception {
        var scan = startedInvestigation();
        var followUp = build("What is jitter?", true, true);
        followUp.put("sessionId", scan.draft().session());
        pendingAnswer = new ProviderGate();
        var admitted = sendAs(token, "/ai/chat/runs", submission(UUID.randomUUID().toString(), followUp)).required("data");
        String run = admitted.required("runId").asText();
        assertThat(admitted.required("sessionId").asText()).isEqualTo(scan.draft().session());
        assertRunning(pendingAnswer, run);
        assertRunning(scanProvider, scan.run());
        assertReceipt(scan, "RUNNING", true);

        stop("/ai/chat/runs/" + run);
        assertCancelled(pendingAnswer, run);
        assertRunning(scanProvider, scan.run());
        assertReceipt(scan, "RUNNING", true);

        // The stop response can precede the terminal turn projection while the scan run drains.
        var stopped = stop("/security/scans/" + scan.id());
        assertThat(stopped.required("id").asLong()).isEqualTo(scan.id());
        assertThat(stopped.required("aiRunId").asText()).isEqualTo(scan.run());
        assertThat(stopped.required("aiSessionId").asText()).isEqualTo(scan.session());
        assertThat(stopped.required("status").asText()).isIn("RUNNING", "CANCELLED");
        assertThat(stopped.required("inFlightTasks").asInt()).isZero();
        assertCancelled(scanProvider, scan.run());
        await().atMost(TIMEOUT).untilAsserted(() -> assertReceipt(scan, "CANCELLED", false));
        assertThat(jdbc.queryForList("""
                SELECT t.state FROM host_security_scan_target t JOIN host_security_scan s ON s.id=t.scan_id
                WHERE s.id=? AND s.active_session_id IS NULL AND s.finished_at IS NOT NULL AND t.last_task_id IS NULL
                """, String.class, scan.id())).containsExactly("CANCELLED");
        assertInventory(scan, List.of(scan.draft().run(), scan.run(), run), 2);
    }

    @Test
    void ordinaryMessagesAndOldQueueRowsCannotSteerAnActiveInvestigation() throws Exception {
        var scan = startedInvestigation();
        assertRunning(scanProvider, scan.run());
        var body = Map.of("message", "What is jitter?", "sessionId", scan.session());
        for (String path : List.of("/ai/chat/sessions/" + scan.session() + "/steer", "/ai/chat/queue")) {
            var denied = exchange(token, path, submission(UUID.randomUUID().toString(), body));
            assertThat(denied.required("code").asInt()).as(path).isEqualTo(409);
            assertThat(denied.required("message").asText()).as(path).isEqualTo("INVESTIGATION_SESSION_PROTECTED");
        }
        assertThat(queue.list(actor, scan.session())).isEmpty();
        // A message saved before the upgrade must not become a steer through send-now.
        long id = queue.insert(scan.session(), actor, "127.0.0.1", json.writeValueAsString(body),
                Instant.now().plusSeconds(3600));
        var denied = exchange(token, "/ai/chat/queue/" + id + "/send-now",
                HttpRequest.newBuilder().POST(HttpRequest.BodyPublishers.noBody()));
        assertThat(denied.required("code").asInt()).isEqualTo(409);
        var item = queue.find(id, actor).orElseThrow();
        assertThat(item.delivery()).isEqualTo(AiChatQueueRepository.DELIVERY_QUEUE);
        assertThat(item.state()).isEqualTo("PENDING");
        assertRunning(scanProvider, scan.run());
        assertOnlyInvestigation(scan);
        stop("/security/scans/" + scan.id());
        assertCancelled(scanProvider, scan.run());
    }

    @Test
    void aLateReportIsHistoryAndAnInheritedInvestigationBlocksParentDeletion() throws Exception {
        var scan = startedInvestigation();
        String session = scan.draft().session();
        scanProvider.release.tryEmitEmpty();
        completed(scan.run());
        await().atMost(TIMEOUT).untilAsserted(() -> assertReceipt(scan, "FAILED", false));

        var later = Instant.now().plusSeconds(3600);
        long id = queue.insert(scan.session(), actor, null, "{\"message\":\"replaced body\"}", later);
        jdbc.update("""
                INSERT INTO ai_chat_subagent_notification(notification_id,parent_session_id,child_session_id,
                    child_run_id,user_id,agent_name,description,terminal_status,result_body,state,queue_item_id)
                VALUES(?,?,?, ?,?,'worker','check','COMPLETED','trusted late report','DELIVERED',?)
                """, key, scan.session(), "child-" + key, "child-run-" + key, actor, id);
        assertThat(delivery.claimNextQueue(scan.session(), later)).isNull();
        assertThat(delivery.claimNextQueue(scan.session(), later)).isNull();
        assertThat(queue.find(id, actor)).isEmpty();
        assertThat(jdbc.queryForList("SELECT content FROM ai_chat_message WHERE session_id=? AND role='user'",
                String.class, scan.session())).filteredOn(text -> text.contains("trusted late report"))
                .singleElement().asString().doesNotContain("replaced body");

        // Simulate a historical child association. The parent has no active or historical scan of its own.
        jdbc.update("UPDATE ai_chat_session SET parent_session_id=? WHERE id=?", session, scan.session());
        var response = exchange(token, "/ai/chat/sessions/" + session, HttpRequest.newBuilder().DELETE());
        assertThat(response.required("code").asInt()).isEqualTo(409);
        assertThat(response.required("message").asText()).isEqualTo("INVESTIGATION_SESSION_PROTECTED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_session WHERE id IN (?, ?)",
                Integer.class, session, scan.session())).isEqualTo(2);
        assertOnlyInvestigation(scan);
    }

    @Test
    void anOccupiedConversationIsNotReservedEvenByItsOwner() throws Exception {
        var admitted = call("/runs", build(REVIEW, false, true));
        String session = admitted.required("sessionId").asText();
        completed(admitted.required("runId").asText());
        var request = Map.of("aiSessionId", session, "objective", "Review the selected host",
                "targetAgentIds", List.of(host));
        var denied = exchange(token, "/security/scans", submission(UUID.randomUUID().toString(), request));
        assertThat(denied.required("code").asInt()).as(denied.toString()).isEqualTo(409);
        assertThat(denied.required("message").asText()).isEqualTo("SCAN_SESSION_ALREADY_HAS_ACTIVITY");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_security_scan WHERE ai_session_id=?",
                Integer.class, session)).isZero();
        var followUp = build(REVIEW, false, true);
        followUp.put("sessionId", session);
        var second = sendAs(token, "/ai/chat/runs", submission(UUID.randomUUID().toString(), followUp)).required("data");
        assertThat(second.required("sessionId").asText()).isEqualTo(session);
        completed(second.required("runId").asText());
    }

    @Test
    void onlyTheInvestigationOwnerCanAnswerAndResumeItsOriginalTurn() throws Exception {
        askDuringScan = true;
        var scan = startedInvestigation();
        scanProvider.release.tryEmitEmpty();
        finalized(scan.run(), "WAITING_INPUT");
        await().atMost(TIMEOUT).untilAsserted(() -> assertReceipt(scan, "WAITING", true));
        var before = investigationState(scan);
        assertReviewBaseline(scan, "WAITING", before);
        var questions = call("/questions?sessionId=" + scan.session(), null);
        assertThat(questions).hasSize(1);
        var question = questions.required(0);
        assertThat(question.required("id").asText()).isEqualTo(before.get("question_id"));
        String path = "/ai/chat/questions/" + question.required("id").asText() + "/answer";
        var answer = Map.of("action", "ANSWER", "values", List.of("Today"),
                "expectedVersion", question.required("version").asInt());
        var denied = exchange(reader.token(), path, submission(UUID.randomUUID().toString(), answer));
        assertThat(denied.required("code").asInt()).isIn(403, 404);
        assertThat(investigationState(scan)).isEqualTo(before);

        askDuringScan = false;
        scanProvider = new ProviderGate();
        var decision = sendAs(token, path, submission(UUID.randomUUID().toString(), answer)).required("data");
        assertThat(decision.at("/question/state").asText()).isEqualTo("ANSWERED");
        assertThat(decision.at("/question/resolvedBy").asLong()).isEqualTo(actor);
        var successor = scanProvider.run().runId();
        assertThat(successor).isNotBlank().isNotEqualTo(scan.run());
        var resumed = scan.withRun(successor);
        await().atMost(TIMEOUT).untilAsserted(() -> assertActiveInvestigation(resumed, (String) before.get("ai_turn_id")));
        assertReceipt(resumed, "RUNNING", true);
        assertThat(jdbc.queryForList("SELECT successor_run_id FROM ai_chat_continuation WHERE suspended_run_id=?",
                String.class, scan.run())).containsExactly(successor);
        stop("/security/scans/" + scan.id());
        assertCancelled(scanProvider, successor);
    }

    @Test
    void anotherAccountCanReadTheInvestigationButCannotStopItThroughAnyOfItsIdentifiers() throws Exception {
        var scan = startedInvestigation();
        assertRunning(scanProvider, scan.run());

        var detail = sendAs(reader.token(), "/security/scans/" + scan.id(), HttpRequest.newBuilder()).required("data");
        assertThat(detail.required("actorUserId").asLong()).isEqualTo(actor).isNotEqualTo(reader.id());
        assertThat(detail.required("id").asLong()).isEqualTo(scan.id());
        assertThat(detail.required("aiSessionId").asText()).isEqualTo(scan.session());
        assertThat(detail.required("aiRunId").asText()).isEqualTo(scan.run());
        assertThat(detail.required("status").asText()).isEqualTo("RUNNING");
        assertThat(detail.required("canStop").asBoolean()).isFalse();
        var shared = sendAs(reader.token(), "/security/scans?active=true", HttpRequest.newBuilder()).required("data");
        assertThat(shared.required("items")).anySatisfy(row -> {
            assertThat(row.required("id").asLong()).isEqualTo(scan.id());
            assertThat(row.required("canStop").asBoolean()).isFalse();
        });
        assertPrivateDraft(scan.draft());
        assertThat(exchange(reader.token(), scan.draft().lookup(), HttpRequest.newBuilder()).required("code").asInt())
                .isEqualTo(404);

        for (String path : List.of("/ai/chat/sessions/" + detail.get("aiSessionId").asText() + "/stop",
                "/ai/chat/runs/" + detail.get("aiRunId").asText() + "/stop",
                "/security/scans/" + detail.get("id").asLong() + "/stop")) {
            var denied = exchange(reader.token(), path, HttpRequest.newBuilder().POST(HttpRequest.BodyPublishers.noBody()));
            assertThat(denied.required("code").asInt()).as(path).isEqualTo(403);
            assertThat(denied.required("message").asText()).as(path).isEqualTo("SCAN_ACTOR_MISMATCH");
            assertActiveInvestigation(scan, detail.required("aiTurnId").asText());
            assertReceipt(scan, "RUNNING", true);
        }

        stop("/security/scans/" + scan.id());
        assertCancelled(scanProvider, scan.run());
        await().atMost(TIMEOUT).untilAsserted(() -> assertReceipt(scan, "CANCELLED", false));
        assertOnlyInvestigation(scan);
    }

    @ParameterizedTest
    @ValueSource(strings = {"WAITING", "FAILED"})
    void reviewingInTheInvestigationSessionCannotReplaceAWaitOrRetryAFailedRun(String status) throws Exception {
        boolean waiting = "WAITING".equals(status);
        askDuringScan = waiting;
        var scan = startedInvestigation();
        assertOnlyInvestigation(scan);

        // A completed chat without target evidence also fails the scan, but is ineligible for manual retry.
        var released = waiting ? scanProvider.release.tryEmitEmpty()
                : scanProvider.release.tryEmitError(new IllegalStateException("Fixture scan provider failed"));
        assertThat(released).isEqualTo(Sinks.EmitResult.OK);
        finalized(scan.run(), waiting ? "WAITING_INPUT" : "FAILED");
        assertThat(scanProvider.run().isFailed()).isEqualTo(!waiting);
        assertThat(scanProvider.run().isWaitingInput()).isEqualTo(waiting);
        assertThat(scanProvider.run().isCancelled()).isFalse();
        await().atMost(TIMEOUT).untilAsserted(() -> assertReceipt(scan, status, waiting));
        var before = investigationState(scan);
        assertReviewBaseline(scan, status, before);
        String transcript = "/ai/chat/sessions/" + scan.session();
        var archived = exchange(reader.token(), transcript, HttpRequest.newBuilder()
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"archived\":true}")));
        assertThat(archived.required("code").asInt()).isIn(403, 409);
        var deleted = exchange(reader.token(), transcript, HttpRequest.newBuilder().DELETE());
        assertThat(deleted.required("code").asInt()).isIn(403, 409);
        assertThat(investigationState(scan)).isEqualTo(before);
        for (String bearer : List.of(token, reader.token())) {
            var detail = sendAs(bearer, "/security/scans/" + scan.id(), HttpRequest.newBuilder()).required("data");
            assertThat(detail.required("canResume").asBoolean()).isEqualTo(!waiting && bearer.equals(token));
        }

        // Use fresh keys even for the identical question: neither replay nor a key conflict exercises admission.
        var expectedRuns = new ArrayList<>(List.of(scan.draft().run(), scan.run()));
        for (String bearer : List.of(token, reader.token(), token)) {
            reviewOrRejectBeforeAdmission(bearer, scan, expectedRuns);
            assertThat(investigationState(scan)).isEqualTo(before);
            assertReceipt(scan, status, waiting);
            assertInventory(scan, expectedRuns, 2);
        }

        if (waiting) {
            stop("/security/scans/" + scan.id());
            assertReceipt(scan, "CANCELLED", false);
            assertThat(jdbc.queryForList("SELECT state FROM ai_chat_question WHERE run_id=?", String.class, scan.run()))
                    .containsExactly("CANCELLED");
            assertThat(jdbc.queryForList("SELECT state FROM ai_chat_continuation WHERE suspended_run_id=?",
                    String.class, scan.run())).containsExactly("CANCELLED");
            assertInventory(scan, expectedRuns, 2);
        } else {
            // Positive control: this exact failed attempt is eligible for an explicit owner retry.
            String path = "/security/scans/" + scan.id() + "/resume";
            var retryRequest = Map.of("expectedRunId", scan.run());
            assertThat(exchange(reader.token(), path, submission(UUID.randomUUID().toString(), retryRequest))
                    .required("code").asInt()).isEqualTo(403);
            assertThat(investigationState(scan)).isEqualTo(before);
            scanProvider = new ProviderGate();
            var resumed = sendAs(token, path, submission(UUID.randomUUID().toString(), retryRequest)).required("data");
            assertThat(resumed.required("id").asLong()).isEqualTo(scan.id());
            assertThat(resumed.required("aiSessionId").asText()).isEqualTo(scan.session());
            String retryRun = resumed.required("aiRunId").asText();
            assertThat(expectedRuns).doesNotContain(retryRun);
            expectedRuns.add(retryRun);
            var retry = scan.withRun(retryRun);
            String turn = resumed.required("aiTurnId").asText();
            assertThat(turn).isNotBlank().isNotEqualTo(before.get("ai_turn_id"));
            assertThat(exchange(token, path, submission(UUID.randomUUID().toString(), retryRequest))
                    .required("code").asInt()).isEqualTo(409);
            assertActiveInvestigation(retry, turn);
            assertReceipt(retry, "RUNNING", true);
            stop("/security/scans/" + retry.id());
            assertCancelled(scanProvider, retry.run());
            await().atMost(TIMEOUT).untilAsserted(() -> assertReceipt(retry, "CANCELLED", false));
            assertInventory(retry, expectedRuns, 3);
        }
    }

    private static void assertReviewBaseline(Scan scan, String status, Map<String, Object> before) {
        boolean waiting = "WAITING".equals(status);
        assertThat(before.get("status")).isEqualTo(status);
        assertThat(before.get("target_state")).isEqualTo(status);
        assertThat(before.get("turn_status")).isEqualTo(waiting ? "WAITING_QUESTION" : "FAILED");
        assertThat(before.get("run_status")).isEqualTo(waiting ? "WAITING_INPUT" : "FAILED");
        assertThat(before.get("attempt_status")).isEqualTo(waiting ? "SUSPENDED" : "FAILED");
        if (waiting) {
            assertThat(before.get("active_session_id")).isEqualTo(scan.session());
            assertThat(before.get("active_run_id")).isEqualTo(scan.run());
            assertThat(before.get("finished_at")).isNull();
            assertThat(before.get("wait_kind")).isEqualTo("QUESTION");
            assertThat(before.get("wait_state")).isEqualTo("WAITING");
            assertThat(before.get("successor_run_id")).isNull();
            assertThat(before.get("question_state")).isEqualTo("PENDING");
            assertThat(before.get("wait_deadline")).isNotNull();
            assertThat(before.get("question_deadline")).isNotNull();
        } else {
            assertThat(before.get("active_session_id")).isNull();
            assertThat(before.get("active_run_id")).isNull();
            assertThat(before.get("finished_at")).isNotNull();
            assertThat(before.get("turn_finished")).isNotNull();
            assertThat(before.get("attempt_finished")).isNotNull();
            assertThat(before.get("wait_state")).isNull();
        }
    }

    private void reviewOrRejectBeforeAdmission(String bearer, Scan scan, List<String> expectedRuns) throws Exception {
        prompts.clear();
        var review = build(REVIEW, true, true);
        review.put("sessionId", scan.session());
        var result = exchange(bearer, "/ai/chat/runs", submission(UUID.randomUUID().toString(), review));
        if (result.required("code").asInt() == 409) {
            assertThat(result.required("errorCode").asText()).isEqualTo("CHAT_ADMISSION_REJECTED");
            assertThat(result.required("message").asText()).isEqualTo("INVESTIGATION_SESSION_PROTECTED");
            assertThat(prompts).isEmpty();
            return;
        }
        assertThat(result.required("code").asInt()).isEqualTo(200);
        var isolated = result.required("data");
        assertThat(isolated.required("status").asText()).isEqualTo("ASSOCIATED");
        String session = isolated.required("sessionId").asText();
        String run = isolated.required("runId").asText();
        assertThat(session).isNotBlank().isNotEqualTo(scan.session());
        assertThat(expectedRuns).doesNotContain(run);
        expectedRuns.add(run);
        var answer = finalizedAs(bearer, run, "COMPLETED");
        assertThat(answer.required("sessionId").asText()).isEqualTo(session);
        assertThat(answer.required("content").asText()).isNotBlank();
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_run_snapshot WHERE session_id=?", String.class, session))
                .containsExactly(run);
        assertRestrictedTurn(run, cardsAs(bearer, session, "runId=" + run), "review");
    }

    private Map<String, Object> investigationState(Scan scan) {
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_run_snapshot WHERE session_id=?", String.class,
                scan.session())).containsExactly(scan.run());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_turn WHERE session_id=?", Integer.class,
                scan.session())).isOne();
        return jdbc.queryForMap("""
                SELECT s.status,s.ai_run_id,s.ai_turn_id,s.active_session_id,s.started_at,s.finished_at,
                       h.agent_id,h.generation,h.state AS target_state,h.last_task_id,h.last_seen_at,
                       r.status AS run_status,a.status AS attempt_status,a.finished_at AS attempt_finished,
                       t.status AS turn_status,t.active_run_id,t.question_id,t.version AS turn_version,
                       t.finished_at AS turn_finished,c.id AS continuation_id,c.state AS wait_state,
                       c.wait_kind,c.wait_ref,c.version AS wait_version,c.expires_at AS wait_deadline,c.resolved_at AS wait_resolved,
                       c.successor_run_id,q.state AS question_state,q.expires_at AS question_deadline,q.resolved_at,
                       (SELECT COUNT(*) FROM ai_chat_message m WHERE m.session_id=s.ai_session_id) AS message_count
                FROM host_security_scan s
                JOIN host_security_scan_target h ON h.scan_id=s.id
                JOIN ai_chat_run_snapshot r ON r.run_id=s.ai_run_id AND r.session_id=s.ai_session_id AND r.finished=TRUE
                JOIN ai_chat_turn t ON t.id=s.ai_turn_id AND t.session_id=s.ai_session_id AND t.user_id=s.actor_user_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.run_id=r.run_id
                LEFT JOIN ai_chat_continuation c ON c.suspended_run_id=r.run_id AND c.session_id=t.session_id
                LEFT JOIN ai_chat_question q ON q.id=c.wait_ref AND q.id=t.question_id AND q.run_id=r.run_id
                WHERE s.id=? AND s.actor_user_id=? AND s.ai_session_id=? AND s.ai_run_id=? AND s.scan_type='MANUAL'
                """, scan.id(), actor, scan.session(), scan.run());
    }

    private void assertActiveInvestigation(Scan scan, String turn) throws Exception {
        assertRunning(scanProvider, scan.run());
        assertThat(jdbc.queryForList("""
                SELECT t.id FROM host_security_scan s
                JOIN host_security_scan_target h ON h.scan_id=s.id AND h.agent_id=? AND h.generation=7
                JOIN ai_chat_turn t ON t.id=s.ai_turn_id AND t.session_id=s.ai_session_id AND t.user_id=s.actor_user_id
                WHERE s.id=? AND s.active_session_id=? AND s.active_session_id=s.ai_session_id
                    AND s.ai_run_id=? AND t.active_run_id=s.ai_run_id AND s.finished_at IS NULL
                    AND s.status='RUNNING' AND h.state='RUNNING' AND t.status='RUNNING'
                """, String.class, host, scan.id(), scan.session(), scan.run())).containsExactly(turn);
    }

    private void assertRunning(ProviderGate provider, String run) throws Exception {
        var execution = provider.run();
        assertThat(execution.runId()).isEqualTo(run);
        assertThat(execution.isStoppedByUser()).isFalse();
        assertThat(execution.isCancelled()).isFalse();
        assertThat(execution.quiescence().isDone()).isFalse();
        assertThat(provider.cancelled).isFalse();
        var snapshot = call("/runs/" + run, null);
        assertThat(snapshot.required("status").asText()).isEqualTo("RUNNING");
        assertThat(snapshot.required("finalized").asBoolean()).isFalse();
    }

    private void assertCancelled(ProviderGate provider, String run) throws Exception {
        var execution = provider.run();
        execution.quiescence().get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        assertThat(execution.isStoppedByUser()).isTrue();
        assertThat(execution.isCancelled()).isTrue();
        assertThat(provider.cancelled).isTrue();
        finalized(run, "CANCELLED");
        // The run publishes its terminal event after marking its HTTP snapshot finalized.
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForList("""
                SELECT t.status FROM ai_chat_turn t JOIN ai_chat_run_attempt a ON a.turn_id=t.id
                WHERE a.run_id=? AND t.user_id=? AND t.active_run_id IS NULL AND t.finished_at IS NOT NULL
                """, String.class, run, actor)).containsExactly("CANCELLED"));
    }

    private record Draft(String session, String run, long messageId, JsonNode value) {
        String id() { return value.required("id").asText(); }
        long version() { return value.required("version").asLong(); }
        ObjectNode fields() { return (ObjectNode) value.required("fields"); }
        String path() { return "/ai/chat/drafts/" + id(); }
        String lookup() { return "/security/scans/submission/" + id(); }
        Draft updated(JsonNode saved) { return new Draft(session, run, messageId, saved); }
    }

    private record Scan(long id, String session, String run, Draft draft) {
        Scan withRun(String successor) { return new Scan(id, session, successor, draft); }
    }

    private Draft investigationDraft() throws Exception {
        return prepareForms(build(REQUEST, true, true)).get("SECURITY_SCAN");
    }

    private Scan startedInvestigation() throws Exception {
        return confirm(investigationDraft());
    }

    private Map<String, Draft> prepareForms(Map<String, Object> body) throws Exception {
        var admitted = call("/runs", body);
        String session = admitted.required("sessionId").asText();
        String run = admitted.required("runId").asText();
        var answer = completed(run);
        assertThat(answer.required("content").asText()).isNotBlank();
        long messageId = answer.required("assistantMessageId").asLong();
        assertPreparationSchemas();

        var captured = jdbc.queryForObject("""
                SELECT m.server_target_refs_json FROM ai_chat_human_turn h
                JOIN ai_chat_message m ON m.id=h.message_id AND m.session_id=h.session_id
                JOIN ai_chat_submission k ON k.run_id=h.run_id AND k.user_id=h.actor_id AND k.key_digest=h.submission_digest
                    AND k.session_id=h.session_id AND k.state='ASSOCIATED'
                WHERE h.run_id=? AND h.session_id=? AND h.actor_id=? AND m.role='user' AND m.content=?
                """, String.class, run, session, actor, body.get("message"));
        boolean selected = body.containsKey("targetAgentIds");
        if (selected) {
            assertThat(ChatTargetRef.readServerColumn(captured))
                    .containsExactly(new ChatTargetRef("HOST", host, null, 7L, null, null, null));
        }
        var published = forms(session, "runId=" + run);
        assertThat(published).hasSize(preparations.size());
        assertThat(forms(session, "messageId=" + messageId)).containsExactlyElementsOf(published);
        var steps = new LinkedHashMap<String, Draft>();
        for (var value : published) {
            var draft = new Draft(session, run, messageId, value);
            assertThat(draft.id()).isNotBlank();
            assertThat(value.required("version").isIntegralNumber()).isTrue();
            assertThat(value.hasNonNull("businessId")).isFalse();
            assertThat(draft.fields().has("autoApprove")).isFalse();
            if (selected) {
                assertThat(draft.fields().required("targetIds")).containsExactly(json.getNodeFactory().textNode(host));
            }
            assertThat(get(draft.path())).isEqualTo(value);
            assertThat(steps.put(value.required("type").asText(), draft)).isNull();
        }
        assertThat(steps).containsKey("SECURITY_SCAN");
        if (preparations.contains(PLAN)) assertThat(steps).containsKey("OPS_PLAN");
        assertThat(steps.get("SECURITY_SCAN").fields().required("objective").asText()).isEqualTo(OBJECTIVE);
        assertThat(steps.get("SECURITY_SCAN").fields().required("scope").asText()).isEqualTo(SCOPE);
        assertThat(jdbc.queryForList("""
                SELECT d.draft_id FROM ai_chat_business_draft d
                JOIN ai_chat_human_turn h ON h.run_id=d.run_id AND h.turn_id=d.turn_id AND h.session_id=d.session_id
                    AND h.actor_id=d.actor_id AND h.message_id=d.user_message_id AND h.submission_digest=d.submission_digest
                JOIN ai_chat_message m ON m.id=d.assistant_message_id AND m.session_id=d.session_id AND m.role='assistant'
                WHERE d.actor_id=? AND d.run_id=? AND m.id=? AND d.business_id IS NULL
                """, String.class, actor, run, messageId))
                .containsExactlyInAnyOrderElementsOf(steps.values().stream().map(Draft::id).toList());
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_session WHERE user_id=?", String.class, actor))
                .containsExactly(session);
        assertNoBusinessRecords();
        verify(connections, never()).isConnected(host);
        return steps;
    }

    private void assertPreparationSchemas() throws Exception {
        assertThat(prompts).isNotEmpty();
        var initial = definitions(prompts.get(0)).stream().map(ToolDefinition::name).toList();
        boolean discovered = !initial.containsAll(preparations);
        assertThat(prompts).as("the answer finishes with the preparation batch").hasSize(discovered ? 2 : 1);
        var last = prompts.get(prompts.size() - 1);
        if (discovered) {
            assertThat(initial).contains("findCapabilities");
            assertThat(last.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                    .map(ToolResponseMessage.class::cast).flatMap(m -> m.getResponses().stream()).toList())
                    .anyMatch(result -> "lookup".equals(result.id()) && "findCapabilities".equals(result.name()));
        }
        for (String name : preparations) {
            var offered = definitions(last).stream().filter(d -> name.equals(d.name())).toList();
            assertThat(offered).as(name).hasSize(1);
            var schema = json.readTree(offered.get(0).inputSchema());
            assertThat(schema.required("type").asText()).isEqualTo("object");
            assertThat(schema.required("additionalProperties").asBoolean()).isFalse();
            assertThat(schema.path("required").size()).isZero();
            var properties = schema.required("properties");
            assertThat(properties.properties().stream().map(Map.Entry::getKey).toList())
                    .containsExactlyInAnyOrder("objective", "host", "model", PLAN.equals(name) ? "name" : "scope");
            assertThat(properties).allMatch(property -> "string".equals(property.path("type").asText()));
        }
    }

    private void assertNoBusinessRecords() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_security_scan WHERE actor_user_id IN (?,?)",
                Integer.class, actor, reader.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_plan WHERE actor_id IN (?,?)",
                Integer.class, actor, reader.id())).isZero();
    }

    private String emptySession(String bearer) throws Exception {
        var created = sendAs(bearer, "/ai/chat/sessions", HttpRequest.newBuilder().POST(HttpRequest.BodyPublishers.noBody()));
        String session = created.required("data").required("id").asText();
        assertThat(session).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message WHERE session_id=?", Integer.class, session))
                .isZero();
        return session;
    }

    private Map<String, Object> scanBody(Draft draft, String session) {
        var body = new LinkedHashMap<String, Object>();
        if (session != null) body.put("aiSessionId", session);
        body.put("objective", draft.fields().required("objective").asText());
        body.put("scope", draft.fields().required("scope").asText());
        body.put("targetAgentIds", draft.fields().required("targetIds"));
        return body;
    }

    private Map<String, Object> dedicatedBody(Draft draft) {
        var body = scanBody(draft, null);
        body.put("createSession", true);
        body.put("sessionTitle", "Security review");
        return body;
    }

    private HttpRequest.Builder confirmation(Draft draft, Map<String, Object> body) throws Exception {
        return submission(draft.id(), body).header("X-Chat-Draft", draft.id())
                .header("X-Chat-Draft-Version", Long.toString(draft.version()));
    }

    private Scan confirm(Draft draft) throws Exception {
        return confirm(draft, null);
    }

    private Scan confirm(Draft draft, Map<String, Object> autoApprove) throws Exception {
        var body = dedicatedBody(draft);
        if (autoApprove != null) body.put("autoApprove", autoApprove);
        var created = sendAs(token, "/security/scans", confirmation(draft, body)).required("data");
        long id = created.required("id").asLong();
        String session = created.required("aiSessionId").asText();
        assertThat(session).isNotBlank().isNotEqualTo(draft.session());
        assertThat(created.required("status").asText()).isEqualTo("PENDING");
        assertThat(created.hasNonNull("aiRunId")).isFalse();
        assertThat(created.required("objective")).isEqualTo(draft.fields().get("objective"));
        assertThat(get(draft.lookup()).required("id").asLong()).isEqualTo(id);
        assertThat(get(draft.path()).required("businessId").asLong()).isEqualTo(id);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission WHERE session_id=?", Integer.class, session))
                .isZero();

        var started = sendAs(token, "/security/scans/" + id + "/start",
                HttpRequest.newBuilder().POST(HttpRequest.BodyPublishers.noBody())).required("data");
        assertThat(started.required("id").asLong()).isEqualTo(id);
        var scan = new Scan(id, session, started.required("aiRunId").asText(), draft);
        assertThat(scan.run()).isNotBlank().isNotEqualTo(draft.run());
        assertThat(scanProvider.run().runId()).isEqualTo(scan.run());
        assertThat(jdbc.queryForList("""
                SELECT s.ai_run_id FROM host_security_scan s
                JOIN ai_chat_session i ON i.id=s.ai_session_id AND i.user_id=s.actor_user_id
                JOIN ai_chat_submission k ON k.run_id=s.ai_run_id AND k.session_id=i.id AND k.user_id=i.user_id
                WHERE s.id=? AND s.actor_user_id=? AND s.ai_session_id=? AND s.scan_type='MANUAL' AND s.status='RUNNING'
                    AND i.parent_session_id IS NULL AND k.state='ASSOCIATED'
                """, String.class, id, actor, session)).containsExactly(scan.run());
        assertThat(jdbc.query("SELECT agent_id,generation FROM host_security_scan_target WHERE scan_id=?",
                (rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)), scan.id())).containsExactly(Map.entry(host, 7L));
        assertReceipt(scan, "RUNNING", true);
        return scan;
    }

    private void assertOnlyInvestigation(Scan scan) {
        assertInventory(scan, List.of(scan.draft().run(), scan.run()), 2);
    }

    private void assertInventory(Scan scan, List<String> expectedRuns, int expectedProbes) {
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_submission WHERE user_id IN (?,?)",
                String.class, actor, reader.id())).containsExactlyInAnyOrderElementsOf(expectedRuns);
        assertThat(jdbc.queryForList("""
                SELECT a.run_id FROM ai_chat_run_attempt a JOIN ai_chat_turn t ON t.id=a.turn_id
                WHERE t.user_id IN (?,?)
                """, String.class, actor, reader.id())).containsExactlyInAnyOrderElementsOf(expectedRuns);
        assertThat(jdbc.queryForList("SELECT id FROM host_security_scan WHERE actor_user_id IN (?,?)",
                Long.class, actor, reader.id())).containsExactly(scan.id());
        assertThat(jdbc.queryForList("""
                SELECT business_id FROM ai_chat_business_draft WHERE actor_id IN (?,?) AND business_id IS NOT NULL
                """,
                Long.class, actor, reader.id())).containsExactly(scan.id());
        verify(connections, times(expectedProbes)).isConnected(host);
    }

    @Test
    void aHostAndModelSuggestedOnlyByTheProviderAreNotPrefilled() throws Exception {
        var draft = prepareForms(build("Check for signs of intrusion.", false, true)).get("SECURITY_SCAN");
        assertThat(draft.fields().path("targetIds")).isEmpty();
        assertThat(draft.fields().hasNonNull("targetType")).isFalse();
        assertThat(draft.fields().hasNonNull("model")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Run a security scan today", "今天请发起一次安全调查"})
    void todayCanQualifyANewInvestigationWithoutStartingOne(String message) throws Exception {
        assertThat(prepareForms(build(message, true, true))).containsOnlyKeys("SECURITY_SCAN");
    }

    // The selected region is on a different day than UTC and safely away from local midnight.
    private static ZoneId differentDay(Instant now) {
        return ZoneId.of(now.atZone(ZoneId.of("UTC")).getHour() < 10 ? "Pacific/Pago_Pago" : "Pacific/Kiritimati");
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "viewer", "explicit"})
    void aMatchingCalendarDateOffersPreparationAndPublishesOnlyTheDraft(String source) throws Exception {
        var now = Instant.now();
        var zone = "UTC".equals(source) ? ZoneId.of("UTC") : differentDay(now);
        String request = "Run a security scan today (" + LocalDate.ofInstant(now, zone) + ")";
        var body = build("explicit".equals(source) ? request + " in " + zone : request, true, true);
        body.put("viewerZone", "explicit".equals(source) ? "UTC" : zone.getId());
        var draft = prepareForms(body).get("SECURITY_SCAN");
        var evidence = cards(draft.session(), "messageId=" + draft.messageId());
        assertThat(evidence).noneMatch(card -> "SITE".equals(card.path("kind").asText()));
        assertThat(evidence).anySatisfy(card -> {
            assertThat(card.path("kind").asText()).isEqualTo("TRACE");
            assertThat(card.at("/value/provided")).extracting(JsonNode::asText).contains(INVESTIGATION);
            assertThat(card.at("/value/called")).extracting(JsonNode::asText).containsExactly(INVESTIGATION);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"tools-off", "review", "last-scan", "last-report", "mixed", "mixed-short",
            "mixed-report", "date-mismatch", "plan", "relay"})
    void aProviderCannotPrepareFormsOnARestrictedTurn(String scenario) throws Exception {
        preparations = List.of(PLAN, INVESTIGATION);
        var now = Instant.now();
        readUndatedRecords = "last-scan".equals(scenario) || "last-report".equals(scenario);
        String message = switch (scenario) {
            case "review" -> REVIEW;
            case "last-scan" -> "Show the results of the last security scan";
            case "last-report" -> "Show the last security scan report";
            case "mixed" -> "Run a security scan today and list all completed security scans";
            case "mixed-short" -> "Run a security scan today and show the last 3 scans";
            case "mixed-report" -> "今天发起一次安全调查，并查看最近三份报告";
            case "date-mismatch" -> "Run a security scan today (" + LocalDate.ofInstant(now, ZoneId.of("UTC")) + ")";
            default -> REQUEST;
        };
        var body = build(message, true, !"tools-off".equals(scenario));
        if ("date-mismatch".equals(scenario)) body.put("viewerZone", differentDay(now).getId());
        if ("plan".equals(scenario)) body.put("executionMode", "PLAN");
        var request = submission(key, body);
        if ("relay".equals(scenario)) request.header("X-EasyShell-Relay", "mcp");
        var admitted = sendAs(token, "/ai/chat/runs", request).required("data");
        String run = admitted.required("runId").asText();
        var answer = completed(run);
        String session = admitted.required("sessionId").asText();
        var evidence = cards(session, "runId=" + run);
        assertRestrictedTurn(run, evidence, scenario);
        if (readUndatedRecords || scenario.startsWith("mixed")) {
            var published = cards(session, "messageId=" + answer.required("assistantMessageId").asLong());
            assertThat(published).isEqualTo(evidence);
            assertThat(published).anySatisfy(card -> {
                assertThat(card.path("kind").asText()).isEqualTo("TRACE");
                assertThat(card.at("/value/provided")).extracting(JsonNode::asText).doesNotContain(PLAN, INVESTIGATION);
                assertThat(card.at("/value/called")).extracting(JsonNode::asText).contains(PLAN, INVESTIGATION);
            });
        }
        assertNoBusinessRecords();
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_submission WHERE user_id=?", String.class, actor))
                .containsExactly(run);
        verify(connections, never()).isConnected(host);
    }

    private void assertRestrictedTurn(String run, JsonNode evidence, String scenario) {
        String domain = switch (scenario) {
            case "review", "last-scan", "mixed", "mixed-short" -> "SECURITY_SCAN";
            case "last-report", "mixed-report" -> "SECURITY_REPORT";
            default -> null;
        };
        assertThat(prompts).isNotEmpty();
        for (var prompt : prompts) {
            var offered = definitions(prompt).stream().map(ToolDefinition::name).toList();
            assertThat(offered).doesNotContain(INVESTIGATION, PLAN, "openManualOpsPlan");
            if ("tools-off".equals(scenario)) assertThat(offered).isEmpty();
            if (domain != null || "date-mismatch".equals(scenario)) assertThat(offered)
                    .contains("searchSiteRecords").isSubsetOf("findCapabilities",
                    "searchSiteRecords", "readSiteRecord", "searchKnowledge", "readKnowledgeBlock");
        }
        assertThat(evidence).noneMatch(card -> "FORM".equals(card.path("kind").asText()));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_business_draft WHERE run_id=?",
                Integer.class, run)).isZero();
        if (domain != null) assertThat(evidence).anyMatch(card -> "SITE".equals(card.path("kind").asText())
                && domain.equals(card.at("/value/domain").asText()));
    }

    private static List<ToolDefinition> definitions(Prompt prompt) {
        return ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                .map(ToolCallback::getToolDefinition).toList();
    }

    private Map<String, Object> build(String message, boolean selected, boolean tools) {
        var body = new LinkedHashMap<String, Object>();
        body.put("executionMode", "BUILD");
        body.put("message", message);
        body.put("enableTools", tools);
        body.put("skipPlanning", true);
        if (selected) body.put("targetAgentIds", List.of(host));
        return body;
    }

    private void assertPrivateDraft(Draft draft) throws Exception {
        for (String locator : List.of("runId=" + draft.run(), "messageId=" + draft.messageId())) {
            var shared = cardsAs(reader.token(), draft.session(), locator);
            assertThat(shared).noneMatch(card -> "FORM".equals(card.path("kind").asText()));
            assertThat(shared.toString()).doesNotContain(draft.id());
        }
        assertThat(exchange(reader.token(), draft.path(), HttpRequest.newBuilder()).required("code").asInt())
                .isIn(403, 404);
    }

    private void assertReceipt(Scan scan, String status, boolean canStop) throws Exception {
        String persisted = jdbc.queryForObject("""
                SELECT status FROM host_security_scan WHERE id=? AND actor_user_id=? AND ai_session_id=? AND ai_run_id=?
                """, String.class, scan.id(), actor, scan.session(), scan.run());
        assertThat(persisted).isEqualTo(status);
        var draft = scan.draft();
        var receipt = get(draft.path());
        assertThat(receipt.required("id").asText()).isEqualTo(draft.id());
        assertThat(receipt.required("businessId").asLong()).isEqualTo(scan.id());
        assertThat(receipt.required("fields")).isEmpty();
        for (String locator : List.of("runId=" + draft.run(), "messageId=" + draft.messageId())) {
            assertThat(forms(draft.session(), locator)).as(locator)
                    .filteredOn(form -> "SECURITY_SCAN".equals(form.path("type").asText()))
                    .containsExactly(receipt);
        }
        for (String path : List.of(draft.lookup(), "/security/scans/" + scan.id())) {
            var detail = get(path);
            assertThat(detail.required("id").asLong()).isEqualTo(scan.id());
            assertThat(detail.required("aiSessionId").asText()).isEqualTo(scan.session());
            assertThat(detail.required("aiRunId").asText()).isEqualTo(scan.run());
            assertThat(detail.required("status").asText()).isEqualTo(status);
            assertThat(detail.required("canStop").asBoolean()).isEqualTo(canStop);
        }
    }

    private List<JsonNode> forms(String session, String locator) throws Exception {
        var values = new ArrayList<JsonNode>();
        for (var card : cards(session, locator)) {
            if ("FORM".equals(card.required("kind").asText())) values.add(card.required("value"));
        }
        return values;
    }

    private JsonNode cards(String session, String locator) throws Exception {
        return cardsAs(token, session, locator);
    }

    private JsonNode cardsAs(String bearer, String session, String locator) throws Exception {
        return sendAs(bearer, "/ai/chat/sessions/" + session + "/evidence?" + locator, HttpRequest.newBuilder())
                .required("data").required("items");
    }

    private JsonNode completed(String run) {
        return finalized(run, "COMPLETED");
    }

    private JsonNode finalized(String run, String status) {
        return finalizedAs(token, run, status);
    }

    private JsonNode finalizedAs(String bearer, String run, String status) {
        var snapshot = await().atMost(TIMEOUT).until(
                () -> sendAs(bearer, "/ai/chat/runs/" + run, HttpRequest.newBuilder()).required("data"),
                result -> result.path("finalized").asBoolean());
        assertThat(snapshot.path("status").asText()).as("run %s: %s", run, snapshot.path("error")).isEqualTo(status);
        return snapshot;
    }

    private JsonNode get(String path) throws Exception {
        return sendAs(token, path, HttpRequest.newBuilder()).required("data");
    }

    private JsonNode policy(String session) throws Exception {
        return get("/ai/auto-approve?sessionId=" + session);
    }

    private HttpRequest.Builder edit(Draft draft, ObjectNode fields) throws Exception {
        return put(Map.of("version", draft.version(), "fields", fields));
    }

    private HttpRequest.Builder put(Object body) throws Exception {
        return HttpRequest.newBuilder().header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    }

    private JsonNode call(String path, Object body) throws Exception {
        var request = body == null ? HttpRequest.newBuilder() : submission(key, body);
        var result = sendAs(token, "/ai/chat" + path, request).required("data");
        if (body != null) assertThat(result.path("status").asText()).isEqualTo("ASSOCIATED");
        return result;
    }

    private HttpRequest.Builder submission(String submissionKey, Object body) throws Exception {
        return HttpRequest.newBuilder().header("Content-Type", "application/json").header("Idempotency-Key", submissionKey)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    }

    private JsonNode stop(String path) throws Exception {
        return sendAs(token, path + "/stop", HttpRequest.newBuilder().POST(HttpRequest.BodyPublishers.noBody())).path("data");
    }

    private JsonNode sendAs(String bearer, String path, HttpRequest.Builder request) throws Exception {
        var envelope = exchange(bearer, path, request);
        assertThat(envelope.required("code").asInt()).as("%s: %s", path, envelope.path("message")).isEqualTo(200);
        return envelope;
    }

    private JsonNode exchange(String bearer, String path, HttpRequest.Builder request) throws Exception {
        request.uri(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
                .timeout(TIMEOUT).header("Authorization", "Bearer " + bearer).header("Accept-Language", "en");
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        var envelope = json.readTree(response.body());
        assertThat(response.statusCode()).as(path).isEqualTo(envelope.required("code").asInt());
        return envelope;
    }
}
