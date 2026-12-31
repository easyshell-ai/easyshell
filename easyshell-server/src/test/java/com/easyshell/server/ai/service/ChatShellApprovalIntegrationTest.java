package com.easyshell.server.ai.service;

import com.easyshell.server.ai.ModelReply;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.service.AiAutoApproveService.PolicyRequest;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.support.AiLifecycleDatabase;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import java.net.InetSocketAddress;
import java.net.Proxy;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Model stub and loopback Agent; real HTTP approval, dispatch, result validation and recovery. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false",
        "ai.auto-approve.interval-ms=3600000"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ChatShellApprovalIntegrationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final String CHAT = "/api/v1/ai/chat";
    private static final String POLICY = "/api/v1/ai/auto-approve";
    private static final List<String> ALL = List.of("LOW", "MEDIUM", "HIGH");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        AiLifecycleDatabase.CHAT.configure(registry);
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
    @Autowired AiAutoApproveService policies;
    @Autowired PlatformTransactionManager transactions;
    @Autowired HostIdentityService identities;
    @Autowired AgentWebSocketHandler agentHandler;
    @Autowired JwtUtils jwt;
    @Autowired AiChatContinuationService continuations;
    @Autowired AiChatService chat;
    @Autowired com.easyshell.server.ai.channel.BoundChannelChatService channelChat;
    @Autowired com.easyshell.server.ai.channel.ChannelIdentityProperties channelIdentities;
    @Autowired ProjectKnowledgeService notebook;
    @Autowired AgenticConfigService settings;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void incidentDeletionCancelsOnlyTheConfirmedSuspendedAskAndRetainsTheIncident() throws Exception {
        var actor = createActor(UUID.randomUUID().toString().substring(0, 12));
        var token = jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L);
        var session = chat.createEmptySession(actor.getId(), null).getId();
        var firstRun = UUID.randomUUID().toString();
        var run = UUID.randomUUID().toString();
        var question = UUID.randomUUID().toString();
        var turn = "turn_" + session;
        var expiry = com.easyshell.server.common.time.StorageTime.now().plusHours(1);
        jdbc.update("""
                INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(1,1,1,1,?,'host','RECOVERED',?,'{}','{}','{}',NOW(),NOW())
                """, actor.getId(), session);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,run_id,status,trigger_kind)
                SELECT session_id,plan_id,1,id,actor_id,?,'WAITING','INCIDENT' FROM ai_ops_incident WHERE session_id=?
                """, firstRun, session);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished) VALUES(?,?,'WAITING_INPUT',1,0,'',FALSE,'[]',TRUE)
                """, run, session);
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id,question_id)
                VALUES(?,?,?,'WAITING_QUESTION',?,?)
                """, turn, session, actor.getId(), run, question);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,started_at,last_error)
                VALUES(?,?,?,1,'SUSPENDED',NOW(),'SUPERSEDED_BY_RESUME'),
                      (?,?,?,2,'SUSPENDED',NOW(),'SUPERSEDED_BY_RESUME')
                """, firstRun, turn, session, UUID.randomUUID().toString(), turn, session);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,started_at)
                VALUES(?,?,?,3,'SUSPENDED',NOW())
                """, run, turn, session);
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,requested_by,request_type,question_text,
                    schema_json,state,request_version,expires_at) VALUES(?,?,?,?,'ASK','Proceed?','{}','PENDING',1,?)
                """, question, session, run, actor.getId(), expiry);
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,
                    wait_ref,pending_tool_call_id,pending_tool_name,state,context_fingerprint,payload_json,expires_at)
                VALUES(?,?,?,?,'MAIN','QUESTION',?,'call','askUser','WAITING','auth','private',?)
                """, UUID.randomUUID().toString(), session, actor.getId(), run, question, expiry);
        var path = CHAT + "/sessions/" + session;
        for (String suffix : List.of("", "?cancelIncidentAskRunId=" + firstRun)) {
            assertThat(status(HttpRequest.newBuilder(buildRequest(token, path + suffix, null), (k, v) -> true)
                    .DELETE().build())).isEqualTo(409);
        }
        var delete = HttpRequest.newBuilder(buildRequest(token, path + "?cancelIncidentAskRunId=" + run, null),
                (k, v) -> true).DELETE().build();
        assertThat(jdbc.query(WorkspaceStatusService.RUN_FACTS, WorkspaceStatusService.RUN_MAPPER))
                .anyMatch(f -> f.runId().equals(run) && f.pendingAsk());
        jdbc.update("UPDATE ai_chat_question SET request_type='SKILL_APPROVAL' WHERE id=?", question);
        assertThat(jdbc.query(WorkspaceStatusService.RUN_FACTS, WorkspaceStatusService.RUN_MAPPER))
                .noneMatch(f -> f.runId().equals(run) && f.pendingAsk());
        assertThat(status(delete)).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id=?", String.class, question))
                .isEqualTo("PENDING");
        jdbc.update("UPDATE ai_chat_question SET request_type='ASK' WHERE id=?", question);
        jdbc.update("""
                INSERT INTO ai_ops_repair_attempt(incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,
                    generation,scope_revision,state,intent_json,before_json,created_at)
                SELECT id,?,plan_id,session_id,actor_id,'host',1,'rev','VERIFYING','{}','[]',NOW()
                FROM ai_ops_incident WHERE session_id=?
                """, UUID.randomUUID().toString(), session);
        var archive = new com.easyshell.server.ai.model.dto.AiChatSessionUpdateRequest();
        archive.setArchived(true);
        assertThatThrownBy(() -> chat.updateSession(session, archive, actor.getId(), "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("CHAT_REPAIR_PENDING"));
        assertThat(status(delete)).isEqualTo(409);
        jdbc.update("UPDATE ai_ops_repair_attempt SET state='NOT_VERIFIED' WHERE session_id=?", session);
        jdbc.update("""
                INSERT INTO ai_ops_notice(incident_id,user_id,session_id,notice_type,event_key,channel,title,body,state,created_at)
                SELECT id,actor_id,session_id,'QUESTION',?,'inapp','title','body','SENDING',NOW()
                FROM ai_ops_incident WHERE session_id=?
                """, question, session);
        assertThat(status(delete)).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id=?", String.class, question))
                .isEqualTo("PENDING");
        jdbc.update("UPDATE ai_ops_notice SET state='PENDING' WHERE session_id=?", session);
        assertThat(status(delete)).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT state FROM ai_ops_notice WHERE session_id=?", String.class, session))
                .isEqualTo("SKIPPED");
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_session WHERE id=?", String.class, session)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM ai_ops_incident WHERE session_id=?", String.class, session))
                .isEqualTo("RECOVERED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id=?", String.class, question))
                .isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_run_snapshot WHERE run_id=?", String.class, run))
                .isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_turn WHERE id=?", String.class, turn))
                .isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_ops_start WHERE session_id=?", String.class, session))
                .isEqualTo("CANCELLED");
    }

    @Test
    void policyIsPersonalAndConcurrentFirstWritesCannotBothWin() throws Exception {
        var actor = createActor(UUID.randomUUID().toString().substring(0, 12));
        var other = createActor(UUID.randomUUID().toString().substring(0, 12));
        var token = jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L);
        var session = chat.createEmptySession(actor.getId(), null).getId();
        String path = POLICY + "?sessionId=" + session;
        jdbc.update("INSERT INTO system_config(config_group,config_key,config_value) VALUES('ai',?,?)",
                "ai.auto-approve.user." + actor.getId(), "{\"mode\":\"BACKEND\",\"levels\":[\"HIGH\"]}");
        assertThat(request(token, path, null).required("mode").asText()).isEqualTo("OFF");
        assertThat(status(buildRequest(token, POLICY, null))).isEqualTo(400);
        assertThat(status(policyUpdate(token, session, Map.of("mode", "BACKEND", "levels", ALL)))).isEqualTo(400);
        var enable = Map.of("mode", "BACKEND", "levels", ALL, "version", 0);
        var first = http.sendAsync(policyUpdate(token, session, enable), HttpResponse.BodyHandlers.discarding());
        var second = http.sendAsync(policyUpdate(token, session, enable), HttpResponse.BodyHandlers.discarding());
        assertThat(List.of(first.join().statusCode(), second.join().statusCode())).containsExactlyInAnyOrder(200, 409);
        assertThat(policies.get(actor.getId(), session).version()).isOne();
        assertThat(policies.get(other.getId(), session).mode()).isEqualTo("OFF");
        policies.save(other.getId(), session, new PolicyRequest("FRONTEND", List.of("LOW"), 0L), null);
        assertThat(policies.get(actor.getId(), session).mode()).isEqualTo("BACKEND");
        assertThatThrownBy(() -> chat.deleteSession(session, other.getId()))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        assertThat(policies.get(actor.getId(), session).mode()).isEqualTo("BACKEND");
        chat.deleteSession(session, actor.getId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_session_approval WHERE session_id=?", Integer.class, session))
                .isZero();
        assertThat(status(policyUpdate(token, session, enable))).isEqualTo(409);
    }

    @Test
    void invalidAndRelayedInitialPoliciesAreRejectedBeforeCreatingAChat() throws Exception {
        var actor = createActor(UUID.randomUUID().toString().substring(0, 12));
        var token = jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L);
        for (var invalid : List.of(new PolicyRequest("BACKEND", List.of("ALL"), null),
                new PolicyRequest("FRONTEND", List.of(), null), new PolicyRequest("BACKEND", ALL, 1L))) {
            assertThat(status(buildRequest(token, CHAT + "/runs", Map.of("message", "test", "autoApprove", invalid))))
                    .isEqualTo(400);
        }
        var relayed = buildRequest(token, CHAT + "/runs",
                Map.of("message", "test", "autoApprove", new PolicyRequest("BACKEND", ALL, null)));
        assertThat(status(HttpRequest.newBuilder(relayed, (k, v) -> true).header("X-EasyShell-Relay", "mcp").build()))
                .isEqualTo(400);
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_session WHERE user_id=?", String.class, actor.getId())).isEmpty();
        assertThat(jdbc.queryForList("SELECT state FROM ai_chat_submission WHERE user_id=?", String.class, actor.getId())).isEmpty();
    }

    @Test
    void reservedChildArchivedAndReviewTranscriptsCannotAcquireOrdinaryApproval() throws Exception {
        var actor = createActor(UUID.randomUUID().toString().substring(0, 12));
        var token = jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L);
        var root = chat.createEmptySession(actor.getId(), null).getId();
        var child = "child_" + root;
        var archive = chat.createEmptySession(actor.getId(), null).getId();
        var review = chat.createEmptySession(actor.getId(), null).getId();
        jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id=?", archive);
        jdbc.update("UPDATE ai_chat_session SET review_incident_ref='ops:1' WHERE id=?", review);
        for (var id : List.of("ops_config_" + root, "ops_incident_" + root, "scan_" + root, child)) {
            jdbc.update("""
                    INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id) VALUES(?,?,?,0,?)
                    """, id, actor.getId(), "Not ordinary", id.equals(child) ? root : null);
            if (!id.equals(child)) assertThat(policies.get(actor.getId(), id).mode()).isEqualTo("OFF");
        }
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status)
                VALUES(?,1,1,?,'PENDING')
                """, "ops_config_" + root, actor.getId());
        jdbc.update("""
                INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(1,1,1,1,?,'{}','FIRING',?,'{}','{}','[]',NOW(),NOW())
                """, actor.getId(), "ops_incident_" + root);
        jdbc.update("""
                INSERT INTO ai_chat_scan_action(action_id,actor_id,submission_digest,step_key,session_id,turn_id,
                    message_id,input_digest,targets_json,investigation_session_id)
                VALUES(?,?,?,'scan',?,'turn',1,?,'[]',?)
                """, UUID.randomUUID().toString(), actor.getId(), "a".repeat(64), root, "b".repeat(64), "scan_" + root);
        for (var id : List.of("ops_config_" + root, "ops_incident_" + root, "scan_" + root, child, archive, review)) {
            assertThat(status(policyUpdate(token, id, new PolicyRequest("BACKEND", ALL, 0L)))).as(id).isEqualTo(409);
        }
        assertThat(jdbc.queryForList("SELECT session_id FROM ai_session_approval WHERE actor_id=?", String.class, actor.getId()))
                .isEmpty();
        for (var prefix : List.of("ops_config_", "ops_incident_", "scan_")) {
            var ordinary = prefix + UUID.randomUUID();
            jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,?,?,0)",
                    ordinary, actor.getId(), "Ordinary");
            assertThat(status(policyUpdate(token, ordinary, new PolicyRequest("BACKEND", ALL, 0L)))).isEqualTo(200);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"BACKEND", "FRONTEND", "SHARED", "SCAN_RECOVERY"})
    void onlyTheCurrentScopedPolicyCanDispatchTheWaitingInvocation(String scenario) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        var actor = createActor(suffix);
        String agent = "ag-auto-" + suffix;
        createAgent(agent);
        var token = jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L);
        var model = mock(ChatModel.class);
        var initial = new AtomicBoolean(true);
        String args = json.writeValueAsString(Map.of("scriptContent", "printf '%s' fixture-" + suffix, "agentIds", List.of(agent)));
        var done = new ChatResponse(List.of(new Generation(new AssistantMessage("Decision checked"))));
        when(model.call(any(Prompt.class))).thenReturn(done);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            // An investigation starts with a read-only planner. Only the actual execution turn can request a script.
            if (prompt.getOptions() instanceof ToolCallingChatOptions options && options.getToolCallbacks().stream()
                    .anyMatch(callback -> "executeScript".equals(callback.getToolDefinition().name()))) {
                return Flux.just(initial.getAndSet(false) ? response("fixture-call", "executeScript", args) : done);
            }
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("{}")))));
        });
        resolveModel(model);
        var frames = new LinkedBlockingQueue<JsonNode>();
        WebSocket socket = connectAgent(agent, frames);
        try {
            await().atMost(TIMEOUT).until(() -> agentHandler.isAgentConnected(agent));
            String session;
            String other = chat.createEmptySession(actor.getId(), null).getId();
            policies.save(actor.getId(), other, new PolicyRequest("BACKEND", ALL, 0L), null);
            boolean scan = "SCAN_RECOVERY".equals(scenario);
            boolean shared = "SHARED".equals(scenario);
            HttpRequest submission = null;
            if (scan) {
                session = chat.createEmptySession(actor.getId(), null).getId();
                var created = request(token, "/api/v1/security/scans", Map.of("aiSessionId", session,
                        "objective", "Check the host", "targetAgentIds", List.of(agent)));
                request(token, "/api/v1/security/scans/" + created.required("id").asLong() + "/start", Map.of());
            } else if (shared) {
                var creator = createActor(UUID.randomUUID().toString().substring(0, 12));
                session = chat.createEmptySession(creator.getId(), null).getId();
                policies.save(creator.getId(), session, new PolicyRequest("BACKEND", ALL, 0L), null);
                request(token, CHAT + "/runs", Map.of("sessionId", session, "message", "Run the read-only Shell script.",
                        "targetAgentIds", List.of(agent), "enableTools", true, "skipPlanning", true));
            } else {
                submission = buildRequest(token, CHAT + "/runs", Map.of(
                        "message", "Run the read-only Shell script.", "targetAgentIds", List.of(agent),
                        "enableTools", true, "skipPlanning", true, "autoApprove", Map.of("mode", scenario, "levels", ALL)));
                var started = http.send(submission, HttpResponse.BodyHandlers.ofString());
                assertThat(started.statusCode()).as(started.body()).isEqualTo(200);
                session = json.readTree(started.body()).required("data").required("sessionId").asText();
            }
            var policy = request(token, POLICY + "?sessionId=" + session, null);
            assertThat(policy.required("mode").asText()).isEqualTo(scan || shared ? "OFF" : scenario);
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForList("""
                    SELECT approval_task_id FROM ai_chat_shell_invocation WHERE session_id=? AND approval_task_id IS NOT NULL
                    """, String.class, session)).hasSize(1));
            String task = jdbc.queryForObject("SELECT approval_task_id FROM ai_chat_shell_invocation WHERE session_id=?",
                    String.class, session);
            if (!"BACKEND".equals(scenario)) {
                await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForList("""
                        SELECT approval_task_id FROM ai_chat_turn WHERE session_id=? AND status='WAITING_APPROVAL'
                        """, String.class, session)).containsExactly(task));
                policies.approvePending();
                assertThat(countJobs(agent)).isZero();
                assertThat(status(HttpRequest.newBuilder(buildRequest(token, CHAT + "/approve/" + task, null), (k, v) -> true)
                        .POST(HttpRequest.BodyPublishers.noBody()).build())).isEqualTo(409);
                assertThat(status(buildRequest(token, CHAT + "/runs", Map.of("sessionId", session, "message", "again",
                        "autoApprove", Map.of("mode", "BACKEND", "levels", ALL))))).isEqualTo(400);
                long version = policy.required("version").asLong();
                if (scan) {
                    recoverInvestigation(actor.getId(), token, session, other, task, version);
                } else if (shared) {
                    revokeDuringDecision(actor.getId(), session, task);
                } else {
                    approveFromPage(actor.getId(), token, session, other, task, version, submission);
                }
            }
            var frame = frames.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(frame).isNotNull();
            assertThat(frame.required("taskId").asText()).isEqualTo(approvals.summary(task).dispatchedTaskId());
            policies.approvePending();
            assertThat(countJobs(agent)).isOne();
            assertThat(countTasks(actor.getId())).isEqualTo(2);
            assertThat(jdbc.queryForList("""
                    SELECT decision FROM ai_chat_input WHERE input_kind='APPROVAL_AUTO' AND source_ref=?
                        AND session_id=? AND requested_by IS NULL AND execution_user_id=?
                    """, String.class, task, session, actor.getId())).containsExactly("AUTO_" + (scan || shared ? "BACKEND" : scenario));
            assertThat(jdbc.queryForList("""
                    SELECT detail FROM audit_log WHERE action='DISPATCH_CONFIRMATION_AUTO_APPROVE'
                    AND resource_id=? AND user_id=? AND result='success'
                    """, String.class, task, actor.getId())).singleElement().asString()
                    .contains("mode=" + (scan || shared ? "BACKEND" : scenario), "session=" + session, "version=");
            await().atMost(TIMEOUT).untilAsserted(() -> {
                assertThat(continuations.findByWaitRef(task).state()).isEqualTo("RESUMED");
                assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_turn WHERE session_id=?", String.class, session))
                        .isEqualTo("COMPLETED");
            });
        } finally {
            socket.abort();
        }
    }

    private void revokeDuringDecision(long actor, String session, String task) throws Exception {
        var grant = policies.save(actor, session, new PolicyRequest("BACKEND", ALL, 0L), null);
        var observed = new CompletableFuture<AiAutoApproveService.Policy>();
        var decision = new TransactionTemplate(transactions).execute(tx -> {
            policies.save(actor, session, new PolicyRequest("OFF", List.of(), grant.version()), null);
            // A concurrent reader can still see the committed grant. Its dispatch has to wait for this revocation.
            var result = CompletableFuture.supplyAsync(() -> {
                var stale = policies.get(actor, session);
                observed.complete(stale);
                return approvals.confirmAutomatically(task, actor, session, stale.version());
            });
            assertThat(observed.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join()).isEqualTo(grant);
            return result;
        });
        assertThatThrownBy(() -> decision.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class)
                .hasRootCauseMessage("AUTO_APPROVE_POLICY_CHANGED");
        assertThat(approvals.summary(task).confirmable()).isTrue();
        var off = policies.get(actor, session);
        assertThat(off.mode()).isEqualTo("OFF");
        policies.save(actor, session, new PolicyRequest("BACKEND", ALL, off.version()), null);
        policies.onContinuationWaiting(new ChatContinuationWaitingEvent(session, actor, "RISK_CONFIRMATION", task));
    }

    private void recoverInvestigation(long actor, String token, String session, String other, String task,
                                      long version) throws Exception {
        assertThat(status(policyUpdate(token, session, new PolicyRequest("BACKEND", ALL, version)))).isEqualTo(200);
        assertThat(status(decision(token, session, task, version + 1))).isEqualTo(409);
        policies.onContinuationWaiting(new ChatContinuationWaitingEvent(other, actor, "RISK_CONFIRMATION", task));
        assertThat(approvals.summary(task).confirmable()).isTrue();
        // Neither a stale backend candidate nor the right session with the wrong investigation may dispatch.
        var revoked = policies.save(actor, session, new PolicyRequest("OFF", List.of(), version + 1), null);
        var current = policies.save(actor, session, new PolicyRequest("BACKEND", ALL, revoked.version()), null);
        assertThatThrownBy(() -> approvals.confirmAutomatically(task, actor, session, version + 1))
                .isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_session_approval SET scan_id=NULL WHERE session_id=?", session);
        policies.approvePending();
        assertThat(approvals.summary(task).confirmable()).isTrue();
        jdbc.update("""
                UPDATE ai_session_approval SET scan_id=(SELECT id FROM host_security_scan WHERE ai_session_id=?)
                WHERE session_id=? AND version=?
                """, session, session, current.version());
        policies.approvePending();
    }

    private void approveFromPage(long actor, String token, String session, String other, String task, long version,
                                 HttpRequest submission) throws Exception {
        var peer = createActor(UUID.randomUUID().toString().substring(0, 12));
        var peerToken = jwt.generateAccessToken(peer.getId(), peer.getUsername(), 0L);
        policies.save(peer.getId(), session, new PolicyRequest("FRONTEND", ALL, 0L), null);
        assertThat(status(decision(peerToken, session, task, version))).isEqualTo(403);
        assertThat(status(decision(token, other, task, version))).isEqualTo(409);
        assertThat(status(policyUpdate(token, session, new PolicyRequest("OFF", List.of(), version)))).isEqualTo(200);
        assertThat(status(submission)).isEqualTo(200);
        assertThat(request(token, POLICY + "?sessionId=" + session, null).required("mode").asText()).isEqualTo("OFF");
        assertThat(status(decision(token, session, task, version))).isEqualTo(409);
        assertThat(status(policyUpdate(token, session, new PolicyRequest("FRONTEND", ALL, version)))).isEqualTo(409);
        var low = policies.save(actor, session, new PolicyRequest("FRONTEND", List.of("LOW"), version + 1), null);
        assertThat(status(decision(token, session, task, low.version()))).isEqualTo(409);
        var current = policies.save(actor, session, new PolicyRequest("FRONTEND", ALL, low.version()), null);
        assertThat(status(decision(token, session, task, version))).isEqualTo(409);
        var approve = decision(token, session, task, current.version());
        jdbc.update("UPDATE task SET created_by=? WHERE id=?", peer.getId(), task);
        assertThatThrownBy(() -> approvals.confirmFromPage(task, actor, session, current.version()))
                .isInstanceOf(BusinessException.class).hasMessage("Pending task changed");
        jdbc.update("UPDATE task SET created_by=? WHERE id=?", actor, task);
        jdbc.update("UPDATE ai_chat_turn SET approval_task_id='different' WHERE session_id=?", session);
        assertThat(status(approve)).isEqualTo(409);
        jdbc.update("UPDATE ai_chat_turn SET approval_task_id=? WHERE session_id=?", task, session);
        assertThat(approvals.summary(task).confirmable()).isTrue();
        assertThat(status(approve)).isEqualTo(200);
        assertThat(status(approve)).isEqualTo(409);
    }

    private HttpRequest decision(String token, String session, String task, long version) throws Exception {
        return buildRequest(token, POLICY + "/confirm", Map.of("sessionId", session, "taskId", task, "version", version));
    }

    private HttpRequest policyUpdate(String token, String session, Object value) throws Exception {
        return HttpRequest.newBuilder(buildRequest(token, POLICY + "?sessionId=" + session, null), (k, v) -> true)
                .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(value)))
                .build();
    }

    private int status(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sharedChatDoesNotPrefetchNotebookPinsOrRawSources(boolean tools) {
        var actor = createActor(UUID.randomUUID().toString().substring(0, 12));
        String session = chat.createEmptySession(actor.getId(), null).getId();
        var note = notebook.createForSession(session, actor.getId(), "NOTE", "PRIVATE_TITLE", "PRIVATE_BODY",
                null, List.of());
        notebook.pin(session, note.id(), actor.getId());
        notebook.addSource(session, new ProjectKnowledgeService.SourceRequest("NOTE", "PRIVATE_SOURCE",
                null, "PRIVATE_DATA"), actor.getId());
        var model = mock(ChatModel.class);
        var prompt = new AtomicReference<Prompt>();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            prompt.set(invocation.getArgument(0));
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("Hello")))));
        });
        resolveModel(model);
        var request = new AiChatRequest();
        request.setSessionId(session);
        request.setMessage("Say hello");
        request.setInteractiveChat(true);
        request.setEnableTools(tools);
        request.setSkipPlanning(true);
        chat.chat(request, actor.getId(), "127.0.0.1");
        assertThat(prompt.get().getInstructions()).extracting(message -> message.getText())
                .contains("Say hello").allSatisfy(text -> assertThat(text).doesNotContain("PRIVATE_"));
    }

    @Test
    void channelAndDirectSubmissionsKeepTheirActualOriginsAndOnlyOrdinaryChatPublishesHistory() {
        var actor = createActor(UUID.randomUUID().toString().substring(0, 12));
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(call ->
                Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("done"))))));
        resolveModel(model);
        var request = new AiChatRequest();
        request.setMessage("  same text  ");
        request.setEnableTools(false);
        var binding = new com.easyshell.server.ai.channel.ChannelIdentityProperties.Binding();
        binding.setChannel("discord");
        binding.setExternalId("111:222");
        binding.setUserId(actor.getId());
        var previous = channelIdentities.getBindings();
        boolean enabled = channelIdentities.isEnabled();
        try {
            channelIdentities.setBindings(List.of(binding));
            channelIdentities.setEnabled(true);
            assertThat(channelChat.reply("discord", "111:222", request.getMessage(), () -> true).authorizedText())
                    .isEqualTo("done");
        } finally {
            channelIdentities.setEnabled(enabled);
            channelIdentities.setBindings(previous);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_session WHERE user_id=?", Integer.class,
                actor.getId())).isZero();
        assertThat(jdbc.queryForList("SELECT detail FROM audit_log WHERE user_id=? AND action='AI_CHANNEL_CHAT'",
                String.class, actor.getId())).containsExactly("discord", "discord");
        var direct = chat.chat(request, actor.getId(), "discord").getSessionId();
        assertThat(jdbc.queryForList("""
                SELECT i.input_kind FROM ai_chat_input i JOIN ai_chat_message m ON i.message_id=m.id AND i.session_id=m.session_id
                    JOIN ai_chat_run_attempt a ON i.run_id=a.run_id AND i.session_id=a.session_id
                    JOIN ai_chat_turn t ON a.turn_id=t.id AND t.user_id=i.execution_user_id
                WHERE i.requested_by=? AND i.execution_user_id=? AND m.role='user' AND m.content=?
                    AND i.session_id=? AND i.source_ref IS NULL ORDER BY i.id
                """, String.class, actor.getId(), actor.getId(), request.getMessage(), direct))
                .containsExactly("CHAT");
        assertThat(jdbc.queryForList("SELECT session_id FROM ai_chat_input WHERE execution_user_id=?", String.class,
                actor.getId())).containsExactly(direct);
    }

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

            assertThatThrownBy(() -> chat.deleteSession(sessionId, actor.getId()))
                    .isInstanceOf(AiChatContinuationService.WaitConflict.class);
            assertThat(continuations.findByWaitRef(approvalId).state()).isEqualTo("WAITING");
            HttpRequest decision = buildRequest(bearer, CHAT + "/approve/" + approvalId, Map.of("decision", "ONCE"));
            assertThat(pending.required("canConfirm").asBoolean()).isTrue();
            assertThat(jdbc.update("UPDATE task SET risk_level='LOW' WHERE id=?", approvalId)).isOne();
            try {
                var changed = request(bearer, session + "/approvals", null).required(0);
                assertThat(changed.required("canConfirm").asBoolean()).isFalse();
                assertThat(request(bearer, session + "/approval-history", null)).isEmpty();
                assertThatThrownBy(() -> approvals.confirm(approvalId, actor.getId()))
                        .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(449));
                assertThat(countJobs(agentId)).isZero();
                assertThat(continuations.findByWaitRef(approvalId).state()).isEqualTo("WAITING");
            } finally {
                jdbc.update("UPDATE task SET risk_level=? WHERE id=?", pending.required("riskLevel").asText(), approvalId);
            }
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
            assertThat(jdbc.queryForList("""
                    SELECT i.decision FROM ai_chat_input i
                    JOIN ai_chat_continuation w ON w.id=i.continuation_id AND w.wait_ref=i.source_ref
                        AND w.suspended_run_id=i.run_id AND w.session_id=i.session_id AND w.user_id=i.execution_user_id
                    WHERE i.source_ref=? AND i.session_id=? AND i.run_id=? AND w.successor_run_id=?
                        AND i.input_kind='APPROVAL' AND i.requested_by=? AND i.requested_by=i.execution_user_id
                    """, String.class, approvalId, sessionId, originRunId, successor, actor.getId()))
                    .containsExactly("ONCE");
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
    @ValueSource(booleans = {false, true})
    void approvalKeepsAnEarlierCompletedReadInTheVeryNextRequest(boolean scoped) throws Exception {
        setTracePersistence(false);
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String host = "ag-continuity-" + suffix;
        String marker = "observed-" + suffix;
        var owner = createActor(suffix);
        createAgent(host);
        String bearer = jwt.generateAccessToken(owner.getId(), owner.getUsername(), 0L);
        var prompts = new LinkedBlockingQueue<Prompt>();
        var replies = new LinkedBlockingQueue<ChatResponse>();
        var model = mock(ChatModel.class);
        when(model.getDefaultOptions()).thenReturn(scoped
                ? OpenAiChatOptions.builder().model("gpt-4o").replayReasoningContent(false).build()
                : OpenAiChatOptions.builder().baseUrl("https://api.deepseek.com/v1").model("deepseek-v4-pro").build());
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            prompts.add(call.getArgument(0));
            return Flux.just(replies.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        });
        resolveModel(model);
        var frames = new LinkedBlockingQueue<JsonNode>();
        WebSocket socket = connectAgent(host, frames);
        try {
            await().atMost(TIMEOUT).until(() -> agentHandler.isAgentConnected(host));
            var input = new java.util.HashMap<String, Object>(Map.of("message", "Compare disk observations.",
                    "enableTools", true, "skipPlanning", true));
            if (scoped) input.put("targetAgentIds", List.of(host));
            var first = request(bearer, CHAT + "/runs", input);
            String session = first.required("sessionId").asText();
            assertThat(prompts.poll(15, TimeUnit.SECONDS)).isNotNull();
            replies.add(response("first", "executeScript", json.writeValueAsString(Map.of(
                    "scriptContent", "df -h /", "description", "Disk usage", "agentIds", List.of(host)))));
            var read = frames.poll(15, TimeUnit.SECONDS);
            assertThat(read).isNotNull();
            String task = read.required("taskId").asText();
            assertThat(prompts.poll(15, TimeUnit.SECONDS).getInstructions().toString()).contains(task);
            replies.add(response("read", "getTaskDetail", json.writeValueAsString(Map.of("taskId", task))));
            socket.sendText(json.writeValueAsString(Map.of("type", "result", "jobId", read.required("jobId").asText(),
                    "status", 2, "exitCode", 0, "output", marker + " password=fixture-private")), true).join();
            assertThat(prompts.poll(15, TimeUnit.SECONDS).getInstructions().toString()).contains(marker);
            replies.add(response("pending", "executeScript", json.writeValueAsString(Map.of(
                    "scriptContent", "printf '%s' next-" + suffix, "description", "Second check", "agentIds", List.of(host)))));
            String approval = await().atMost(TIMEOUT).until(() -> jdbc.queryForList(
                    "SELECT wait_ref FROM ai_chat_continuation WHERE session_id=? AND state='WAITING'", String.class, session),
                    ids -> ids.size() == 1).get(0);
            assertThat(continuations.findByWaitRef(approval).payloadJson()).contains(task).doesNotContain(marker, "fixture-private");
            request(bearer, CHAT + "/approve/" + approval, Map.of("decision", "ONCE"));
            var second = frames.poll(15, TimeUnit.SECONDS);
            assertThat(second).isNotNull();
            socket.sendText(json.writeValueAsString(Map.of("type", "result", "jobId", second.required("jobId").asText(),
                    "status", 2, "exitCode", 0, "output", "ok")), true).join();
            var resumed = prompts.poll(15, TimeUnit.SECONDS);
            replies.add(new ChatResponse(List.of(new Generation(new AssistantMessage("Checked")))));
            assertThat(ChatModelFactory.replaysOpenAiToolReasoning(resumed.getOptions())).isEqualTo(!scoped);
            var body = captureChatCompletion(resumed).required("messages").toString();
            assertThat(body).contains(marker, task, "pending", "DISPATCHED", second.required("taskId").asText())
                    .doesNotContain("fixture-private");
            assertThat(countJobs(host)).isEqualTo(2);
            await().atMost(TIMEOUT).untilAsserted(() -> assertThat(jdbc.queryForObject(
                    "SELECT status FROM ai_chat_turn WHERE session_id=?", String.class, session)).isEqualTo("COMPLETED"));
        } finally {
            replies.offer(new ChatResponse(List.of(new Generation(new AssistantMessage("Done")))));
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
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder()
                .baseUrl("https://api.deepseek.com/v1").model("deepseek-v4-pro").build());
        var resumed = new LinkedBlockingQueue<Prompt>();
        String pausedArgs = json.writeValueAsString(Map.of("scriptContent", "printf '%s' paused-" + suffix,
                "agentIds", List.of(agentId)));
        String laterArgs = json.writeValueAsString(Map.of("scriptContent", "echo later-" + suffix,
                "agentIds", List.of(agentId)));
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
            if (last instanceof ToolResponseMessage || prompt.getInstructions().stream()
                    .anyMatch(message -> message instanceof UserMessage && message.getText().contains("provider-paused"))) {
                resumed.add(prompt);
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("Decision checked")))));
            }
            var calls = List.of(new AssistantMessage.ToolCall("provider-paused", "function", "executeScript", pausedArgs),
                    new AssistantMessage.ToolCall("provider-later", "function", "executeScript", laterArgs));
            return Flux.just(ModelReply.completed(AssistantMessage.builder()
                    .content("REVOKED_SOURCE_IN_TEXT")
                    .reasoning(ReasoningPart.of("REVOKED_SOURCE_IN_REASONING"))
                    .toolCalls(calls).build()));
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
        var repeatedDecision = http.send(buildRequest(bearer, CHAT + "/approve/" + approvalId, Map.of("decision", "ONCE")),
                HttpResponse.BodyHandlers.discarding());
        assertThat(repeatedDecision.statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForList("""
                SELECT input_kind FROM ai_chat_input WHERE session_id=? AND run_id=? AND source_ref=? AND decision=?
                    AND ((input_kind='APPROVAL_EXPIRY' AND requested_by IS NULL)
                      OR (input_kind='APPROVAL' AND requested_by=execution_user_id))
                """, String.class, sessionId, originRunId, approvalId, outcome))
                .containsExactly("EXPIRED".equals(outcome) ? "APPROVAL_EXPIRY" : "APPROVAL");

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(
                jdbc.queryForObject("SELECT status FROM ai_chat_turn WHERE session_id=?",
                        String.class, sessionId)).isEqualTo("COMPLETED"));
        assertThat(resumed).hasSize(1);
        Prompt prompt = resumed.remove();
        assertThat(ChatModelFactory.replaysOpenAiToolReasoning(prompt.getOptions())).isTrue();
        JsonNode body = captureChatCompletion(prompt);
        assertThat(body.path("model").asText()).isEqualTo("deepseek-v4-pro");
        assertThat(body.required("tools")).isNotEmpty();
        assertThat(body.toString()).doesNotContain("REVOKED_SOURCE_", "paused-" + suffix, "later-" + suffix,
                "synthetic-key", bearer);
        JsonNode messages = body.required("messages");
        // A fresh thinking-mode request carries outcomes as reference data, never partial reasoning.
        assertThat(messages).extracting(message -> message.path("role").asText())
                .contains("user").doesNotContain("assistant", "tool");
        assertThat(messages.findValues("tool_calls")).isEmpty();
        assertThat(messages.findValues("reasoning_content")).isEmpty();
        assertThat(messages.findValuesAsText("content").toString())
                .contains("Run the two read-only Shell scripts.", "provider-paused", "provider-later",
                        "executeScript", outcome, "NOT_EXECUTED");
        assertThat(continuations.findByWaitRef(approvalId).state()).isEqualTo("RESUMED");
        JsonNode invocation = invocationForApproval(bearer, session, approvalId);
        assertThat(invocation.path("executionStatus").asText()).isEqualTo(outcome);
        assertThat(invocation.path("dispatchedTaskId").asText()).isEmpty();
        assertThat(request(bearer, session + "/trace", null).size()).isZero();
        assertThat(countTasks(actor.getId())).isEqualTo(1);
        assertThat(countJobs(agentId)).isZero();
    }

    private JsonNode captureChatCompletion(Prompt prompt) throws Exception {
        var requests = new LinkedBlockingQueue<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(json.readTree(exchange.getRequestBody()));
                byte[] reply = """
                        data: {"id":"fixture","object":"chat.completion.chunk","created":1,"model":"fixture",\
                        "choices":[{"index":0,"delta":{"role":"assistant","content":"done"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        try {
            // Spring AI binds the transport at model construction; serialize the captured prompt unchanged.
            var loopback = OpenAiChatModel.builder().options(OpenAiChatOptions.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .apiKey("synthetic-key").proxy(Proxy.NO_PROXY).model("fixture")
                    .maxRetries(0).timeout(Duration.ofSeconds(5)).build()).build();
            loopback.stream(prompt).blockLast(TIMEOUT);
            assertThat(requests).hasSize(1);
            return requests.remove();
        } finally {
            server.stop(0);
        }
    }

    private void configureModel(String agentId, String script, CompletableFuture<String> receipt,
                                AtomicReference<String> modelRead) throws Exception {
        ChatModel model = mock(ChatModel.class);
        String args = json.writeValueAsString(Map.of("scriptContent", script, "agentIds", List.of(agentId)));
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
            var provided = ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                    .map(callback -> callback.getToolDefinition().name()).toList();
            if (!(last instanceof ToolResponseMessage tool)) {
                assertThat(provided).contains("manageTools", "executeScript").doesNotContain("getTaskOutput");
                return Flux.just(response("bind-output", "manageTools",
                        "{\"operation\":\"bind\",\"ids\":[\"getTaskOutput\"]}"));
            }
            var result = tool.getResponses().get(0);
            if ("bind-output".equals(result.id())) {
                assertThat(json.readTree(result.responseData()).required("status").asText()).isEqualTo("NEXT_STEP");
                assertThat(provided).contains("executeScript", "getTaskOutput");
                return Flux.just(response("call-dispatch", "executeScript", args));
            }
            if ("call-dispatch".equals(result.id())) {
                assertThat(provided).contains("getTaskOutput");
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
        return ModelReply.completed(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, args))).build());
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
            if (path.endsWith("/runs") || path.endsWith("/scans")) builder.header("Idempotency-Key", UUID.randomUUID().toString());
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
