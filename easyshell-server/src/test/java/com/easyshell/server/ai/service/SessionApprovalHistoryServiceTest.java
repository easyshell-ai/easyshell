package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class SessionApprovalHistoryServiceTest {
    private JdbcTemplate jdbc;
    private AiSessionAccess access;
    private SessionApprovalHistoryService service;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:approval-history-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_chat_continuation(id varchar PRIMARY KEY, session_id varchar, "
                + "suspended_run_id varchar, wait_kind varchar, wait_ref varchar, pending_tool_call_id varchar, "
                + "created_at timestamp)");
        jdbc.execute("CREATE TABLE ai_chat_run_snapshot(run_id varchar PRIMARY KEY, session_id varchar, "
                + "assistant_message_id bigint)");
        jdbc.execute("CREATE TABLE ai_iteration_message(id bigint PRIMARY KEY, session_id varchar, tool_result varchar)");
        jdbc.execute("CREATE TABLE dispatch_confirmation(pending_task_id varchar PRIMARY KEY, status varchar, "
                + "dispatched_task_id varchar)");
        jdbc.execute("CREATE TABLE task(id varchar PRIMARY KEY, name varchar, status int, approval_status varchar, "
                + "risk_level varchar, created_at timestamp)");
        access = mock(AiSessionAccess.class);
        service = new SessionApprovalHistoryService(jdbc, access);
    }

    @Test void enrichesApprovalHistoryWithContinuationAnchorAndConfirmationFacts() {
        String taskId = "task_2db013a7858e45e4";
        jdbc.update("INSERT INTO ai_chat_continuation(id,session_id,suspended_run_id,wait_kind,wait_ref,pending_tool_call_id,created_at) "
                + "VALUES('cont-1','chat-1','run-susp-1','RISK_CONFIRMATION',?,'call-risk-1',CURRENT_TIMESTAMP)", taskId);
        jdbc.update("INSERT INTO ai_chat_run_snapshot(run_id,session_id,assistant_message_id) "
                + "VALUES('run-susp-1','chat-1',77)");
        jdbc.update("INSERT INTO dispatch_confirmation(pending_task_id,status,dispatched_task_id) "
                + "VALUES(?,'approved','task_exec_99')", taskId);
        jdbc.update("INSERT INTO task(id,name,status,approval_status,risk_level,created_at) "
                + "VALUES(?,'Restart nginx',2,'approved','HIGH',CURRENT_TIMESTAMP)", taskId);

        var views = service.list("chat-1", 1L);

        verify(access).requireReadable("chat-1", 1L);
        assertThat(views).hasSize(1);
        var view = views.get(0);
        assertThat(view.taskId()).isEqualTo(taskId);
        assertThat(view.name()).isEqualTo("Restart nginx");
        assertThat(view.state()).isEqualTo("SUCCESS");
        assertThat(view.approvalStatus()).isEqualTo("approved");
        assertThat(view.riskLevel()).isEqualTo("HIGH");
        assertThat(view.runId()).isEqualTo("run-susp-1");
        assertThat(view.toolCallId()).isEqualTo("call-risk-1");
        assertThat(view.assistantMessageId()).isEqualTo(77L);
        assertThat(view.dispatchedTaskId()).isEqualTo("task_exec_99");
        assertThat(view.confirmationStatus()).isEqualTo("approved");
    }
}
