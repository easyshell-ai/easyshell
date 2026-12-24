package com.easyshell.server.ai.service;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.ai.extension.McpRemoteClient;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.workflow.code.CodeExecutionBackend;
import com.easyshell.server.workflow.code.WorkflowCodeWorkerClient;
import com.easyshell.server.workflow.properties.WorkflowCodeWorkerProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SkillScriptToolsTest {
    private static final String SESSION = "skill-chat";
    private static final String ORIGIN = "run-origin";
    private static final String SUCCESSOR = "run-successor";
    private static final String CALL = "provider-call";
    private static final String INVOCATION = "stream-application";
    private static final String PY = "scripts/render.py";
    private static final String JS = "scripts/render.js";
    private static final String TEMPLATE = "templates/greeting.txt";
    private static final String CONFIG = "{\n  \"count\": 3\n}\n";
    private static final String PYTHON = """
            def main(input):
                return {"message": input["files"]["templates/greeting.txt"] + input["name"]}
            """;
    private static final String JAVASCRIPT = """
            function main(input) {
                return {message: input.files["templates/greeting.txt"] + input.name};
            }
            """;
    private static final AiToolContext CONTEXT = new AiToolContext(1L, "ip", SESSION, new AiToolContext.Global());
    private static final List<String> APPROVE = List.of("APPROVE_SKILL");
    private final CodeExecutionBackend backend = mock(CodeExecutionBackend.class);
    private final SensitiveDataFilter filter = new SensitiveDataFilter();
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private ExtensionService extensions;
    private ChatTurnService turns;
    private AiChatContinuationService continuations;
    private AiChatQuestionService questions;
    private String skill;
    private SkillScriptTools.Run callback;

    @BeforeEach void setUp() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        var tx = new DataSourceTransactionManager(source);
        transaction = new TransactionTemplate(tx);
        var users = mock(LiteUserAccess.class);
        var operator = new User();
        operator.setUsername("operator");
        operator.setId(1L);
        when(users.requireActive(anyLong())).thenReturn(operator);
        var audit = mock(AuditLogService.class);
        var access = mock(AiSessionAccess.class);
        turns = new ChatTurnService(jdbc, tx, ignored -> {});
        continuations = new AiChatContinuationService(jdbc, json, tx, access);
        ReflectionTestUtils.setField(continuations, "chatTurns", turns);
        questions = new AiChatQuestionService(jdbc, json, users, access, audit, filter, tx);
        ReflectionTestUtils.setField(questions, "continuations", continuations);
        ReflectionTestUtils.setField(questions, "notifications", new ChatNotificationService(jdbc, filter));
        var preferences = new McpAutoApprovalPreference(jdbc, users, audit);
        ReflectionTestUtils.setField(questions, "mcpAutoApproval", preferences);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(1,'operator','unused','USER',1)");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,1,'Test',0)", SESSION);
        preferences.save(1L, SESSION, true, 0L, "ip");
        snapshot(ORIGIN);
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id) VALUES('turn',?,1,'RUNNING',?)",
                SESSION, ORIGIN);
        jdbc.update("INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status) VALUES(?,'turn',?,1,'RUNNING')",
                ORIGIN, SESSION);
        extensions = new ExtensionService(jdbc, users, json, audit, mock(McpRemoteClient.class), tx, "");
        skill = extensions.installSkill(1L, new ExtensionService.SkillInput("render", "Render greetings", null,
                "Usage", List.of(), "1", Map.of(PY, PYTHON, JS, JAVASCRIPT, TEMPLATE, "Hello, ",
                "scripts/view.sh", "text only", "scripts/big.py", "a".repeat(32_769),
                "config/private.txt", "token=hidden", "config/large.txt", "x".repeat(4096),
                "config/options.json", CONFIG))).id();
        extensions.setSkillPublished(1L, skill, 1, true);
        extensions.setSkillDiscovery(1L, skill, 1, true);
        when(backend.isAvailable()).thenReturn(true);
        callback = tools(backend);
    }

    private SkillScriptTools.Run tools(CodeExecutionBackend worker) {
        return new SkillScriptTools(extensions, questions, filter, worker)
                .callback(CONTEXT, extensions.publishedSkills(1L, SESSION));
    }

    private void snapshot(String run) {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,content,
                    content_truncated,events_json,finished) VALUES(?,?,'RUNNING',1,0,'',FALSE,'[]',FALSE)
                """, run, SESSION);
    }

    private String args(String path) {
        return """
                {"skillId":"%s","revision":1,"path":"%s","input":{"name":"Ada"},"resources":["%s"]}
                """.formatted(skill, path, TEMPLATE);
    }

    private String stage(String args) {
        return callback.requestApproval(args, ORIGIN, CALL, INVOCATION);
    }

    private String publish(String id, String args, String invocation) {
        var registry = new CapabilityRegistry(ChatExecutionMode.BUILD, CapabilityRegistry.ScopeKind.GLOBAL, true);
        registry.register(Origin.SKILL_SCRIPT, callback);
        var tools = new TurnToolContext.State(List.of(registry.entries().get(0).identity()), List.of(), List.of(), 0, 0);
        var state = new ContinuationPayload.TurnState(true, null, null, false, null, true, false, tools,
                false, null, ChatSessionLinks.NONE);
        var calls = List.of(ContinuationPayload.call(new AssistantMessage.ToolCall(CALL, "function",
                SkillScriptTools.NAME, args)));
        var assistant = new ContinuationPayload.MessagePayload("assistant", "", calls, List.of(), null);
        var payload = new ContinuationPayload(ContinuationPayload.CURRENT_VERSION, "ip", "BUILD",
                "expert", "provider", "model", true, null, ContinuationPayload.scope(CONTEXT.scope()),
                List.of(assistant), calls, List.of(), CALL, List.of(), new ContinuationPayload.LoopPayload(1, 0, 1, ""),
                new ContinuationPayload.GuardPayload(Map.of(), List.of(), state), null, null, -1, null, null, invocation);
        var deadline = questions.pendingQuestion(CONTEXT, id).expiresAt();
        return continuations.createWaiting(SESSION, 1L, ORIGIN, "MAIN", "QUESTION", id, CALL, SkillScriptTools.NAME,
                payload, "fingerprint", deadline);
    }

    private void decide(String id, String action, List<String> values, String text, long actor) {
        questions.answer(id, new AiChatQuestionService.AnswerRequest(action, values, text, 1), actor, "ip");
    }

    private String admitted(String path, boolean approve) {
        return admitCall(args(path), approve);
    }

    private String admitCall(String args, boolean approve) {
        return admitCall(args, approve, review -> { });
    }

    private String admitCall(String args, boolean approve, java.util.function.Consumer<String> checkInput) {
        String id = stage(args);
        String continuation = publish(id, args, INVOCATION);
        ChatAskSuspensions.recover(jdbc);
        checkInput.accept(questions.list(SESSION, 1L, false).get(0).skillExecution().inputJson());
        decide(id, approve ? "ANSWER" : "REJECT", approve ? APPROVE : null, null, 1);
        var claim = continuations.claimReady(continuation);
        assertThat(claim).isNotNull();
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        transaction.executeWithoutResult(tx -> {
            snapshot(SUCCESSOR);
            assertThat(continuations.bindSuccessor(claim, SUCCESSOR)).isTrue();
            turns.registerResume(claim, SUCCESSOR, null, null);
        });
        return continuation;
    }

    private String resume(String continuation) {
        return callback.resume(continuation, CALL, INVOCATION, SUCCESSOR, () -> false);
    }

    private static CodeExecutionBackend.ExecutionResult success(Object output) {
        return new CodeExecutionBackend.ExecutionResult(UUID.randomUUID(), "succeeded", output, null, 200);
    }

    private void neverSent() {
        verify(backend, never()).execute(anyString(), anyString(), anyMap(), anyInt(), any());
    }

    @Test void publishesOnlyTheExactInvocationAndRequiresAnExplicitPrivateHumanChoice() {
        var args = args(PY);
        String id = stage(args);
        assertThat(questions.list(SESSION, 1L, false)).isEmpty();
        assertThat(questions.waitingQuestionId(CONTEXT, "askUser",
                "{\"status\":\"WAITING_INPUT\",\"questionId\":\"" + id + "\"}")).isNull();
        assertThatThrownBy(() -> decide(id, "ANSWER", APPROVE, null, 1)).hasMessage("QUESTION_RUN_ENDED");
        assertThatThrownBy(() -> publish(id, args(JS), INVOCATION)).hasMessage("QUESTION_RUN_ENDED");
        assertThatThrownBy(() -> publish(id, args, "other")).hasMessage("QUESTION_RUN_ENDED");
        String continuation = publish(id, args, INVOCATION);
        assertThat(continuations.find(continuation).payloadJson()).doesNotContain("Ada", "Hello, ");
        questions.notifySuspendedAsk(continuation);
        assertThat(jdbc.queryForObject("SELECT body FROM ai_chat_notification WHERE request_id=?", String.class, id))
                .isEqualTo(PY);
        questions.approvePendingMcpLookups();
        assertThat(questions.list(SESSION, 2L, false)).isEmpty();
        assertThatThrownBy(() -> decide(id, "ANSWER", APPROVE, null, 2)).hasMessage("QUESTION_NOT_FOUND");
        var question = questions.list(SESSION, 1L, false).get(0);
        assertThat(question.requestType()).isEqualTo("SKILL_APPROVAL");
        assertThat(question.options()).isEqualTo(APPROVE);
        assertThat(question.question()).isEqualTo(PY);
        assertThat(question.allowSkip() || question.allowText() || question.automaticallyApproved()).isFalse();
        assertThat(question.skillExecution()).isEqualTo(new AiChatQuestionService.SkillExecution(skill, "render", 1,
                PY, "python", HumanTurnProof.digest(PYTHON),
                "{\"files\":{\"templates/greeting.txt\":\"Hello, \"},\"name\":\"Ada\"}"));
        assertThatThrownBy(() -> decide(id, null, APPROVE, null, 1)).hasMessage("SKILL_APPROVAL_DECISION_INVALID");
        assertThatThrownBy(() -> decide(id, "ANSWER", APPROVE, " ", 1)).hasMessage("SKILL_APPROVAL_DECISION_INVALID");
        assertThatThrownBy(() -> decide(id, "ANSWER", List.of("other"), null, 1)).hasMessage("SKILL_APPROVAL_DECISION_INVALID");
        assertThatThrownBy(() -> decide(id, "SKIP", null, null, 1)).hasMessage("SKILL_APPROVAL_DECISION_INVALID");
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        neverSent();
    }

    @Test void malformedSensitiveUnreviewableAndUnsupportedRequestsNeverStage() {
        var good = args(PY);
        var tools = new SkillScriptTools(extensions, questions, filter, backend);
        assertThat(tools.callback(CONTEXT.withExecutionMode(ChatExecutionMode.PLAN),
                extensions.publishedSkills(1L, SESSION))).isNull();
        assertThatThrownBy(() -> callback.call(good)).hasMessage("SKILL_DURABLE_APPROVAL_REQUIRED");
        for (String invalid : List.of(good + "{}", good.replace("\"revision\":1", "\"revision\":1,\"revision\":2"),
                good.replace("\"revision\":1", "\"revision\":\"1\""), good.replace("\"name\"", "\"password\""),
                good.replace("Ada", "Bearer abc.d"), good.replace("Ada", "***"), good.replace("Ada", "\u202e"),
                good.replace("Ada", "é".repeat(2048)), good.replace("\"Ada\"", "1e800"),
                good.replace("\"Ada\"", "[{\"token\":null}]"), good.replace("\"name\"", "\"files\""),
                good.replace(TEMPLATE, "../" + TEMPLATE), good.replace(TEMPLATE, "missing.txt"),
                good.replace(TEMPLATE, TEMPLATE + "\",\"" + TEMPLATE), good.replace(TEMPLATE, PY),
                good.replace(TEMPLATE, "config/private.txt"), good.replace(TEMPLATE, "config/large.txt"),
                args("scripts/../render.py"), args("scripts/view.sh"), args("scripts/big.py"), args("other.js"),
                good.replace("resources", "command"), good.replace("{\"name\":\"Ada\"}", "[]"))) {
            assertThatThrownBy(() -> stage(invalid)).isInstanceOf(BusinessException.class);
        }
        when(backend.isAvailable()).thenReturn(false);
        assertThat(tools(backend)).isNull();
        assertThatThrownBy(() -> stage(good)).hasMessage("CODE_RUNTIME_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_question", Integer.class)).isZero();
        neverSent();
    }

    @Test void oneConcurrentWinnerGetsTheExactReviewedSourceAndInputAndMaskedOutput() throws Exception {
        String continuation = admitted(PY, true);
        assertThat(callback.resume(continuation, CALL, "wrong", SUCCESSOR, () -> false)).contains("NOT_EXECUTED");
        assertThat(callback.resume(continuation, "wrong", INVOCATION, SUCCESSOR, () -> false)).contains("NOT_EXECUTED");
        assertThat(callback.resume(continuation, CALL, INVOCATION, "wrong", () -> false)).contains("NOT_EXECUTED");
        neverSent();
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(backend.execute(eq("python"), eq(PYTHON), eq(Map.of("files", Map.of(TEMPLATE, "Hello, "), "name", "Ada")),
                eq(5000), any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
            return success(Map.of("nested", Map.of("secret", "fixture"), "message", "to\u202eken=hidden"));
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var first = executor.submit(() -> resume(continuation));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(resume(continuation)).contains("NOT_EXECUTED");
            } finally {
                finish.countDown();
            }
            assertThat(first.get()).contains("SUCCEEDED", "token=***", "\"secret\":\"***\"")
                    .doesNotContain("hidden", "fixture");
        } finally {
            executor.shutdownNow();
        }
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        verify(backend).execute(anyString(), anyString(), anyMap(), anyInt(), any());
        var receipt = questions.history(SESSION, 1L, false).get(0);
        assertThat(receipt.question()).isEqualTo(PY);
        assertThat(receipt.skillExecution()).isNull();
        assertThat(questions.history(SESSION, 2L, false)).isEmpty();
    }

    @Test void rejectionDoesNotDispatch() {
        assertThat(resume(admitted(JS, false))).contains("DECLINED");
        neverSent();
    }

    @Test void fullFourKiBObjectWithoutResourcesIsReviewedAndPassedIntact() {
        String text = "x".repeat(4085);
        String input = "{\"data\":\"" + text + "\"}";
        String continuation = admitCall("""
                {"skillId":"%s","revision":1,"path":"%s","input":%s}
                """.formatted(skill, PY, input), true, review -> assertThat(review).isEqualTo(input));
        when(backend.execute(eq("python"), eq(PYTHON), eq(Map.of("data", text)), anyInt(), any()))
                .thenReturn(success(1));
        assertThat(resume(continuation)).contains("SUCCEEDED");
    }

    @Test void selectedJsonFileKeepsItsFormattingThroughReviewAndDispatch() throws Exception {
        var expected = json.writeValueAsString(CONFIG);
        String continuation = admitCall(args(PY).replace(TEMPLATE, "config/options.json"), true,
                review -> assertThat(review).contains("\"config/options.json\":" + expected));
        when(backend.execute(eq("python"), eq(PYTHON), eq(Map.of("files", Map.of("config/options.json", CONFIG),
                "name", "Ada")), anyInt(), any())).thenReturn(success(1));
        assertThat(resume(continuation)).contains("SUCCEEDED");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE sys_user SET status=0",
            "UPDATE ai_chat_session SET archived_at=NOW(6)",
            "UPDATE ai_chat_session SET user_id=2",
            "UPDATE ai_chat_session SET parent_session_id='parent'",
            "UPDATE ai_chat_turn SET active_run_id='other'",
            "UPDATE ai_chat_run_snapshot SET status='CANCELLED',finished=TRUE WHERE run_id='run-successor'",
            "UPDATE ai_chat_question SET resolved_by=2",
            "UPDATE ai_chat_question SET answer_json='{\"values\":[\"APPROVE_SKILL\"],\"text\":\"\"}'",
            "UPDATE ai_chat_question SET schema_json=REPLACE(schema_json,'Ada','Bob')",
            "UPDATE ai_chat_input SET requested_by=NULL,input_kind='MCP_AUTO'",
            "UPDATE ai_chat_continuation SET answer_json='{}'",
            "UPDATE ai_extension SET enabled=FALSE",
            "UPDATE ai_extension SET approval_mode='EACH_CALL'",
            "UPDATE ai_extension SET revision=2",
            "UPDATE ai_extension_revision SET definition_json=REPLACE(definition_json,'Hello, ','Wrong, ')",
            "UPDATE ai_extension_revision SET definition_json=REPLACE(definition_json,'def main','def other')"
    })
    void staleAuthorityAndSubstitutedDecisionOrSourceNeverDispatch(String change) {
        String continuation = admitted(PY, true);
        assertThat(jdbc.update(change)).isOne();
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        neverSent();
    }

    @Test void expiredApprovalNeverDispatchesEvenAfterAdmission() {
        String continuation = admitted(PY, true);
        var deadline = continuations.find(continuation).expiresAt();
        try (var clock = mockStatic(StorageTime.class, CALLS_REAL_METHODS)) {
            clock.when(StorageTime::now).thenReturn(deadline);
            assertThat(resume(continuation)).contains("NOT_EXECUTED");
        }
        neverSent();
    }

    @Test void pendingExpiryClosesTheWaitWithoutAnAnswer() {
        String id = stage(args(PY));
        String continuation = publish(id, args(PY), INVOCATION);
        var deadline = continuations.find(continuation).expiresAt();
        try (var clock = mockStatic(StorageTime.class, CALLS_REAL_METHODS)) {
            clock.when(StorageTime::now).thenReturn(deadline);
            assertThatThrownBy(() -> decide(id, "ANSWER", APPROVE, null, 1)).hasMessage("QUESTION_EXPIRED");
            questions.expirePending();
        }
        assertThat(continuations.find(continuation).state()).isEqualTo("EXPIRED");
        assertThat(questions.history(SESSION, 1L, false).get(0).state()).isEqualTo("EXPIRED");
        neverSent();
    }

    @Test void startupClosesAnUnpublishedOrphanWithoutMakingItVisible() {
        String id = stage(args(PY));
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='INTERRUPTED',finished=TRUE");
        questions.cancelOrphanedPending();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id=?", String.class, id)).isEqualTo("CANCELLED");
        assertThat(questions.history(SESSION, 1L, false)).isEmpty();
        neverSent();
    }

    @Test void interruptedOriginClosesItsExactWait() {
        String id = stage(args(PY));
        String continuation = publish(id, args(PY), INVOCATION);
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='INTERRUPTED',finished=TRUE");
        assertThat(continuations.interruptResuming()).isOne();
        assertThat(continuations.find(continuation).state()).isEqualTo("INTERRUPTED");
        assertThat(questions.history(SESSION, 1L, false).get(0).state()).isEqualTo("CANCELLED");
        neverSent();
    }

    @Test void lossOfBackendAfterApprovalFailsClosedWithoutRetry() {
        String continuation = admitted(PY, true);
        when(backend.isAvailable()).thenReturn(false);
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        when(backend.isAvailable()).thenReturn(true);
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        neverSent();
    }

    @Test void cancellationBeforeDispatchSpendsTheApproval() {
        String continuation = admitted(PY, true);
        assertThat(callback.resume(continuation, CALL, INVOCATION, SUCCESSOR, () -> true)).contains("NOT_EXECUTED");
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        neverSent();
    }

    @Test void workerPreflightSeesWithdrawalAndCannotRestoreTheSpentApproval() {
        String continuation = admitted(JS, true);
        when(backend.execute(eq("javascript"), eq(JAVASCRIPT), anyMap(), anyInt(), any())).thenAnswer(call -> {
            BooleanSupplier stopped = call.getArgument(4);
            assertThat(stopped.getAsBoolean()).isFalse();
            extensions.setSkillDiscovery(1L, skill, 1, false);
            assertThat(stopped.getAsBoolean()).isTrue();
            extensions.setSkillDiscovery(1L, skill, 1, true);
            return success("withheld");
        });
        assertThat(resume(continuation)).contains("CANCELLED").doesNotContain("withheld");
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        verify(backend).execute(anyString(), anyString(), anyMap(), anyInt(), any());
    }

    @Test void cancellationIsPassedToWorkerAndLateOutputIsDiscarded() {
        String continuation = admitted(JS, true);
        var cancelled = new AtomicBoolean();
        when(backend.execute(eq("javascript"), eq(JAVASCRIPT), anyMap(), anyInt(), any())).thenAnswer(call -> {
            cancelled.set(true);
            assertThat(call.<BooleanSupplier>getArgument(4).getAsBoolean()).isTrue();
            return success("too late");
        });
        assertThat(callback.resume(continuation, CALL, INVOCATION, SUCCESSOR, cancelled::get))
                .contains("CANCELLED").doesNotContain("too late");
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
    }

    @Test void unconfirmedCancellationCannotClaimTheScriptStoppedOrRetryIt() {
        String continuation = admitted(JS, true);
        var cancelled = new AtomicBoolean();
        when(backend.execute(anyString(), anyString(), anyMap(), anyInt(), any())).thenAnswer(call -> {
            cancelled.set(true);
            return new CodeExecutionBackend.ExecutionResult(UUID.randomUUID(), "failed", null,
                    "CODE_EXECUTION_UNCERTAIN", 503);
        });
        assertThat(callback.resume(continuation, CALL, INVOCATION, SUCCESSOR, cancelled::get))
                .isEqualTo("{\"status\":\"OUTCOME_UNKNOWN\"}");
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        verify(backend).execute(anyString(), anyString(), anyMap(), anyInt(), any());
    }

    @Test void uncertainTransportFailureIsNeverRetriedOrExposed() {
        String continuation = admitted(JS, true);
        when(backend.execute(anyString(), anyString(), anyMap(), anyInt(), any()))
                .thenThrow(new IllegalStateException("private details"));
        assertThat(resume(continuation)).contains("OUTCOME_UNKNOWN").doesNotContain("private details");
        assertThat(resume(continuation)).contains("NOT_EXECUTED");
        verify(backend).execute(anyString(), anyString(), anyMap(), anyInt(), any());
    }

    @Test void oversizedWorkerResultIsWithheld() {
        String continuation = admitted(JS, true);
        when(backend.execute(anyString(), anyString(), anyMap(), anyInt(), any())).thenReturn(success("é".repeat(4096)));
        assertThat(resume(continuation)).isEqualTo("{\"status\":\"OUTPUT_TOO_LARGE\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {PY, JS})
    @EnabledIfEnvironmentVariable(named = "ES_SKILL_TEST_ENDPOINT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "ES_SKILL_TEST_KEY_FILE", matches = ".+")
    void runsApprovedScriptOnRealSandbox(String path) throws Exception {
        var settings = new WorkflowCodeWorkerProperties();
        settings.setEnabled(true);
        settings.setEndpoint(System.getenv("ES_SKILL_TEST_ENDPOINT"));
        settings.setApiKeyFile(System.getenv("ES_SKILL_TEST_KEY_FILE"));
        try (var client = new WorkflowCodeWorkerClient(settings)) {
            callback = tools(client);
            assertThat(callback).isNotNull();
            String continuation = admitted(path, true);
            assertThat(json.readTree(resume(continuation))).isEqualTo(json.readTree("""
                    {"status":"SUCCEEDED","untrustedScriptOutput":{"message":"Hello, Ada"}}
                    """));
            assertThat(resume(continuation)).contains("NOT_EXECUTED");
        }
    }
}
