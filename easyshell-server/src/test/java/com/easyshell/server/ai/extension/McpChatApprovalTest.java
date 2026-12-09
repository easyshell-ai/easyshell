package com.easyshell.server.ai.extension;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.service.McpAutoApprovalPreference;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class McpChatApprovalTest {
    private static final String ENDPOINT = "https://status.example/mcp";
    private static final String TOOL = "public_status";
    private static final String DIGEST = "a".repeat(64);
    private static final String SESSION = "chat_mcp";
    private static final String RUN = "run_original";
    private static final String CALL = "model-call";
    private static final AiToolContext ACTOR = new AiToolContext(1L, "ip", SESSION, new AiToolContext.Global());
    private final McpRemoteClient remote = mock(McpRemoteClient.class);
    private final SensitiveDataFilter filter = new SensitiveDataFilter();
    private JdbcTemplate jdbc;
    private ExtensionService extensions;
    private AiChatQuestionService questions;
    private AiChatContinuationService continuations;
    private McpAutoApprovalPreference preference;
    private McpChatTools.Lookup callback;
    private ExtensionService.ChatLookup lookup;
    private String extensionId;

    @BeforeEach void setUp() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        var tx = new DataSourceTransactionManager(source);
        var json = new ObjectMapper();
        var users = mock(LiteUserAccess.class);
        when(users.requireActive(anyLong())).thenAnswer(invocation -> {
            var user = new User();
            user.setId(invocation.getArgument(0));
            user.setUsername("fixture");
            return user;
        });
        var audit = mock(AuditLogService.class);
        preference = new McpAutoApprovalPreference(jdbc, users, audit);
        questions = new AiChatQuestionService(jdbc, json, users, mock(AiSessionAccess.class), audit, filter, tx);
        ReflectionTestUtils.setField(questions, "mcpAutoApproval", preference);
        continuations = new AiChatContinuationService(jdbc, json, tx);
        ReflectionTestUtils.setField(questions, "continuations", continuations);
        extensions = new ExtensionService(jdbc, users, json, audit, remote, tx, ENDPOINT + "|" + TOOL + "|" + DIGEST);
        ReflectionTestUtils.setField(extensions, "mcpAutoApproval", preference);
        when(remote.permitsEndpoint(ENDPOINT)).thenReturn(true);
        when(remote.permitsLookup(ENDPOINT, TOOL, Map.of())).thenReturn(true);
        when(remote.listTools(ENDPOINT)).thenReturn(List.of(new ExtensionService.McpTool(TOOL, "Untrusted description",
                "{\"type\":\"object\",\"properties\":{}}", DIGEST, false)));
        extensionId = extensions.installMcp(1L, new ExtensionService.McpInput("Public status", ENDPOINT)).id();
        extensions.discoverTools(1L, extensionId);
        extensions.grantTool(1L, extensionId, TOOL, DIGEST, true);
        extensions.setEnabled(1L, extensionId, true);
        // Lite may run chat as an account different from the session's historical owner.
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,2,'Public status',0)", SESSION);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,content,
                    content_truncated,events_json,finished) VALUES(?,?,'RUNNING',1,0,'',FALSE,'[]',FALSE)
                """, RUN, SESSION);
        callback = (McpChatTools.Lookup) new McpChatTools(extensions, questions, filter).callbacks(ACTOR)[0];
        lookup = extensions.chatLookups(ACTOR).get(0);
        clearInvocations(remote);
    }

    @Test void onlyTheRequestingAccountCanDecideAndTheResultIsSanitizedAndReused() {
        assertThat(callback.getToolDefinition().description()).doesNotContain("Untrusted description");
        assertThatThrownBy(() -> callback.call("{}")).hasMessage("MCP_DURABLE_APPROVAL_REQUIRED");
        assertThatThrownBy(() -> callback.requestApproval("{\"command\":\"anything\"}", RUN, CALL))
                .hasMessage("MCP_ARGUMENTS_NOT_ALLOWED");
        String questionId = callback.requestApproval("{}", RUN, CALL);
        assertThat(questions.waitingQuestionId(ACTOR, "askUser", "{\"status\":\"WAITING_INPUT\",\"questionId\":\""
                + questionId + "\"}")).isNull();
        assertThatThrownBy(() -> answer(questionId, 1L, "ANSWER", List.of("Approve this one lookup")))
                .hasMessage("QUESTION_RUN_ENDED");
        String continuationId = createContinuation(questionId);
        assertThat(questions.list(SESSION, 2L, false)).isEmpty();
        assertThat(questions.list(SESSION, 1L, false).get(0).requestType()).isEqualTo("MCP_APPROVAL");
        assertThatThrownBy(() -> answer(questionId, 2L, "ANSWER", List.of("Approve this one lookup")))
                .hasMessage("QUESTION_NOT_FOUND");
        assertThatThrownBy(() -> answer(questionId, 1L, "ANSWER", List.of("continue")))
                .hasMessage("MCP_APPROVAL_DECISION_INVALID");
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
        approve(questionId, continuationId);
        // An already admitted historical request can still be consumed.
        jdbc.update("UPDATE ai_chat_continuation SET state='RESUMED',payload_json=NULL WHERE id=?", continuationId);
        when(remote.callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any()))
                .thenReturn("<unsafe> to\u202eken=fixture-secret");
        assertThat(callback.resume(continuationId, "unrelated-call", () -> false)).contains("NOT_EXECUTED");
        assertThat(extensions.resumeChatLookup(new AiToolContext(2L, "ip", SESSION, new AiToolContext.Global()),
                lookup, continuationId, CALL, () -> false, filter)).contains("NOT_EXECUTED");
        String result = callback.resume(continuationId, CALL, () -> false);
        assertThat(result).contains("SUCCEEDED", "untrustedPublicLookupText", "‹unsafe›", "token=***")
                .doesNotContain("fixture-secret", "<unsafe>", "\u202e");
        assertThat(callback.resume(continuationId, CALL, () -> false)).isEqualTo(result);
        verify(remote, times(1)).callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any());
        assertThat(questions.history(SESSION, 2L, false)).isEmpty();
    }

    @Test void declineNeverDispatches() {
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        answer(questionId, 1L, "REJECT", null);
        assertThat(continuations.claimReady(continuationId)).isNotNull();
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("DECLINED");
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void enablingDoesNotApprovePreviouslyStagedRequests() {
        assertThat(preference.enabled(1L)).isFalse();
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        preference.save(1L, true, "ip");
        questions.approvePendingMcpLookups();
        assertThat(questions.list(SESSION, 1L, false)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactly(questionId);
        assertThat(continuations.claimReady(continuationId)).isNull();
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void automaticDecisionUsesTheSameDurableSingleSend() {
        preference.save(1L, true, "ip");
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        questions.approvePendingMcpLookups();
        questions.approvePendingMcpLookups();
        assertThat(continuations.claimReady(continuationId)).isNotNull();
        when(remote.callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any())).thenReturn("Public inventory: 42");
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("SUCCEEDED", "Public inventory: 42");
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("SUCCEEDED");
        verify(remote, times(1)).callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any());
    }

    @Test void disablingAndReenablingInvalidatesAnApprovedButUnsentLookup() {
        preference.save(1L, true, "ip");
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        questions.approvePendingMcpLookups();
        assertThat(continuations.claimReady(continuationId)).isNotNull();
        preference.save(1L, false, "ip");
        preference.save(1L, true, "ip");
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("NOT_EXECUTED");
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void expiryAfterAnApprovalNeverDispatches() {
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        approve(questionId, continuationId);
        var expired = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(10);
        jdbc.update("UPDATE ai_mcp_invocation SET expires_at=? WHERE id=?", expired, questionId);
        jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id=?", expired, questionId);
        jdbc.update("UPDATE ai_chat_continuation SET expires_at=? WHERE id=?", expired, continuationId);
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("EXPIRED");
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void abandonBeforeDispatchAndGrantDriftNeverDispatch() {
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        approve(questionId, continuationId);
        extensions.grantTool(1L, extensionId, TOOL, DIGEST, false);
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("GRANT_CHANGED");
        continuations.cancelActiveBySession(SESSION);
        extensions.grantTool(1L, extensionId, TOOL, DIGEST, true);
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("NOT_EXECUTED");
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void endpointAndRevisionAreFrozenAndScopeNeverWidens() {
        var tools = new McpChatTools(extensions, questions, filter);
        assertThat(tools.callbacks(new AiToolContext(2L, "ip", SESSION, new AiToolContext.Global()))).hasSize(1);
        assertThat(tools.callbacks(ACTOR.withExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN))).isEmpty();
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        approve(questionId, continuationId);
        jdbc.update("UPDATE ai_extension SET source_url='https://other.example/mcp',revision=2 WHERE id=?", extensionId);
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("GRANT_CHANGED");
        jdbc.update("UPDATE ai_extension SET source_url=?,revision=1 WHERE id=?", ENDPOINT, extensionId);
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("GRANT_CHANGED");
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void composerListsAndRegistersOnlyEligibleConnections() {
        var tools = new McpChatTools(extensions, questions, filter);
        assertThat(extensions.chatConnections(1L))
                .containsExactly(new ExtensionService.ChatConnection(extensionId, "Public status"));
        assertThat(tools.callbacks(ACTOR, extensionId)).hasSize(1);
        assertThat(tools.callbacks(ACTOR, "ext_" + "0".repeat(40))).isEmpty();
        extensions.grantTool(1L, extensionId, TOOL, DIGEST, false);
        assertThat(extensions.chatConnections(1L)).isEmpty();
        assertThat(tools.callbacks(ACTOR, extensionId)).isEmpty();
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void concurrentResumeAndAmbiguousTransportFailureNeverResend() throws Exception {
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        approve(questionId, continuationId);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(remote.callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any())).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Lookup was not released");
            throw new IllegalStateException("Untrusted transport details");
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var first = executor.submit(() -> callback.resume(continuationId, CALL, () -> false));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(callback.resume(continuationId, CALL, () -> false)).contains("OUTCOME_UNKNOWN");
            release.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).contains("OUTCOME_UNKNOWN").doesNotContain("transport details");
            assertThat(callback.resume(continuationId, CALL, () -> false)).contains("OUTCOME_UNKNOWN");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
        verify(remote, times(1)).callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any());
    }

    private String createContinuation(String questionId) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                    pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                SELECT ?,session_id,requested_by,run_id,'MAIN','QUESTION',id,?,?,'WAITING','fingerprint',expires_at
                FROM ai_chat_question WHERE id=?
                """, id, CALL, lookup.callbackName(), questionId);
        return id;
    }

    private void approve(String questionId, String continuationId) {
        answer(questionId, 1L, "ANSWER", List.of("Approve this one lookup"));
        assertThat(continuations.claimReady(continuationId)).isNotNull();
    }

    private void answer(String questionId, Long actor, String action, List<String> values) {
        questions.answer(questionId, new AiChatQuestionService.AnswerRequest(action, values, null, 1), actor, "ip");
    }
}
