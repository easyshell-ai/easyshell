package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ShellInvocationServiceTest {
    private final AiToolContext context = new AiToolContext(1L, "ip", "chat-one", new AiToolContext.Global());
    private final AiSessionAccess sessions = mock(AiSessionAccess.class);
    private JdbcTemplate jdbc;
    private ShellInvocationService service;
    private AiChatContinuationService continuations;
    private TransactionTemplate transaction;

    @BeforeEach void database() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"),
                "sa", "");
        jdbc = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        service = new ShellInvocationService(jdbc, sessions, new ObjectMapper(), new SensitiveDataFilter());
        continuations = new AiChatContinuationService(jdbc, new ObjectMapper(), transaction.getTransactionManager());
        jdbc.update("INSERT INTO ai_chat_session (id,user_id,title,message_count) "
                + "VALUES ('chat-one',1,'one',0),('chat-two',1,'two',0)");
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot
                   (run_id,session_id,status,oldest_sequence,latest_sequence,content,content_truncated,events_json,finished)
                VALUES ('run-one','chat-one','RUNNING',1,0,'',FALSE,'[]',FALSE)
                """);
    }

    @Test void sameNameCallsKeepTheirOwnTaskAndMessageAndRequireTheActor() {
        service.recordCall(context, "run-one", "stream-1", "executeScript",
                "{\"scriptContent\":\"printf first; token=must-mask\"}");
        service.recordCall(context, "run-one", "stream-2", "executeScript",
                "{\"scriptContent\":\"printf second\"}");
        jdbc.update("INSERT INTO ai_chat_message (id,session_id,role,content) VALUES (1000,'chat-one','assistant','done')");
        service.bindAssistantMessage(context.sessionId(), 1000L, List.of(AiChatSegmentVO.builder()
                .kind("tool").toolName("executeScript").toolCallId("stream-1").build()));

        transaction.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO task (id,name,status,timeout_seconds,created_by) VALUES ('task-real','real',2,600,1)");
            bindTask("stream-1", "task-real", false);
        });

        var results = service.list("chat-one", 1L);
        assertThat(results).extracting(ShellInvocationService.InvocationView::invocationId)
                .containsExactly("stream-1", "stream-2");
        var first = results.get(0);
        assertThat(first.assistantMessageId()).isEqualTo(1000L);
        assertThat(first.command()).contains("token=***").doesNotContain("must-mask");
        assertThat(first.dispatchedTaskId()).isEqualTo("task-real");
        assertThat(first.executionStatus()).isEqualTo("SUCCESS");
        assertThat(first.receiptAvailable()).isFalse();

        assertThat(results.get(1).dispatchedTaskId()).isNull();
        assertThat(results.get(1).executionStatus()).isEqualTo("PENDING");
        jdbc.update("UPDATE ai_chat_run_snapshot SET finished=TRUE WHERE run_id='run-one'");
        assertThat(service.list("chat-one", 1L).get(1).executionStatus()).isEqualTo("UNKNOWN");
        assertThat(service.list("chat-one", 2L)).isEmpty();
        assertThat(service.list("chat-two", 1L)).isEmpty();
        when(sessions.requireReadable("missing", 1L)).thenThrow(new BusinessException(404, "Session not found"));
        assertThatThrownBy(() -> service.list("missing", 1L)).isInstanceOf(BusinessException.class);
    }

    @Test void taskBindingRollsBackWithTheTaskAndCannotBeRebound() {
        service.recordCall(context, "run-one", "stream-1", "executeScript", "{\"scriptContent\":\"printf test\"}");
        transaction.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO task (id,name,status,timeout_seconds,created_by) VALUES ('task-rolled-back','test',0,600,1)");
            bindTask("stream-1", "task-rolled-back", false);
            status.setRollbackOnly();
        });
        assertThat(service.list("chat-one", 1L).get(0).dispatchedTaskId()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM task WHERE id='task-rolled-back'", Integer.class)).isZero();

        transaction.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO task (id,name,status,timeout_seconds,created_by) VALUES ('task-real','test',0,600,1)");
            bindTask("stream-1", "task-real", false);
        });
        assertThatThrownBy(() -> bindTask("stream-1", "task-foreign", false)).isInstanceOf(IllegalStateException.class);
        assertThat(service.list("chat-one", 1L).get(0).dispatchedTaskId()).isEqualTo("task-real");
    }

    @Test void approvalCommittedBeforeSuspensionSeedsTheExactContinuationReady() {
        var expiry = stageApprovedIntent();
        assertThat(continuations.markRiskReady("pending-one", "{}", 1L, AiChatContinuationService.RiskDecision.ONCE)).isNull();
        assertThatThrownBy(() -> continuations.createWaitingWithFingerprint(context.sessionId(), context.userId(),
                "other-run", "MAIN", "RISK_CONFIRMATION", "pending-one", "provider-1", "executeScript",
                payload("stream-1"), null, expiry)).isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        String id = continuations.createWaitingWithFingerprint(context.sessionId(), context.userId(), "run-one", "MAIN",
                "RISK_CONFIRMATION", "pending-one", "provider-1", "executeScript", payload("stream-1"), null, expiry);
        var row = continuations.find(id);
        assertThat(row.state()).isEqualTo(AiChatContinuationService.READY);
        assertThat(row.suspendedRunId()).isEqualTo("run-one");
        assertThat(row.answerJson()).contains("\"status\":\"DISPATCHED\"", "\"taskId\":\"real-one\"");
        assertThat(continuations.payload(row).pendingInvocationId()).isEqualTo("stream-1");
        assertThat(continuations.readyIds(50)).containsExactly(id);
        assertThat(jdbc.queryForList("""
                SELECT c.id FROM ai_chat_input i JOIN ai_chat_continuation c ON c.wait_ref=i.source_ref
                    AND c.session_id=i.session_id AND c.suspended_run_id=i.run_id AND c.user_id=i.execution_user_id
                WHERE i.input_kind='APPROVAL' AND i.decision='ONCE' AND i.requested_by=1 AND i.continuation_id IS NULL
                """, String.class)).containsExactly(id);

        var view = service.list(context.sessionId(), context.userId()).get(0);
        assertThat(view.approvalStatus()).isEqualTo("approved");
        assertThat(view.dispatchedTaskId()).isEqualTo("real-one");
        assertThat(view.executionStatus()).isEqualTo("RUNNING");
    }

    @Test void asynchronouslyDelegatedApprovalResumesOnlyItsOwnInvocationOnce() {
        jdbc.update("UPDATE ai_chat_session SET parent_session_id='chat-two' WHERE id='chat-one'");
        var expiry = stageApprovedIntent();
        String id = continuations.createWaitingWithFingerprint(context.sessionId(), context.userId(), "run-one", "SUBAGENT",
                "RISK_CONFIRMATION", "pending-one", "provider-1", "executeScript", payload("stream-1"), null,
                expiry);
        assertThat(continuations.find(id).suspendedRunId()).isEqualTo("run-one");
        assertThat(continuations.find(id).state()).isEqualTo(AiChatContinuationService.READY);
        assertThat(continuations.readyIds(50)).containsExactly(id);
        var claimed = continuations.claimReady(id);
        assertThat(claimed.parentContinuationId()).isNull();
        assertThat(claimed.answerJson()).contains("\"taskId\":\"real-one\"");
        assertThat(continuations.claimReady(id)).isNull();
    }

    private LocalDateTime stageApprovedIntent() {
        service.recordCall(context, "run-one", "stream-1", "executeScript", "{\"scriptContent\":\"printf test\"}");
        var expiry = LocalDateTime.now().plusMinutes(15);
        transaction.executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO task (id,name,status,timeout_seconds,created_by)
                    VALUES ('pending-one','approval',0,600,1),('real-one','script',1,600,1)
                    """);
            jdbc.update("""
                    INSERT INTO dispatch_confirmation
                       (id,pending_task_id,submitted_by,submitted_username,source,script_type,final_script,
                        targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,
                        created_at,expires_at,decided_at,consumed_at,dispatched_task_id)
                    VALUES ('approval-one','pending-one',1,'actor','ai_auto','shell','printf test',
                        '[]','printf test',600,'fixture','MEDIUM','approved',
                        CURRENT_TIMESTAMP,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'real-one')
                    """, expiry);
            bindTask("stream-1", "pending-one", true);
        });
        return expiry;
    }

    private ContinuationPayload payload(String invocationId) {
        return ApprovalWaitFixture.payload("provider-1", invocationId);
    }

    private void bindTask(String invocationId, String taskId, boolean approval) {
        var source = DispatchSource.chatSession(context.sessionId(), context.sourceIp());
        var provenance = new DispatchProvenance(1, DispatchProvenance.Mode.GLOBAL, context.userId(),
                source, context.sessionId(), null, null, null, null, 0, 0, null);
        ServerToolInvocation.call(invocationId, context, "executeScript", () -> {
            service.bindTask(provenance, context.userId(), taskId, approval);
            return null;
        });
    }
}
