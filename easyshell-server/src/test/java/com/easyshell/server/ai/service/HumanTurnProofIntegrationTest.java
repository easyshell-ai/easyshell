package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.AiMessageContextRequests.Boundary;
import com.easyshell.server.ai.context.AiMessageContextRequests.ForkRequest;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.ChatTargetRef;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.ContinuationResume;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.ops.OpsStartOrigin;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgentResolution;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceQualification;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Keep the real keyed submission, run, turn, writer and context live at the primary engine boundary. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.jpa.hibernate.ddl-auto=none")
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HumanTurnProofIntegrationTest {
    private static final String IP = "127.0.0.1";
    private static final String CONNECTOR_ID = "0123456789abcdef0123456789abcdef";
    private static final String CONNECTOR = CONNECTOR_ID + ":3";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl();
        registry.add("spring.datasource.url", () -> url);
    }

    @MockitoBean StringRedisTemplate redis;
    @MockitoBean ChatModelFactory models;
    @MockitoBean SessionTitleService titles;
    @MockitoBean ResourceAgentService resources;
    @MockitoBean OrchestratorEngine engine;
    @Autowired HumanTurnProof proofs;
    @Autowired AiMessageContextService contexts;
    @Autowired AiChatSubmissionService submissions;
    @Autowired AiChatService chat;
    @Autowired UserRepository users;
    @Autowired AiChatSessionRepository sessions;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    private final String key = UUID.randomUUID().toString();
    private String session = "chat_" + UUID.randomUUID();
    private final String host = UUID.randomUUID().toString();
    private final AiChatRequest input = new AiChatRequest();
    private final CompletableFuture<OrchestratorRequest> received = new CompletableFuture<>();
    private final Sinks.Empty<Void> release = Sinks.empty();
    private long actor;

    @BeforeEach
    void prepare() {
        actor = newUser();
        input.setSessionId(session);
        input.setMessage("Find the rotation runbook");
        input.setInteractiveChat(true);
        input.setEnableTools(true);
        when(models.getContextWindowSize(any())).thenReturn(8192);
        when(engine.process(any(OrchestratorRequest.class), any(OrchestrationRun.class))).thenAnswer(call -> {
            OrchestratorRequest primary = call.getArgument(0);
            if (primary.getRun() != call.getArgument(1)) {
                received.completeExceptionally(new AssertionError("Engine received a different run"));
            } else {
                received.complete(primary);
            }
            return release.asMono().thenMany(Flux.<AgentEvent>empty());
        });
    }

    private long newUser() {
        var user = new User();
        user.setUsername("human_" + UUID.randomUUID().toString().substring(0, 12));
        user.setPassword("{noop}unused");
        user.setRole("USER");
        user.setStatus(1);
        return users.saveAndFlush(user).getId();
    }

    private void root(boolean bound) {
        var row = new AiChatSession();
        row.setId(session);
        row.setTitle("Turn proof");
        row.setUserId(actor);
        if (bound) {
            String resource = "resource_" + UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,
                        template_key,created_at) VALUES(?,'HOST',?,7,'Host','operations',NOW(6))
                    """, resource, host);
            row.setResourceAgentId(resource);
            var scope = new ResourceScope(resource, ResourceType.HOST, host, 7, actor, IP,
                    List.of(new ResourceScope.HostTarget(host, 7)));
            var qualified = new ResourceQualification(true, ResourceQualification.ResourceState.ACTIVE,
                    true, false, ResourceQualification.Reason.READ_ONLY_AVAILABLE);
            when(resources.readForUserId(resource, actor, IP)).thenReturn(new ResourceAgentResolution(resource,
                    ResourceType.HOST, host, 7, "Host", "operations", qualified, Optional.of(scope)));
            when(resources.revalidateReadScope(scope)).thenReturn(scope);
            when(resources.requireConversationScopeInCurrentTransaction(scope)).thenAnswer(call -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                assertThat(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                        .isEqualTo(java.sql.Connection.TRANSACTION_READ_COMMITTED);
                return scope;
            });
        }
        sessions.saveAndFlush(row);
    }

    private OrchestratorRequest submit() throws Exception {
        var result = submissions.submit(input, actor, key, IP);
        assertThat(result.status()).isEqualTo("ASSOCIATED");
        var primary = received.get(10, TimeUnit.SECONDS);
        assertThat(primary.getRun().runId()).isEqualTo(result.runId());
        return primary;
    }

    private OrchestratorRequest start() throws Exception {
        var primary = submit();
        initializeEngine(primary);
        return primary;
    }

    private void initializeEngine(OrchestratorRequest primary) {
        var run = primary.getRun();
        run.bindSession(primary.getSessionId(), ignored -> { });
        run.bindExecutionMode(primary.getExecutionMode());
        if (primary.getToolContext() == null) {
            primary.setToolContext(new AiToolContext(primary.getUserId(), primary.getSourceIp(),
                    primary.getSessionId(), new AiToolContext.Global(), primary.getExecutionMode()));
        }
    }

    @AfterEach
    void finish() throws Exception {
        release.tryEmitEmpty();
        if (received.isDone() && !received.isCompletedExceptionally()) {
            received.get().getRun().quiescence().get(10, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ops_config_", "ops_incident_", "scan_"})
    void directBuildCanProveAnOrdinaryRootRegardlessOfItsIdentifier(String prefix) throws Exception {
        session = prefix + UUID.randomUUID();
        input.setSessionId(session);
        root(false);
        assertThat(proofs.require(start()).sessionId()).isEqualTo(session);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directBuildProvesTheFirstKeyAndSavedQuestionForGlobalAndBoundRetrieval(boolean bound) throws Exception {
        root(bound);
        input.setMessage("Find the runbook token=private-value");
        input.setConnectorId(CONNECTOR);
        input.setConnectorQueryIds(List.of("502", "gateway"));
        var primary = start();
        primary.setRetrievalOnly(true);
        assertThat(primary.getConnectorId()).isEqualTo(CONNECTOR);
        assertThat(primary.isInteractiveChat()).isEqualTo(!bound);
        var proof = proofs.require(primary);
        String run = primary.getRun().runId();
        String turn = jdbc.queryForObject("SELECT turn_id FROM ai_chat_run_attempt WHERE run_id=? AND attempt_no=1",
                String.class, run);
        long message = jdbc.queryForObject("SELECT id FROM ai_chat_message WHERE session_id=? AND role='user'",
                Long.class, session);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(key.getBytes(StandardCharsets.UTF_8)));
        assertThat(proof).isEqualTo(new HumanTurnProof.Proof(actor, session, turn, run, digest, message,
                "Find the runbook token=***", CONNECTOR, List.of("502", "gateway")));
        assertThat(proofs.capturedHostRefs(primary)).isEqualTo(bound
                ? List.of(new ChatTargetRef("HOST", host, null, 7L, null, null, null)) : List.of());
        assertThat(submissions.submit(input, actor, key, IP).runId()).isEqualTo(run);
        input.setConnectorQueryIds(List.of("gateway", "502"));
        assertThatThrownBy(() -> submissions.submit(input, actor, key, IP))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        input.setConnectorQueryIds(null);
        assertThatThrownBy(() -> submissions.submit(input, actor, key, IP))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        input.setConnectorQueryIds(List.of("502", "gateway"));
        input.setConnectorId(CONNECTOR_ID + ":4");
        assertThatThrownBy(() -> submissions.submit(input, actor, key, IP))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(proofs.require(primary)).isEqualTo(proof);
        assertThat(jdbc.queryForMap("SELECT * FROM ai_chat_human_turn WHERE run_id=?", run).toString())
                .doesNotContain("private-value", "runbook", CONNECTOR, CONNECTOR_ID, key, host);
        primary.setConnectorId(CONNECTOR_ID + ":4");
        denied(primary);
        primary.setConnectorId(CONNECTOR);
        assertThat(proofs.require(primary)).isEqualTo(proof);
        if (bound) {
            jdbc.update("UPDATE ai_chat_message SET server_target_refs_json='[]' WHERE id=?", message);
            assertThatThrownBy(() -> proofs.capturedHostRefs(primary)).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void newSessionBindsTheAssignedSessionAndCannotAcquireAnUnselectedConnector() throws Exception {
        input.setSessionId(null);
        var primary = start();
        primary.setRetrievalOnly(true);
        var proof = proofs.require(primary);
        assertThat(proof.sessionId()).isNotBlank().isEqualTo(primary.getSessionId());
        assertThat(proof.question()).isEqualTo(input.getMessage());
        primary.setConnectorId(CONNECTOR);
        denied(primary);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queuedConnectorCanReachTheSiteTurnButCannotProveExternalRetrieval(boolean bound) throws Exception {
        root(bound);
        input.setInteractiveChat(false);
        input.setQueuedChat(true);
        input.setEnableTools(null);
        input.setConnectorId(CONNECTOR);
        var primary = start();
        assertThat(primary.isSiteInteractive()).isTrue();
        assertThat(primary.isEnableTools()).isTrue();
        assertThat(primary.getConnectorId()).isEqualTo(CONNECTOR);
        assertThat(primary.getToolContext().scope() instanceof AiToolContext.Resource).isEqualTo(bound);
        primary.setRetrievalOnly(true);
        denied(primary);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_human_turn WHERE session_id=?",
                Integer.class, session)).isZero();
    }

    @ParameterizedTest
    @CsvSource({"false,false,BUILD,@record:ops:1", "true,false,PLAN,@record:ops_plan:1",
            "false,true,PLAN,@record:security_scan:1", "true,true,BUILD,block", "true,false,BUILD,block"})
    void draftReferencesReachTheSiteTurnWithoutGrantingActionOrEgressProof(
            boolean bound, boolean queued, ChatExecutionMode mode, String marker) throws Exception {
        root(bound);
        String ref = "block".equals(marker) ? "@block:local:kbe_runbook:3:" + "a".repeat(64) + ":7" : marker;
        input.setMessage(ref + " Explain the result");
        input.setInteractiveChat(!queued);
        input.setQueuedChat(queued);
        input.setEnableTools(null);
        input.setAttachmentIds(List.of());
        input.setExecutionMode(mode);
        var primary = start();
        assertThat(primary.isSiteInteractive()).isTrue();
        assertThat(primary.isEnableTools()).isTrue();
        assertThat(primary.getExecutionMode()).isEqualTo(mode);
        assertThat(primary.getToolContext().scope() instanceof AiToolContext.Resource).isEqualTo(bound);
        assertThat(primary.getUserMessage()).isEqualTo(input.getMessage());
        assertThat(primary.getHistory()).singleElement().satisfies(message ->
                assertThat(message.getText()).isEqualTo("Explain the result"));
        assertThat(jdbc.queryForObject("SELECT content FROM ai_chat_message WHERE session_id=? AND role='user'",
                String.class, session)).isEqualTo(input.getMessage());
        denied(primary);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_human_turn WHERE session_id=?",
                Integer.class, session)).isZero();
    }

    @Test
    void conflictingDraftReleasesTheKeyBeforeCreatingANewSession() throws Exception {
        input.setSessionId(null);
        input.setMessage("@record:ops:1 Explain the result");
        input.setConnectorId(CONNECTOR);
        assertRejectedWithoutSessionOrClaim();
        input.setConnectorId(null);
        assertThat(start().getUserMessage()).isEqualTo(input.getMessage());
    }

    @Test
    void invalidRevisionAndMixedSourceReleaseTheKeyForACorrectedDirectSubmission() throws Exception {
        input.setSessionId(null);
        input.setConnectorId(CONNECTOR_ID + ":9223372036854775808");
        assertRejectedWithoutSessionOrClaim();
        input.setConnectorId(CONNECTOR);
        input.setMessage("@mcp:ext_" + "a".repeat(40) + " Find the rotation runbook");
        assertRejectedWithoutSessionOrClaim();
        input.setMessage("Find the rotation runbook");
        var primary = start();
        assertThat(primary.getConnectorId()).isEqualTo(CONNECTOR);
        assertThat(proofs.require(primary).question()).isEqualTo(input.getMessage());
    }

    private void assertRejectedWithoutSessionOrClaim() {
        assertThatThrownBy(() -> submissions.submit(input, actor, key, IP))
                .isInstanceOfSatisfying(ChatAdmissionRejection.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_session WHERE user_id=?", Integer.class, actor))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission WHERE user_id=?", Integer.class, actor))
                .isZero();
        assertThat(received).isNotDone();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nullModeDefaultsToBuildAndOnlyTheInitializedPrimaryCanBeRecheckedOffThread(boolean bound) throws Exception {
        root(bound);
        input.setExecutionMode(null);
        input.setConnectorId(CONNECTOR);
        var primary = submit();
        var run = primary.getRun();
        assertThat(primary.getExecutionMode()).isEqualTo(ChatExecutionMode.BUILD);
        denied(primary);
        run.bindSession(session, ignored -> { });
        denied(primary);
        run.bindExecutionMode(primary.getExecutionMode());
        if (!bound) {
            denied(primary);
            primary.setToolContext(new AiToolContext(actor, IP, session, new AiToolContext.Global()));
        }
        primary.setRetrievalOnly(true);
        var proof = run.call(() -> proofs.require(primary));
        assertThat(proof.question()).isEqualTo(input.getMessage());
        var recheck = CompletableFuture.supplyAsync(() -> {
            assertThat(OrchestrationRun.current()).isNull();
            return proofs.require(primary);
        });
        assertThat(recheck.get(10, TimeUnit.SECONDS)).isEqualTo(proof);
        primary.setExecutionMode(null);
        denied(primary);
    }

    @Test
    void aCopiedRequestReusedRunIdOrReplacedInstructionCannotBorrowTheLiveProof() throws Exception {
        root(false);
        input.setConnectorId(CONNECTOR);
        input.setConnectorQueryIds(List.of("nginx", "502"));
        var primary = start();
        var proof = proofs.require(primary);
        var original = primary.getRun();
        var copy = primary.subscriptionCopy();
        copy.setRun(original);
        denied(copy);
        var child = new OrchestrationRun("child", true);
        assertThatThrownBy(() -> child.call(() -> proofs.require(primary))).isInstanceOf(BusinessException.class);
        primary.setResume(mock(ContinuationResume.class));
        denied(primary);
        primary.setResume(null);
        var impostor = new OrchestrationRun(proof.runId());
        impostor.bindSession(session, ignored -> { });
        impostor.bindExecutionMode(ChatExecutionMode.BUILD);
        primary.setRun(impostor);
        try {
            denied(primary);
        } finally {
            primary.setRun(original);
        }
        primary.setUserId(newUser());
        denied(primary);
        primary.setUserId(actor);
        primary.setUserMessage("A model-generated query");
        denied(primary);
        primary.setUserMessage(proof.question());
        primary.setReviewOnly(true);
        denied(primary);
        primary.setReviewOnly(false);
        primary.setEnableTools(false);
        denied(primary);
        primary.setEnableTools(true);
        primary.getHistory().add(new UserMessage("Injected"));
        denied(primary);
        primary.getHistory().remove(primary.getHistory().size() - 1);
        int last = primary.getHistory().size() - 1;
        var saved = primary.getHistory().set(last, new UserMessage(proof.question()));
        denied(primary);
        primary.getHistory().set(last, saved);
        assertThat(proofs.require(primary)).isEqualTo(proof);
        finish();
        denied(primary);
    }

    @ParameterizedTest
    @ValueSource(strings = {"queue", "mixed", "relay", "automation", "unkeyed", "plan", "tools-off", "alias"})
    void siteFlagsOrAKeyAloneDoNotMakeADirectTurn(String source) throws Exception {
        root(false);
        switch (source) {
            case "queue", "mixed" -> {
                input.setQueuedChat(true);
                input.setInteractiveChat("mixed".equals(source));
            }
            case "relay" -> input.setInteractiveChat(false);
            case "plan" -> input.setExecutionMode(ChatExecutionMode.PLAN);
            case "tools-off" -> input.setEnableTools(false);
        }
        switch (source) {
            case "automation" -> {
                prepareOperations();
                chat.startOperationsRun(input, actor, IP, this::bindOperations);
            }
            case "unkeyed" -> chat.startRun(input, actor, IP);
            case "alias" -> submissions.submit(input, actor, key, IP, (run, sid) -> alias(run, actor));
            default -> submit();
        }
        var primary = received.get(10, TimeUnit.SECONDS);
        initializeEngine(primary);
        assertThat(primary.isOperationsStartup()).isEqualTo("automation".equals(source));
        if (primary.isOperationsStartup()) {
            assertThat(primary.getToolContext().links().operations())
                    .isEqualTo(new ChatSessionLinks.Operations(37, 3L, actor, null, primary.getRun().runId(),
                            new OpsStartOrigin(OpsStartOrigin.Kind.AUTO_CONFIGURE, actor, 2L)));
        }
        primary.setSiteInteractive(true);
        primary.setInteractiveChat(true);
        primary.setExecutionMode(ChatExecutionMode.BUILD);
        primary.setEnableTools(true);
        denied(primary);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_human_turn WHERE session_id=?",
                Integer.class, session)).isZero();
    }

    private void prepareOperations() {
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status,claim_token,lease_until,
                                         trigger_kind,requested_by,wake_version)
                VALUES(?,37,3,?,'STARTING','claim',TIMESTAMPADD(MINUTE,5,NOW(6)),'AUTO_CONFIGURE',?,2)
                """, session, actor, actor);
    }

    private void bindOperations(String run, String sid) {
        assertThat(jdbc.update("""
                UPDATE ai_ops_start SET status='RUNNING',run_id=?,claim_token=NULL,lease_until=NULL
                WHERE session_id=? AND claim_token='claim'
                """, run, sid)).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "unbound", "owner", "plan", "version", "run", "incident", "history",
            "trigger", "requester", "wake"})
    void operationsCannotClaimAnUnrelatedTranscriptOrRegisterADifferentStart(String drift) {
        root(false);
        if (!"absent".equals(drift)) prepareOperations();
        assertThatThrownBy(() -> chat.startOperationsRun(input, actor, IP, (run, sid) -> {
            if (!"unbound".equals(drift)) bindOperations("run".equals(drift) ? "foreign" : run, sid);
            switch (drift) {
                case "owner" -> jdbc.update("UPDATE ai_chat_session SET user_id=? WHERE id=?", actor + 1, sid);
                case "plan" -> jdbc.update("UPDATE ai_ops_start SET plan_id=38 WHERE session_id=?", sid);
                case "version" -> jdbc.update("UPDATE ai_ops_start SET plan_version=4 WHERE session_id=?", sid);
                case "trigger" -> jdbc.update("UPDATE ai_ops_start SET trigger_kind='MANUAL_RUN',wake_version=NULL");
                case "requester" -> jdbc.update("UPDATE ai_ops_start SET requested_by=?", actor + 1);
                case "wake" -> jdbc.update("UPDATE ai_ops_start SET wake_version=3");
                case "incident" -> jdbc.update("UPDATE ai_ops_start SET incident_id=42 WHERE session_id=?", sid);
                case "history" -> jdbc.update("""
                        INSERT INTO ai_chat_message(session_id,role,content,created_at) VALUES(?,'user','prior',NOW(6))
                        """, sid);
            }
        })).isInstanceOf(ChatAdmissionRejection.class).hasMessage("SESSION_BINDING_CONFLICT");
        for (String table : List.of("ai_chat_message", "ai_chat_turn", "ai_chat_run_attempt", "ai_chat_run_snapshot")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE session_id=?", Integer.class, session))
                    .as(table).isZero();
        }
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_ops_start WHERE session_id=? AND run_id IS NOT NULL",
                String.class, session)).isEmpty();
        assertThat(received.isDone()).isFalse();
    }

    @Test
    void clientJsonCannotSetTheSourceOrBindProofFields() throws Exception {
        var spoof = json.readerFor(AiChatRequest.class)
                .without(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .<AiChatRequest>readValue("""
                        {"message":"find runbook","interactiveChat":true,"siteInteractive":true,"queuedChat":true,
                         "runId":"fake","proof":{"actor":1,"messageId":44,"submissionDigest":"invented"}}
                        """);
        assertThat(spoof.isSiteSubmission()).isFalse();
        assertThat(json.writeValueAsString(spoof)).doesNotContain("invented", "fake", "proof", "interactiveChat");
    }

    @ParameterizedTest
    @ValueSource(strings = {"alias", "other-actor-key", "key", "digest", "owner", "actor", "disabled",
            "turn", "attempt", "successor", "snapshot", "child", "review", "ops", "investigation", "message", "injected",
            "replaced", "proof", "ledger", "mode", "cancelled", "active-scan", "scan-run", "ops-run"})
    void rechecksAllDurableOwnersAndTheExactActiveMessage(String change) throws Exception {
        root(false);
        var primary = start();
        var proof = proofs.require(primary);
        String run = proof.runId();
        long message = proof.messageId();
        switch (change) {
            case "alias" -> alias(run, actor);
            case "other-actor-key" -> alias(run, newUser());
            case "key" -> jdbc.update("UPDATE ai_chat_submission SET key_digest=? WHERE run_id=?", "a".repeat(64), run);
            case "digest" -> jdbc.update("UPDATE ai_chat_submission SET request_digest=? WHERE run_id=?", "b".repeat(64), run);
            case "owner" -> jdbc.update("UPDATE ai_chat_session SET user_id=? WHERE id=?", newUser(), session);
            case "actor" -> jdbc.update("UPDATE ai_chat_turn SET user_id=? WHERE id=?", newUser(), proof.turnId());
            case "disabled" -> jdbc.update("UPDATE sys_user SET status=0 WHERE id=?", actor);
            case "turn" -> jdbc.update("UPDATE ai_chat_turn SET active_run_id='different' WHERE id=?", proof.turnId());
            case "attempt" -> jdbc.update("UPDATE ai_chat_run_attempt SET status='SUSPENDED' WHERE run_id=?", run);
            case "successor" -> jdbc.update("UPDATE ai_chat_run_attempt SET attempt_no=2 WHERE run_id=?", run);
            case "snapshot" -> jdbc.update("UPDATE ai_chat_run_snapshot SET status='STOPPING' WHERE run_id=?", run);
            case "child" -> jdbc.update("UPDATE ai_chat_session SET parent_session_id='another' WHERE id=?", session);
            case "review" -> jdbc.update("UPDATE ai_chat_session SET review_incident_ref='ops:42' WHERE id=?", session);
            case "ops" -> jdbc.update("""
                    INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status)
                    VALUES(?,1,1,?,'COMPLETED')
                    """, session, actor);
            case "ops-run" -> jdbc.update("""
                    INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status,run_id)
                    VALUES(?,1,1,?,'RUNNING',?)
                    """, "other-" + session, actor, run);
            case "active-scan", "scan-run" -> jdbc.update("""
                    INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,active_session_id,ai_run_id,
                        submission_key_digest,request_digest,status,request_snapshot_json)
                    VALUES('MANUAL',?,?,?,?,?,?,'RUNNING','{}')
                    """, actor, "other-" + session, "active-scan".equals(change) ? session : null,
                    "scan-run".equals(change) ? run : null, "c".repeat(64), "d".repeat(64));
            case "investigation" -> jdbc.update("""
                    INSERT INTO ai_chat_scan_action(action_id,actor_id,submission_digest,step_key,session_id,
                        turn_id,message_id,input_digest,targets_json,investigation_session_id)
                    VALUES(?,?,?,'SECURITY_SCAN_1','original','previous',1,?,'{}',?)
                    """, UUID.randomUUID().toString(), actor, "a".repeat(64), "b".repeat(64), session);
            case "message" -> jdbc.update("UPDATE ai_chat_message SET content='replacement' WHERE id=?", message);
            case "injected", "replaced" -> {
                // Let the database allocate the duplicate's ID; the next run uses the same identity sequence.
                assertThat(jdbc.update("""
                        INSERT INTO ai_chat_message(session_id,role,content,process_data,created_at)
                        SELECT session_id,role,content,process_data,NOW(6) FROM ai_chat_message WHERE id=?
                        """, message)).isOne();
                if ("replaced".equals(change)) {
                    assertThat(jdbc.update("DELETE FROM ai_chat_message WHERE id=?", message)).isOne();
                    long replacement = jdbc.queryForObject("SELECT id FROM ai_chat_message WHERE session_id=?",
                            Long.class, session);
                    assertThat(replacement).isNotEqualTo(message);
                    assertThat(jdbc.update("UPDATE ai_chat_human_turn SET message_id=? WHERE run_id=?",
                            replacement, run)).isOne();
                }
            }
            case "proof" -> assertThat(jdbc.update("DELETE FROM ai_chat_human_turn WHERE run_id=?", run)).isOne();
            case "ledger" -> jdbc.update("DELETE FROM ai_chat_submission WHERE run_id=?", run);
            case "mode" -> jdbc.update("UPDATE ai_chat_message SET process_data='{\"executionMode\":\"PLAN\"}' WHERE id=?", message);
            case "cancelled" -> primary.getRun().cancel();
            default -> throw new AssertionError(change);
        }
        denied(primary);
    }

    @Test
    void forkingBeforeTheFirstOpsMessageDoesNotMakeAnOrdinaryRoot() throws Exception {
        String source = "ops_incident_" + UUID.randomUUID();
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,?,'Ops',1)", source, actor);
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content,created_at) VALUES(?,'user','Startup',NOW(6))",
                source);
        long message = jdbc.queryForObject("SELECT id FROM ai_chat_message WHERE session_id=?", Long.class, source);
        var fork = contexts.fork(source, new ForkRequest(message, Boundary.BEFORE, 0),
                UUID.randomUUID().toString(), actor, IP);
        input.setSessionId(fork.sessionId());
        input.setConnectorId(CONNECTOR);
        input.setConnectorQueryIds(List.of("gateway"));
        var primary = start();
        primary.setRetrievalOnly(true);
        assertThat(primary.getHistory()).hasSize(1);
        assertThat(primary.getSessionId()).isEqualTo(fork.sessionId());
        denied(primary);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_human_turn WHERE session_id=?",
                Integer.class, fork.sessionId())).isZero();
    }

    @Test
    void theSavedLocalMessageMustRemainOnTheActiveBranch() throws Exception {
        root(false);
        jdbc.update("INSERT INTO ai_chat_context_state(session_id,revision) VALUES(?,0)", session);
        jdbc.update("""
                INSERT INTO ai_chat_context_revision(session_id,revision,operation,created_by)
                VALUES(?,0,'INITIAL',?)
                """, session, actor);
        var primary = start();
        var proof = proofs.require(primary);
        assertThat(jdbc.queryForObject("SELECT context_revision FROM ai_chat_human_turn WHERE run_id=?",
                Long.class, proof.runId())).isEqualTo(1L);
        jdbc.update("UPDATE ai_chat_context_state SET branch_source_session_id='ops_incident_other' WHERE session_id=?",
                session);
        denied(primary);
        jdbc.update("UPDATE ai_chat_context_state SET branch_source_session_id=NULL WHERE session_id=?", session);
        assertThat(proofs.require(primary)).isEqualTo(proof);
        jdbc.update("UPDATE ai_chat_context_state SET revision=0 WHERE session_id=?", session);
        denied(primary);
        jdbc.update("UPDATE ai_chat_context_state SET revision=1 WHERE session_id=?", session);
        jdbc.update("DELETE FROM ai_chat_context_entry WHERE session_id=? AND source_message_id=?",
                session, proof.messageId());
        denied(primary);
    }

    private void alias(String run, long owner) {
        jdbc.update("""
                INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state,run_id,session_id)
                SELECT ?,?,request_digest,state,run_id,session_id FROM ai_chat_submission WHERE run_id=?
                """, owner, "c".repeat(64), run);
    }

    private void denied(OrchestratorRequest request) {
        assertThatThrownBy(() -> proofs.require(request)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(403));
    }
}
