package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatReviewServiceTest {
    private JdbcTemplate jdbc;
    private AiChatRuns runs;
    private ChatReviewService service;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:review-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_chat_message(id bigint auto_increment primary key,session_id varchar,role varchar)");
        jdbc.execute("CREATE TABLE ai_iteration_message(id bigint auto_increment primary key,session_id varchar,tool_name varchar,tool_result varchar)");
        jdbc.execute("CREATE TABLE task(id varchar primary key,name varchar,status int,total_count int,success_count int,failed_count int,script_content varchar)");
        jdbc.execute("CREATE TABLE job(task_id varchar,agent_id varchar,status int,exit_code int,output varchar)");
        db.support.WorkspaceAutomationSchema.DDL.forEach(jdbc::execute);
        runs = mock(AiChatRuns.class);
        service = new ChatReviewService(jdbc, mock(AiSessionAccess.class), runs);
        when(runs.latest("s1")).thenReturn(new AiChatRuns.Snapshot("r1", "s1", "COMPLETED", 1, 1,
                "done", false, List.of(), "PERSISTENT"));
    }

    @Test void reviewBindsToEvidenceHashAndRejectsStaleDecisions() {
        jdbc.update("INSERT INTO ai_chat_message(session_id,role) VALUES('s1','assistant')");
        jdbc.update("INSERT INTO ai_iteration_message(session_id,tool_name,tool_result) "
                + "VALUES('s1','executeScript','{\"taskId\":\"task_0123456789abcdef\"}')");
        jdbc.update("INSERT INTO task VALUES('task_0123456789abcdef','check disk',2,1,1,0,'df -h')");
        jdbc.update("INSERT INTO job VALUES('task_0123456789abcdef','host-a',2,0,'disk ok')");
        var initial = service.review("s1", 1L);
        assertThat(initial.evidence()).anyMatch(item -> item.kind().equals("TASK") && item.state().equals("SUCCESS"));
        var accepted = service.decide("s1", new ChatReviewService.Decision(initial.manifestHash(), "accepted", "ok"), 1L);
        assertThat(accepted.reviewState()).isEqualTo("ACCEPTED");
        assertThat(accepted.outdated()).isFalse();
        jdbc.update("INSERT INTO ai_chat_message(session_id,role) VALUES('s1','assistant')");
        var changed = service.review("s1", 1L);
        assertThat(changed.outdated()).isTrue();
        assertThatThrownBy(() -> service.decide("s1", new ChatReviewService.Decision(initial.manifestHash(),
                "ACCEPTED", null), 1L)).isInstanceOf(BusinessException.class).extracting("code").isEqualTo(409);
    }
}
