package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;

import com.easyshell.server.common.time.StorageTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiChatContinuationServiceTest {
    private JdbcTemplate jdbc;
    private AiChatContinuationService service;
    private org.springframework.transaction.support.TransactionTemplate transaction;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:continuations-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        db.support.ChatQuestionSchema.DDL.forEach(jdbc::execute);
        db.support.ChatContinuationSchema.DDL.forEach(jdbc::execute);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V1_2_96__chat_continuation_successor.sql"))
                .execute(source);
        jdbc.execute("ALTER TABLE ai_chat_continuation ADD parent_link_required BOOLEAN NOT NULL DEFAULT FALSE");
        jdbc.execute("CREATE TABLE dispatch_confirmation(pending_task_id varchar PRIMARY KEY, submitted_by bigint, "
                + "status varchar, expires_at timestamp)");
        jdbc.execute("CREATE TABLE ai_chat_run_snapshot(session_id varchar, run_id varchar, finished boolean, "
                + "created_at timestamp)");
        var transactions = new DataSourceTransactionManager(source);
        service = new AiChatContinuationService(jdbc, new com.fasterxml.jackson.databind.ObjectMapper(), transactions);
        transaction = new org.springframework.transaction.support.TransactionTemplate(transactions);
    }

    private ContinuationPayload payload() {
        return new ContinuationPayload(ContinuationPayload.CURRENT_VERSION, "ip", "BUILD", "expert",
                "provider", "model", true, "EXECUTE",
                new ContinuationPayload.ScopePayload("GLOBAL", null, List.of(), null, List.of()),
                List.of(), List.of(), List.of(), "call-1", List.of(),
                new ContinuationPayload.LoopPayload(2, 0, 1, "text"),
                new ContinuationPayload.GuardPayload(Map.of(), List.of()), null, null, -1, null, null);
    }

    private String create(String session, String ref) {
        return service.createWaiting(session, 1L, "run-1", "MAIN", "QUESTION", ref, "call-1",
                "askUser", payload(), "fingerprint", StorageTime.now().plusMinutes(10));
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
        for (var ref : List.of("q-old", "q-current", "q-future")) service.markReady(ref, "{}");
        assertThat(service.readyIds(10)).containsExactlyInAnyOrder(legacy, current);
        assertThat(service.payload(service.claimReady(legacy)).turnState()).isNull();
        assertThat(service.payload(service.claimReady(current))).isEqualTo(payload());
        assertThat(service.claimReady(future)).isNull();
        assertThatThrownBy(() -> service.payload(service.find(future))).isInstanceOf(IllegalStateException.class);
        assertThat(service.find(future).payloadJson()).isEqualTo(futureBody);
    }

    @Test void riskSuspensionRequiresTheOwnerAndAPendingUnexpiredConfirmation() {
        jdbc.update("INSERT INTO dispatch_confirmation(pending_task_id,submitted_by,status,expires_at) "
                + "VALUES('task_1',1,'pending',DATEADD('MINUTE',10,CURRENT_TIMESTAMP))");
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(1L, "ip", "chat_1",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Global());

        assertThat(service.pendingDispatch(context, "task_1")).isNotNull();
        assertThat(service.pendingDispatch(new com.easyshell.server.ai.tool.scope.AiToolContext(
                2L, "ip", "chat_1", new com.easyshell.server.ai.tool.scope.AiToolContext.Global()), "task_1"))
                .isNull();
        jdbc.update("UPDATE dispatch_confirmation SET status='approved' WHERE pending_task_id='task_1'");
        assertThat(service.pendingDispatch(context, "task_1")).isNull();
    }

    @Test void waitingDispatchIdSupportsPlainTextAndJsonToolResultsOnlyWhenBackedByOwnedConfirmation() {
        String pendingId = "task_2db013a7858e45e4";
        jdbc.update("INSERT INTO dispatch_confirmation(pending_task_id,submitted_by,status,expires_at) "
                + "VALUES(?,1,'pending',DATEADD('MINUTE',10,CURRENT_TIMESTAMP))", pendingId);
        var owner = new com.easyshell.server.ai.tool.scope.AiToolContext(1L, "ip", "chat_1",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Global());
        var otherUser = new com.easyshell.server.ai.tool.scope.AiToolContext(2L, "ip", "chat_1",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Global());

        String plainTextResult = "脚本包含中/高风险命令，已生成待确认记录。任务ID: " + pendingId
                + "，请在任务中心或对话中确认后再执行。风险说明: 匹配到高危命令";
        String jsonResult = "{\"status\":\"WAITING_CONFIRMATION\",\"confirmationTaskId\":\"" + pendingId + "\"}";

        assertThat(service.isWaitingConfirmation("executeScript", plainTextResult)).isTrue();
        assertThat(service.isWaitingConfirmation("createAndRunTask", plainTextResult)).isTrue();
        assertThat(service.isWaitingConfirmation("executeScript", jsonResult)).isTrue();
        assertThat(service.isWaitingConfirmation("listHosts", plainTextResult)).isFalse();
        assertThat(service.isWaitingConfirmation("executeScript", "普通输出包含 " + pendingId)).isFalse();

        assertThat(service.waitingDispatchId(owner, "executeScript", plainTextResult)).isEqualTo(pendingId);
        assertThat(service.waitingDispatchId(owner, "createAndRunTask", plainTextResult)).isEqualTo(pendingId);
        assertThat(service.waitingDispatchId(owner, "executeScript", jsonResult)).isEqualTo(pendingId);
        assertThat(service.waitingDispatchId(otherUser, "executeScript", plainTextResult)).isNull();
        assertThat(service.waitingDispatchId(owner, "executeScript",
                "已生成待确认记录。任务ID: task_0000000000000000")).isNull();
    }

    @Test void finishedChildMakesTheWaitingParentReadyWithItsResult() {
        String child = service.createWaiting("child", 1L, "run-child", "SUBAGENT", "QUESTION",
                "q1", "call-1", "askUser", payload(), "child-fp",
                StorageTime.now().plusMinutes(10));
        String parent = service.createWaiting("parent", 1L, "run-parent", "MAIN", "QUESTION",
                "child:" + child, "plan-step-1", "delegateTask", payload(), "parent-fp",
                StorageTime.now().plusMinutes(10));
        service.linkParent(child, parent);

        assertThat(service.childFinished(child, "COMPLETED", "child answer")).isEqualTo(parent);

        var row = service.find(parent);
        assertThat(row.state()).isEqualTo("READY");
        assertThat(row.answerJson()).contains("COMPLETED").contains("child answer").contains("\"childSessionId\":\"child\"");
    }

    @Test void finishedChildWakesToolLoopChildWaitParent() {
        String child = service.createWaiting("child-2", 1L, "run-child-2", "SUBAGENT", "RISK_CONFIRMATION",
                "task_2db013a7858e45e4", "call-1", "executeScript", payload(), "child-fp",
                StorageTime.now().plusMinutes(10));
        String parent = service.createWaiting("parent-2", 1L, "run-parent-2", "MAIN", "QUESTION",
                "child:" + child, "call-delegate", "delegateTask", payload(), "parent-fp",
                StorageTime.now().plusMinutes(10));
        service.linkParent(child, parent);

        assertThat(service.childFinished(child, "COMPLETED", "cpu root cause found")).isEqualTo(parent);

        var row = service.find(parent);
        assertThat(row.state()).isEqualTo("READY");
        assertThat(row.answerJson()).contains("child-2").contains("COMPLETED").contains("cpu root cause found");
    }

    @Test void anAnsweredSynchronousChildCanOnlyBeClaimedAfterItsExactParentAttaches() {
        String child = createSynchronousChild("child-q1");
        transaction.executeWithoutResult(tx -> service.markReady("child-q1", "{}"));

        assertThat(service.readyIds(10)).doesNotContain(child);
        assertThat(service.claimReady(child)).isNull();
        assertThat(service.find(child).state()).isEqualTo("READY");

        String parent = create("chat_parent", "child:" + child);
        service.linkParent(child, parent);
        assertThat(service.readyIds(10)).contains(child);
        assertThat(service.claimReady(child).parentContinuationId()).isEqualTo(parent);
    }

    @Test void startupInterruptsAnAnsweredSynchronousChildWhoseParentNeverAttached() {
        String child = createSynchronousChild("child-q1");
        transaction.executeWithoutResult(tx -> service.markReady("child-q1", "{}"));
        String independent = create("independent", "other-q1");
        transaction.executeWithoutResult(tx -> service.markReady("other-q1", "{}"));

        assertThat(service.interruptResuming()).isEqualTo(1);
        assertThat(service.find(child).state()).isEqualTo("INTERRUPTED");
        assertThat(service.find(child).payloadJson()).isNull();
        assertThat(service.readyIds(10)).containsExactly(independent);
    }

    private String createSynchronousChild(String ref) {
        return service.createWaitingWithFingerprint("child", 1L, "run-child", "SUBAGENT", "QUESTION",
                ref, "call-1", "askUser", payload(), new AiChatContinuationService.Fingerprint(null, null, "fp"),
                StorageTime.now().plusMinutes(10), null, true);
    }

    @Test void planDecisionMovesOnlyTheMatchingWaitingRecordToReady() {
        String id = service.createWaiting("chat_1", 1L, "run-1", "PLAN_CONFIRM", "PLAN_CONFIRMATION",
                "plan-1", "", "plan", payload(), "fingerprint",
                StorageTime.now().plusMinutes(10));

        assertThat(service.decidePlan("chat_1", "plan-1", 2L, true)).isNull();
        var ready = service.decidePlan("chat_1", "plan-1", 1L, true);
        assertThat(ready).isNotNull();
        assertThat(service.find(id).state()).isEqualTo("READY");
        assertThat(service.find(id).answerJson()).contains("CONFIRMED");
        assertThat(service.decidePlan("chat_1", "plan-1", 1L, true)).isNull();
    }

    @Test void expiredPlanBecomesReadyForTheModelToRejectIt() {
        String id = service.createWaiting("chat_1", 1L, "run-1", "PLAN_CONFIRM", "PLAN_CONFIRMATION",
                "plan-1", "", "plan", payload(), "fingerprint",
                StorageTime.now().minusSeconds(1));

        assertThat(service.expireDue()).isZero();
        assertThat(service.find(id).state()).isEqualTo("READY");
        assertThat(service.find(id).answerJson()).contains("EXPIRED");
        assertThat(service.find(id).payloadJson()).isNotNull();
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

    @Test void aNewUserMessageCancelsTheWaitingQuestion() {
        insertQuestion("q1", "PENDING");
        String id = create("chat_1", "q1");

        assertThat(service.cancelActiveBySession("chat_1")).containsExactly("q1");
        assertThat(service.find(id).state()).isEqualTo("CANCELLED");
        assertThat(service.find(id).payloadJson()).isNull();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("CANCELLED");
        assertThat(service.cancelActiveBySession("chat_1")).isEmpty();
    }


    @Test void aNewUserMessageCancelsAnInFlightResumeToo() {
        insertQuestion("q1", "PENDING");
        String id = create("chat_1", "q1");
        transaction.executeWithoutResult(status -> service.markReady("q1", "{\"status\":\"ANSWERED\"}"));
        assertThat(service.claimReady(id)).isNotNull();

        assertThat(service.cancelActiveBySession("chat_1")).containsExactly("q1");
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
                        + "request_version,expires_at) VALUES(?,?,?,?,?,?,1,DATEADD('SECOND',300,CURRENT_TIMESTAMP))",
                id, "chat_1", "ASK", "question", "{}", state);
    }
}
