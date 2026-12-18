package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;

import com.easyshell.server.common.time.StorageTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AiChatContinuationServiceTest {
    private JdbcTemplate jdbc;
    private AiChatContinuationService service;
    private org.springframework.transaction.support.TransactionTemplate transaction;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,parent_session_id,title,message_count) VALUES
                ('parent',1,NULL,'root',0),('child',1,'parent','worker',0),
                ('parent-2',1,NULL,'root',0),('child-2',1,'parent-2','worker',0)
                """);
        var transactions = new DataSourceTransactionManager(source);
        service = new AiChatContinuationService(jdbc, new com.fasterxml.jackson.databind.ObjectMapper(), transactions);
        transaction = new org.springframework.transaction.support.TransactionTemplate(transactions);
    }

    @AfterEach void close() {
        jdbc.execute("SHUTDOWN");
    }

    private ContinuationPayload payload() {
        return QuestionWaitFixture.ask("call-1");
    }

    private String create(String session, String ref) {
        return service.createWaiting(session, 1L, "run-1", "MAIN", "QUESTION", ref, "call-1",
                "askUser", payload(), "fingerprint", StorageTime.now().plusMinutes(10));
    }

    @Test void questionPublicationAndRecoveryBothRequireTheExactPendingIdentity() {
        assertThatThrownBy(() -> service.createWaiting("parent", 1L, "run-1", "MAIN", "QUESTION", "q1",
                "call-1", "mcpLookup_other", payload(), "fp", StorageTime.now().plusMinutes(5)))
                .isInstanceOf(BusinessException.class);
        assertThat(service.findActiveBySession("parent")).isNull();
        var id = create("parent", "q1");
        jdbc.update("UPDATE ai_chat_continuation SET pending_tool_call_id='CALL-1' WHERE id=?", id);
        assertThatThrownBy(() -> service.payload(service.find(id))).isInstanceOf(IllegalStateException.class);
        assertThat(service.find(id).successorRunId()).isNull();
    }

    @Test void recoveryReadsLegacyPayloadsButLeavesFutureVersionsUnclaimedAndIntact() {
        var legacy = create("old", "q-old");
        var current = create("current", "q-current");
        var future = create("future", "q-future");
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode envelope = json.valueToTree(payload());
        jdbc.update("UPDATE ai_chat_continuation SET payload_version=?,payload_json=? WHERE id=?",
                1, envelope.put("payloadVersion", 1).toString(), legacy);
        String futureBody = envelope.put("payloadVersion", 99).put("newField", "unknown").toString();
        jdbc.update("UPDATE ai_chat_continuation SET payload_version=?,payload_json=? WHERE id=?",
                99, futureBody, future);
        for (var ref : List.of("q-old", "q-current")) service.markReady(ref, "{}");
        var before = service.find(future);
        assertThat(service.markReady("q-future", "{}")).isNull();
        service.markExpiredByWaitRef("q-future");
        assertThat(service.find(future)).isEqualTo(before);
        jdbc.update("UPDATE ai_chat_continuation SET state='READY',answer_json='{}' WHERE id=?", future);
        assertThat(service.readyIds(10)).containsExactlyInAnyOrder(legacy, current);
        assertThat(service.payload(service.claimReady(legacy)).turnState()).isNull();
        assertThat(service.payload(service.claimReady(current))).isEqualTo(payload());
        assertThat(service.claimReady(future)).isNull();
        assertThatThrownBy(() -> service.payload(service.find(future))).isInstanceOf(IllegalStateException.class);
        assertThat(service.find(future).payloadJson()).isEqualTo(futureBody);
    }

    @Test void unavailableSessionsCannotMonopolizeEveryReadyRetryBatch() {
        var chat = mock(AiChatService.class);
        var resumer = new ContinuationResumer(service, chat);
        var captured = new java.util.ArrayList<String>();
        when(chat.resumeChatRun(any(AiChatContinuationService.Row.class))).thenAnswer(call -> {
            var claim = call.getArgument(0, AiChatContinuationService.Row.class);
            if (!claim.sessionId().equals("available")) throw new ChatTurnService.SupersededResume();
            assertThat(service.bindSuccessor(claim, "successor")).isTrue();
            captured.add(claim.id());
            return "successor";
        });
        for (int i = 0; i < 50; i++) {
            create("busy-" + i, "ref-" + i);
            service.markReady("ref-" + i, "{}");
        }
        jdbc.update("UPDATE ai_chat_continuation SET created_at=?", StorageTime.now().minusDays(1));
        String available = create("available", "new-ref");
        QuestionWaitFixture.decide(jdbc, service, "new-ref", "ANSWERED");
        resumer.onStartup();
        resumer.retryReady();
        resumer.retryReady();
        assertThat(captured).containsExactly(available);
        assertThat(service.readyIds(100)).hasSize(50);
        assertThat(service.find(available).successorRunId()).isEqualTo("successor");
    }

    @Test void riskSuspensionTakesTheDeadlineAndFullWidthOwnerFromTheLockedConfirmation() {
        long actor = 4_294_967_297L;
        jdbc.update("UPDATE ai_chat_session SET user_id=? WHERE id='parent'", actor);
        ApprovalWaitFixture.pending(jdbc, "task", actor);
        var invocation = ApprovalWaitFixture.bind(jdbc, "task", actor, "parent", "run");
        var expiry = jdbc.queryForObject("SELECT expires_at FROM dispatch_confirmation WHERE pending_task_id='task'",
                java.time.LocalDateTime.class);
        String id = service.createWaiting("parent", actor, "run", "MAIN", "RISK_CONFIRMATION", "task",
                "call", "executeScript", ApprovalWaitFixture.payload("call", invocation), "fp", expiry.plusDays(1));
        var row = service.find(id);
        assertThat(row.state()).isEqualTo("WAITING");
        assertThat(row.userId()).isEqualTo(actor);
        assertThat(row.expiresAt()).isEqualTo(expiry);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "MISSING", "INVOCATION", "RUN", "SESSION", "OWNER", "TASK", "TOOL", "CALL", "DEADLINE"})
    void riskPublicationRequiresAnExactLiveBinding(String mismatch) {
        ApprovalWaitFixture.pending(jdbc, "task", 1L);
        var invocation = ApprovalWaitFixture.bind(jdbc, "task", 1L, "parent", "run");
        switch (mismatch) {
            case "TOOL" -> jdbc.update("UPDATE ai_chat_shell_invocation SET tool_name='createAndRunTask'");
            case "DEADLINE" -> jdbc.update("UPDATE dispatch_confirmation SET expires_at=?", StorageTime.now().minusMinutes(1));
        }
        var data = ApprovalWaitFixture.payload("call", switch (mismatch) {
            case "MISSING" -> null;
            case "INVOCATION" -> "other";
            default -> invocation;
        });
        assertThatThrownBy(() -> service.createWaiting("SESSION".equals(mismatch) ? "parent-2" : "parent",
                "OWNER".equals(mismatch) ? 2L : 1L, "RUN".equals(mismatch) ? "other" : "run",
                "MAIN", "RISK_CONFIRMATION", "TASK".equals(mismatch) ? "other" : "task",
                "CALL".equals(mismatch) ? "other" : "call", "executeScript", data, "fp", StorageTime.now().plusHours(1)))
                .isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_continuation", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_input", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM dispatch_confirmation", String.class)).isEqualTo("pending");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "1,WAITING,PLAN_CONFIRM,PLAN_CONFIRMATION,plan,false",
            "2,READY,MAIN,QUESTION,delegateTask,false",
            "1,RESUMING,SUBAGENT,QUESTION,askUser,true",
            "2,WAITING,SUBAGENT,QUESTION,askUser,true",
            "2,READY,MAIN,QUESTION,askUser,false"
    })
    void startupRetiresOnlyTheOldPlanWithoutResumingOrInventingAnAnswer(
            int version, String state, String loop, String kind, String tool, boolean required) {
        String id = create("chat_1", "q1");
        insertQuestion("q1", "PENDING");
        jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id='q1'", service.find(id).expiresAt());
        var ordinary = create("chat_2", "q2");
        var before = service.find(ordinary);
        String payload = "MAIN".equals(loop) && "askUser".equals(tool) ? "{\"plan\":{\"steps\":[]}}" : "{}";
        jdbc.update("""
                UPDATE ai_chat_continuation SET state=?,loop_kind=?,wait_kind=?,pending_tool_name=?,
                    parent_link_required=?,payload_version=?,payload_json=? WHERE id=?
                """, state, loop, kind, tool, required, version, payload, id);
        assertThat(service.claimReady(id)).isNull();
        assertThat(service.interruptResuming()).isOne();
        assertThat(service.interruptResuming()).isZero();
        var retired = service.find(id);
        assertThat(retired.state()).isEqualTo("INTERRUPTED");
        assertThat(retired.answerJson()).isNull();
        assertThat(retired.successorRunId()).isNull();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("askUser".equals(tool) ? "CANCELLED" : "PENDING");
        assertThat(service.find(ordinary)).isEqualTo(before);
        assertThat(service.claimReady(id)).isNull();
        assertThat(service.markReady("q1", "{}")).isNull();
    }

    @Test void onlyOneConcurrentClaimMovesReadyToResuming() {
        insertQuestion("q1", "PENDING");
        String id = create("chat_1", "q1");
        AiChatContinuationService.Ready ready = transaction.execute(
                status -> service.markReady("q1", "{\"status\":\"ANSWERED\"}"));
        assertThat(ready).isNotNull();
        assertThat(service.find(id).state()).isEqualTo("READY");

        assertThat(service.claimReady(id)).isNotNull();
        assertThat(service.claimReady(id)).isNull();
        assertThat(service.find(id).state()).isEqualTo("RESUMING");
    }

    @Test void lostClaimCommitAcknowledgementRequeuesOnlyItsUnstartedVersion() {
        String id = create("chat_1", "q1");
        transaction.executeWithoutResult(status -> service.markReady("q1", "{}"));
        long readyVersion = service.find(id).version();
        var failCommit = new AtomicBoolean(true);
        var manager = new DataSourceTransactionManager(jdbc.getDataSource()) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                super.doCommit(status);
                if (failCommit.getAndSet(false)) throw new TransactionSystemException("lost claim acknowledgement");
            }
        };
        var claimant = new AiChatContinuationService(jdbc, new com.fasterxml.jackson.databind.ObjectMapper(), manager);

        assertThatThrownBy(() -> claimant.claimReady(id)).hasMessageContaining("lost claim acknowledgement");
        var recovered = service.find(id);
        assertThat(recovered.state()).isEqualTo("READY");
        assertThat(recovered.successorRunId()).isNull();
        assertThat(recovered.version()).isEqualTo(readyVersion + 2);
        var next = service.claimReady(id);
        assertThat(next.version()).isEqualTo(readyVersion + 3);

        // A failed commit that did not update anything cannot restore another owner's claim.
        failCommit.set(true);
        assertThatThrownBy(() -> claimant.claimReady(id)).hasMessageContaining("lost claim acknowledgement");
        assertThat(service.find(id)).isEqualTo(next);
    }

    @Test void resumingIsInterruptedAtStartupAndPayloadIsCleared() {
        String id = create("chat_1", "q1");
        transaction.executeWithoutResult(status -> service.markReady("q1", "{}"));
        service.claimReady(id);

        assertThat(service.interruptResuming()).isEqualTo(1);
        var row = service.find(id);
        assertThat(row.state()).isEqualTo("INTERRUPTED");
        assertThat(row.payloadJson()).isNull();
        assertThat(service.claimReady(id)).isNull();
    }

    @Test void expiryMarksBothRecordsAndClearsThePayload() {
        insertQuestion("q1", "PENDING");
        String id = service.createWaiting("chat_1", 1L, "run-1", "MAIN", "QUESTION", "q1",
                "call-1", "askUser", payload(), "fingerprint",
                StorageTime.now().minusSeconds(5));

        assertThat(service.expireDue()).isEqualTo(1);
        assertThat(service.find(id).state()).isEqualTo("EXPIRED");
        assertThat(service.find(id).payloadJson()).isNull();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("EXPIRED");
    }

    @Test void questionExpiryDoesNotInvalidateAnAlreadyRecordedAnswer() {
        String id = create("chat_1", "q1");
        transaction.executeWithoutResult(tx -> service.markReady("q1", "{\"status\":\"ANSWERED\"}"));
        var claim = service.claimReady(id);

        service.markExpiredByWaitRef("q1");

        var current = service.find(id);
        assertThat(current.state()).isEqualTo("RESUMING");
        assertThat(current.version()).isEqualTo(claim.version());
        assertThat(current.answerJson()).contains("ANSWERED");
        assertThat(current.payloadJson()).isNotNull();
    }

    @Test void terminalExpiryClearsOnlyTheWaitingQuestion() {
        insertQuestion("q1", "PENDING");
        String id = create("chat_1", "q1");

        service.markExpiredByWaitRef("q1");
        assertThat(service.find(id).state()).isEqualTo("EXPIRED");
        assertThat(service.find(id).payloadJson()).isNull();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("EXPIRED");
        service.markExpiredByWaitRef("q1");
        assertThat(service.find(id).version()).isEqualTo(2);
    }


    @Test void onlyTheExactResumerCanCancelItsInFlightClaim() {
        insertQuestion("q1", "PENDING");
        String id = create("chat_1", "q1");
        transaction.executeWithoutResult(status -> service.markReady("q1", "{\"status\":\"ANSWERED\"}"));
        var stale = service.claimReady(id);
        assertThat(service.revertToReady(stale)).isTrue();
        var current = service.claimReady(id);
        service.cancelClaim(stale);
        assertThat(service.find(id).state()).isEqualTo("RESUMING");
        service.cancelClaim(current);
        assertThat(service.find(id).state()).isEqualTo("CANCELLED");
    }

    @Test void fingerprintChangesWhenToolsOrTheAgentDefinitionChange() {
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(1L, "ip", "chat_1",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Global());
        String base = service.fingerprint(context, "expert", "agent-1",
                List.of("askUser", "listHosts"), "provider", "model");
        String same = service.fingerprint(context, "expert", "agent-1",
                List.of("listHosts", "askUser"), "provider", "model");
        String fewerTools = service.fingerprint(context, "expert", "agent-1",
                List.of("askUser"), "provider", "model");
        String changedAgent = service.fingerprint(context, "expert", "agent-2",
                List.of("askUser", "listHosts"), "provider", "model");

        assertThat(same).isEqualTo(base);
        assertThat(fewerTools).isNotEqualTo(base);
        assertThat(changedAgent).isNotEqualTo(base);
    }

    @Test void runtimeToolAndAgentDriftKeepsTheAuthorizationDigestStable() {
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(1L, "ip", "chat_1",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Global());
        var base = service.fingerprintParts(context, "expert", "agent-1",
                List.of("askUser", "listHosts"), "provider", "model");
        var toolsChanged = service.fingerprintParts(context, "expert", "agent-1",
                List.of("askUser"), "provider", "model");
        var agentChanged = service.fingerprintParts(context, "expert", "agent-2",
                List.of("askUser", "listHosts"), "provider", "model");

        assertThat(toolsChanged.authorizationDigest()).isEqualTo(base.authorizationDigest());
        assertThat(agentChanged.authorizationDigest()).isEqualTo(base.authorizationDigest());
        assertThat(toolsChanged.runtimeDigest()).isNotEqualTo(base.runtimeDigest());
        assertThat(agentChanged.runtimeDigest()).isNotEqualTo(base.runtimeDigest());
        assertThat(toolsChanged.combined()).isNotEqualTo(base.combined());
    }

    @Test void sessionCannotHaveTwoActiveWaitRecords() {
        create("chat_1", "q1");
        assertThatThrownBy(() -> create("chat_1", "q2")).hasMessage("SESSION_ALREADY_WAITING");
    }

    @Test void terminalStateCannotBeResumed() {
        String id = create("chat_1", "q1");
        transaction.executeWithoutResult(status -> service.markReady("q1", "{}"));
        service.markStale(service.claimReady(id));
        assertThat(service.find(id).state()).isEqualTo("STALE");
        assertThat(service.claimReady(id)).isNull();
    }

    private void insertQuestion(String id, String state) {
        jdbc.update("INSERT INTO ai_chat_question(id,session_id,request_type,question_text,schema_json,state,"
                        + "request_version,run_id,expires_at) VALUES(?,?,?,?,?,?,1,'run-1',DATEADD('SECOND',300,CURRENT_TIMESTAMP))",
                id, "chat_1", "ASK", "question", "{}", state);
    }
}
