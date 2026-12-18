package com.easyshell.server.ai.extension;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.service.McpAutoApprovalPreference;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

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
    private static final AiToolContext PLAN = ACTOR.withExecutionMode(ChatExecutionMode.PLAN);
    private final McpRemoteClient remote = mock(McpRemoteClient.class);
    private final SensitiveDataFilter filter = new SensitiveDataFilter();
    private JdbcTemplate jdbc;
    private ExtensionService extensions;
    private AiChatQuestionService questions;
    private AiChatContinuationService continuations;
    private McpAutoApprovalPreference preference;
    private TransactionTemplate transaction;
    private McpChatTools.Lookup callback;
    private ExtensionService.ChatLookup lookup;
    private String extensionId;

    @BeforeEach void setUp() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        var tx = new DataSourceTransactionManager(source);
        transaction = new TransactionTemplate(tx);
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
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role,status) VALUES
                    (1,'operator','unused','USER',1),(2,'owner','unused','USER',1)
                """);
        // Lite may run chat as an account different from the session's historical owner.
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,2,'Public status',0)", SESSION);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,content,
                    content_truncated,events_json,finished) VALUES(?,?,'RUNNING',1,0,'',FALSE,'[]',FALSE)
                """, RUN, SESSION);
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id) VALUES('turn',?,1,'RUNNING',?)",
                SESSION, RUN);
        jdbc.update("INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status) VALUES(?,'turn',?,1,'RUNNING')",
                RUN, SESSION);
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
        assertThat(preference.get(1L, SESSION)).isEqualTo(new McpAutoApprovalPreference.Policy(false, 0));
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        save(true, 0);
        questions.approvePendingMcpLookups();
        assertThat(questions.list(SESSION, 1L, false)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactly(questionId);
        assertThat(continuations.claimReady(continuationId)).isNull();
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void automaticDecisionUsesTheSameDurableSingleSend() {
        save(true, 0);
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        questions.approvePendingMcpLookups();
        questions.approvePendingMcpLookups();
        admitSuccessor(continuationId);
        assertThat(questions.history(SESSION, 1L, false).get(0).automaticallyApproved()).isTrue();
        assertThat(jdbc.queryForList("""
                SELECT source_ref FROM ai_chat_input WHERE session_id=? AND continuation_id=? AND run_id=?
                  AND requested_by IS NULL AND execution_user_id=1 AND input_kind='MCP_AUTO' AND decision='ANSWERED'
                """, String.class, SESSION, continuationId, RUN)).containsExactly(questionId);
        assertThat(jdbc.queryForObject("SELECT answer_json FROM ai_chat_continuation WHERE id=?", String.class, continuationId))
                .doesNotContain("mcpAutoConsent");
        when(remote.callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any())).thenReturn("Public inventory: 42");
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("SUCCEEDED", "Public inventory: 42");
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("SUCCEEDED");
        verify(remote, times(1)).callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any());
    }

    @Test void disablingAndReenablingInvalidatesAnApprovedButUnsentLookup() {
        save(true, 0);
        String questionId = callback.requestApproval("{}", RUN, CALL);
        String continuationId = createContinuation(questionId);
        questions.approvePendingMcpLookups();
        admitSuccessor(continuationId);
        save(false, 1);
        save(true, 2);
        assertThat(callback.resume(continuationId, CALL, () -> false)).contains("NOT_EXECUTED");
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void onlyTheActualOperatorAndSessionCanSupplyConsent() {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('other',1,'Other',0)");
        jdbc.update("""
                INSERT INTO system_config(config_key,config_value,config_group)
                VALUES('ai.external-mcp-consent.user.1',?,'ai-mcp-consent')
                """, UUID.randomUUID().toString());
        preference.save(2L, SESSION, true, 0L, "ip");
        preference.save(1L, "other", true, 0L, "ip");
        assertThat(preference.get(1L, SESSION)).isEqualTo(new McpAutoApprovalPreference.Policy(false, 0));
        String question = callback.requestApproval("{}", RUN, CALL);
        String wait = createContinuation(question);
        assertThat(jdbc.queryForObject("SELECT schema_json FROM ai_chat_question WHERE id=?", String.class, question))
                .doesNotContain("mcpAutoConsent");
        questions.approvePendingMcpLookups();
        assertThat(continuations.claimReady(wait)).isNull();
        assertThat(preference.get(1L, "other").enabled()).isTrue();
        assertThat(preference.get(2L, SESSION).enabled()).isTrue();
    }

    @Test void aLegacyDecisionRemainsHistoricalEvenAfterNewOptIn() {
        String legacy = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO system_config(config_key,config_value,config_group)
                VALUES('ai.external-mcp-consent.user.1',?,'ai-mcp-consent')
                """, legacy);
        String question = callback.requestApproval("{}", RUN, CALL);
        String wait = createContinuation(question);
        jdbc.update("""
                UPDATE ai_chat_question SET state='ANSWERED',resolved_by=1,answer_json=? WHERE id=?
                """, "{\"values\":[\"Approve this one lookup\"],\"text\":\"\",\"mcpAutoConsent\":\"" + legacy + "\"}", question);
        jdbc.update("UPDATE ai_chat_continuation SET state='READY' WHERE id=?", wait);
        admitSuccessor(wait);
        save(true, 0);
        assertThat(questions.history(SESSION, 1L, false).get(0).automaticallyApproved()).isTrue();
        assertThat(callback.resume(wait, CALL, () -> false)).contains("NOT_EXECUTED");
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void oldTabsAndConcurrentFirstWritersCannotRestoreConsent() throws Exception {
        assertThatThrownBy(() -> preference.save(1L, SESSION, true, null, "ip"))
                .hasMessage("MCP_AUTO_APPROVAL_VERSION_REQUIRED");
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var edits = List.of(true, false).stream().map(value -> executor.submit(() -> {
                start.await();
                try {
                    return save(value, 0).version();
                } catch (BusinessException conflict) {
                    assertThat(conflict.getCode()).isEqualTo(409);
                    return -1L;
                }
            })).toList();
            start.countDown();
            assertThat(List.of(edits.get(0).get(10, TimeUnit.SECONDS), edits.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(1L, -1L);
        } finally {
            executor.shutdownNow();
        }
        save(false, 1);
        assertThatThrownBy(() -> save(true, 1)).hasMessage("MCP_AUTO_APPROVAL_VERSION_CONFLICT");
        assertThat(preference.get(1L, SESSION)).isEqualTo(new McpAutoApprovalPreference.Policy(false, 2));
    }

    @Test void automaticDecisionRequiresTheLiveTurnAndTheSameConsentRevision() {
        save(true, 0);
        String question = callback.requestApproval("{}", RUN, CALL);
        String wait = createContinuation(question);
        jdbc.update("UPDATE ai_chat_run_attempt SET status='CANCELLED' WHERE run_id=?", RUN);
        questions.approvePendingMcpLookups();
        assertThat(continuations.claimReady(wait)).isNull();
        jdbc.update("UPDATE ai_chat_run_attempt SET status='SUSPENDED' WHERE run_id=?", RUN);
        save(false, 1);
        save(true, 2);
        questions.approvePendingMcpLookups();
        assertThat(continuations.claimReady(wait)).isNull();
        assertThat(questions.list(SESSION, 1L, false)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactly(question);
    }

    @Test void scansReservationsOpsChildrenReviewsAndArchivedSessionsCannotOptInOrRegisterCallbacks() {
        for (var id : List.of("scan_1", "ops_config_1", "ops_incident_1", "ordinaryName", "reserved", "boundOps",
                "child", "review", "archived")) {
            jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,1,'Other',0)", id);
        }
        for (var id : List.of("scan_1", "ops_config_1", "ops_incident_1")) {
            assertThat(preference.get(1L, id).enabled()).isFalse();
            assertThat(extensions.chatLookups(new AiToolContext(1L, "ip", id, new AiToolContext.Global()))).hasSize(1);
        }
        jdbc.update("""
                INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,active_session_id,
                    submission_key_digest,request_digest,status,request_snapshot_json)
                VALUES('MANUAL',1,'scan_1','scan_1',?,?,'RUNNING','{}')
                """, "b".repeat(64), DIGEST);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status)
                VALUES('ops_config_1',1,1,1,'PENDING')
                """);
        jdbc.update("""
                INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(1,1,1,1,1,'{}','FIRING','ops_incident_1','{}','{}','[]',NOW(),NOW())
                """);
        jdbc.update("""
                INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,submission_key_digest,
                    request_digest,status,request_snapshot_json)
                VALUES('MANUAL',1,'ordinaryName',?,?,'COMPLETED','{}')
                """, DIGEST, DIGEST);
        jdbc.update("""
                INSERT INTO ai_chat_scan_action(action_id,actor_id,submission_digest,step_key,session_id,turn_id,
                    message_id,input_digest,targets_json,investigation_session_id)
                VALUES('action',1,?,'scan',?,'turn',1,?,'[]','reserved')
                """, DIGEST, SESSION, DIGEST);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status)
                VALUES('boundOps',1,1,1,'COMPLETED')
                """);
        jdbc.update("UPDATE ai_chat_session SET parent_session_id=? WHERE id='child'", SESSION);
        jdbc.update("UPDATE ai_chat_session SET review_incident_ref='ops:1' WHERE id='review'");
        jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id='archived'");
        for (var id : List.of("", "missing", "scan_1", "ops_config_1", "ops_incident_1", "ordinaryName", "reserved",
                "boundOps", "child", "review", "archived")) {
            assertThatThrownBy(() -> preference.get(1L, id)).hasMessage("MCP_ORDINARY_SESSION_REQUIRED");
            assertThatThrownBy(() -> preference.save(1L, id, true, 0L, "ip")).hasMessage("MCP_ORDINARY_SESSION_REQUIRED");
            if (!id.isBlank()) {
                assertThat(extensions.chatLookups(new AiToolContext(1L, "ip", id, new AiToolContext.Global()))).isEmpty();
            }
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_mcp_session_consent", Integer.class)).isZero();
    }

    @Test void changingScopeWhileWaitingBlocksRecoveryAndDispatch() {
        save(true, 0);
        String question = callback.requestApproval("{}", RUN, CALL);
        String wait = createContinuation(question);
        jdbc.update("INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status) VALUES(?,1,1,1,'RUNNING')", SESSION);
        questions.approvePendingMcpLookups();
        assertThat(continuations.claimReady(wait)).isNull();
        assertThatThrownBy(() -> answer(question, 1L, "ANSWER", List.of("Approve this one lookup")))
                .hasMessage("MCP_ORDINARY_SESSION_REQUIRED");
        assertThat(extensions.chatLookups(ACTOR)).isEmpty();
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void revokeDuringTransportPreventsTheNextOutboundRequest() {
        save(true, 0);
        String question = callback.requestApproval("{}", RUN, CALL);
        String wait = createContinuation(question);
        questions.approvePendingMcpLookups();
        admitSuccessor(wait);
        when(remote.callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any())).thenAnswer(invocation -> {
            BooleanSupplier gate = invocation.getArgument(3);
            assertThat(gate.getAsBoolean()).isTrue();
            save(false, 1);
            save(true, 2);
            assertThat(gate.getAsBoolean()).isFalse();
            throw new BusinessException(409, "MCP_APPROVAL_NO_LONGER_ACTIVE");
        });
        assertThat(callback.resume(wait, CALL, () -> false)).contains("OUTCOME_UNKNOWN");
        assertThat(callback.resume(wait, CALL, () -> false)).contains("OUTCOME_UNKNOWN");
        verify(remote, times(1)).callFixedLookup(eq(ENDPOINT), eq(TOOL), eq(DIGEST), any());
    }

    @Test void disablingAnOperatorBetweenDecisionAndResumeBlocksTheLookup() {
        save(true, 0);
        String question = callback.requestApproval("{}", RUN, CALL);
        String wait = createContinuation(question);
        questions.approvePendingMcpLookups();
        admitSuccessor(wait);
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=1");
        assertThat(callback.resume(wait, CALL, () -> false)).contains("GRANT_CHANGED");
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
        // A restart may interrupt the claimed approval; an ordinary new message cannot cancel it.
        assertThat(continuations.interruptResuming()).isOne();
        assertThat(continuations.find(continuationId).state()).isEqualTo("INTERRUPTED");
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

    @Test void localCatalogAndComposerIncludeReviewedToolsBeyondBothFormerLimits() {
        String otherEndpoint = "https://other.example/mcp";
        String otherId = extensions.installMcp(1L, new ExtensionService.McpInput("Second status", otherEndpoint)).id();
        extensions.setEnabled(1L, otherId, true);
        var approvals = new ArrayList<>(List.of(ENDPOINT + "|" + TOOL + "|" + DIGEST,
                otherEndpoint + "|" + TOOL + "|" + DIGEST));
        var grants = new ArrayList<Object[]>();
        // The first connection has 200 grants, including 13 reviewed tools. The second shares a tool name.
        for (int index = 1; index < 200; index++) {
            String name = "local_" + index;
            grants.add(new Object[]{extensionId, name, DIGEST});
            if (index <= 12) approvals.add(ENDPOINT + "|" + name + "|" + DIGEST);
        }
        grants.add(new Object[]{otherId, TOOL, DIGEST});
        jdbc.batchUpdate("""
                INSERT INTO ai_mcp_tool_grant(extension_id,tool_name,definition_digest,description,input_schema,enabled)
                VALUES(?,?,?,'Untrusted description','{"type":"object"}',TRUE)
                """, grants);
        var service = new ExtensionService(jdbc, mock(LiteUserAccess.class), new ObjectMapper(), mock(AuditLogService.class),
                remote, transaction.getTransactionManager(), String.join(",", approvals));
        ReflectionTestUtils.setField(service, "mcpAutoApproval", preference);
        when(remote.permitsLookup(anyString(), anyString(), eq(Map.of()))).thenReturn(true);
        var tools = new McpChatTools(service, questions, filter);
        var other = new ExtensionService.ChatLookup(otherId, TOOL, otherEndpoint, 1, DIGEST);
        for (var context : List.of(PLAN, ACTOR)) {
            var all = tools.catalog(context, null);
            assertThat(all).hasSize(14).noneMatch(McpChatTools.Lookup::selected)
                    .extracting(entry -> entry.getToolDefinition().name()).doesNotHaveDuplicates()
                    .contains(lookup.callbackName(), other.callbackName());
            assertThat(tools.catalog(context, extensionId)).hasSize(13)
                    .allMatch(entry -> entry.selected() && extensionId.equals(entry.connectionId()));
            assertThat(tools.catalog(context, otherId)).singleElement().satisfies(entry -> {
                assertThat(entry.connectionId()).isEqualTo(otherId);
                assertThat(entry.selected()).isTrue();
                assertThat(entry.getToolDefinition().name()).isEqualTo(other.callbackName());
                assertThat(entry.getToolDefinition().description()).doesNotContain("Untrusted description");
            });
            assertThat(tools.catalog(context, otherId + " ")).isEmpty();
            assertThat(tools.catalog(context, "")).isEmpty();
        }
        assertThat(service.chatConnections(1L)).extracting(ExtensionService.ChatConnection::id)
                .containsExactly(extensionId, otherId);
        verify(remote, atLeastOnce()).permitsLookup(anyString(), anyString(), eq(Map.of()));
        verifyNoMoreInteractions(remote);
    }

    @Test void onlyAnExactBuildSelectionCanStageOrConsumeACatalogApproval() {
        var tools = new McpChatTools(extensions, questions, filter);
        var selected = tools.catalog(ACTOR, extensionId)[0];
        var denied = List.of(tools.catalog(ACTOR, null)[0], tools.catalog(PLAN, null)[0], tools.catalog(PLAN, extensionId)[0]);
        assertThat(selected.selected()).isTrue();
        assertThat(denied).extracting(McpChatTools.Lookup::selected).containsExactly(false, false, true);
        for (var entry : denied) {
            assertThat(entry.getToolDefinition().name()).isEqualTo(selected.getToolDefinition().name());
            assertThatThrownBy(() -> entry.call("{}")).hasMessage("MCP_DURABLE_APPROVAL_REQUIRED");
            assertThatThrownBy(() -> entry.requestApproval("{}", RUN, CALL)).isInstanceOfSatisfying(
                    BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(403));
        }
        assertThatThrownBy(() -> questions.requestMcpApproval(PLAN, RUN, CALL, lookup, extensions))
                .hasMessage("MCP_GRANT_CHANGED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_mcp_invocation", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_question", Integer.class)).isZero();

        String questionId = selected.requestApproval("{}", RUN, CALL);
        String wait = createContinuation(questionId);
        approve(questionId, wait);
        for (var entry : denied) {
            assertThat(entry.resume(wait, CALL, () -> false)).contains("NOT_EXECUTED");
        }
        assertThat(extensions.resumeChatLookup(PLAN, lookup, wait, CALL, () -> false, filter)).contains("NOT_EXECUTED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_mcp_invocation WHERE id=?", String.class, questionId))
                .isEqualTo("PENDING");
        extensions.grantTool(1L, extensionId, TOOL, DIGEST, false);
        assertThat(selected.resume(wait, CALL, () -> false)).contains("GRANT_CHANGED");
        verify(remote, never()).callFixedLookup(anyString(), anyString(), anyString(), any());
    }

    @Test void catalogChecksSessionAndGrantAgainWithoutSyncingLocalMetadata() {
        var tools = new McpChatTools(extensions, questions, filter);
        var selected = tools.catalog(ACTOR, extensionId)[0];
        jdbc.update("UPDATE ai_mcp_tool_grant SET input_schema=? WHERE extension_id=?",
                "{\"type\":\"object\",\"required\":[\"id\"]}", extensionId);
        assertThat(tools.catalog(PLAN, null)).isEmpty();
        assertThat(extensions.chatConnections(1L)).isEmpty();
        assertThatThrownBy(() -> selected.requestApproval("{}", RUN, CALL)).hasMessage("MCP_GRANT_CHANGED");
        jdbc.update("UPDATE ai_mcp_tool_grant SET input_schema=? WHERE extension_id=?", "{\"type\":\"object\"}", extensionId);
        assertThat(tools.catalog(PLAN, null)).hasSize(1);
        jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id=?", SESSION);
        assertThat(tools.catalog(PLAN, null)).isEmpty();
        assertThat(tools.catalog(ACTOR, extensionId)).isEmpty();
        verify(remote, atLeastOnce()).permitsLookup(ENDPOINT, TOOL, Map.of());
        verifyNoMoreInteractions(remote);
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
        jdbc.update("UPDATE ai_chat_turn SET status='WAITING_QUESTION',question_id=? WHERE id='turn'", questionId);
        jdbc.update("UPDATE ai_chat_run_attempt SET status='SUSPENDED' WHERE run_id=?", RUN);
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='WAITING_INPUT',finished=TRUE WHERE run_id=?", RUN);
        return id;
    }

    private McpAutoApprovalPreference.Policy save(boolean enabled, long version) {
        return transaction.execute(status -> preference.save(1L, SESSION, enabled, version, "ip"));
    }

    private void admitSuccessor(String id) {
        assertThat(continuations.claimReady(id)).isNotNull();
        jdbc.update("UPDATE ai_chat_continuation SET state='RESUMED',successor_run_id='next' WHERE id=?", id);
        jdbc.update("UPDATE ai_chat_turn SET status='RUNNING',question_id=NULL,active_run_id='next' WHERE id='turn'");
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES('next','turn',?,2,'RUNNING')
                """, SESSION);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,content,
                    content_truncated,events_json,finished) VALUES('next',?,'RUNNING',1,0,'',FALSE,'[]',FALSE)
                """, SESSION);
    }

    private void approve(String questionId, String continuationId) {
        answer(questionId, 1L, "ANSWER", List.of("Approve this one lookup"));
        assertThat(continuations.claimReady(continuationId)).isNotNull();
    }

    private void answer(String questionId, Long actor, String action, List<String> values) {
        questions.answer(questionId, new AiChatQuestionService.AnswerRequest(action, values, null, 1), actor, "ip");
    }
}
