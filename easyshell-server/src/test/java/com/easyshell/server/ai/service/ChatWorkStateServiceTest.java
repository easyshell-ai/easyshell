package com.easyshell.server.ai.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ChatWorkStateServiceTest {
    private JdbcTemplate jdbc;
    private ChatWorkStateService work;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:work-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_chat_session(id varchar PRIMARY KEY,parent_session_id varchar,user_id bigint NOT NULL)");
        jdbc.execute("CREATE TABLE ai_chat_message(id bigint auto_increment primary key, session_id varchar, role varchar, created_at timestamp)");
        jdbc.execute("CREATE TABLE ai_chat_run_snapshot(session_id varchar, finished boolean, status varchar, created_at timestamp)");
        db.support.ChatWorkStateSchema.DDL.forEach(jdbc::execute);
        db.support.ChatWorkMessageWatermarkSchema.DDL.forEach(jdbc::execute);
        work = new ChatWorkStateService(jdbc, new DataSourceTransactionManager(source));
        jdbc.update("INSERT INTO ai_chat_session VALUES('root',NULL,1),('child','root',1),('foreign','root',2)");
    }

    @Test void sendingOpensWorkButViewingHistoryDoesNot() {
        work.view("root", 1L);
        assertThat(state("root", 1L)).isEqualTo("IDLE");
        work.touchUserMessage("root", 1L);
        assertThat(state("root", 1L)).isEqualTo("IN_WORK");
        work.done("root", 1L);
        assertThat(state("root", 1L)).isEqualTo("DONE");
        work.reopen("root", 1L);
        assertThat(state("root", 1L)).isEqualTo("IN_WORK");
    }

    @Test void unreadAndFailedDescendantsAggregateOnTheRoot() {
        work.view("root", 1L);
        work.view("child", 1L);
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,created_at) VALUES('root','assistant',DATEADD('SECOND',5,CURRENT_TIMESTAMP))");
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,created_at) VALUES('child','assistant',DATEADD('SECOND',5,CURRENT_TIMESTAMP))");
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,created_at) VALUES('foreign','assistant',DATEADD('SECOND',5,CURRENT_TIMESTAMP))");
        jdbc.update("INSERT INTO ai_chat_run_snapshot VALUES('child',TRUE,'FAILED',DATEADD('SECOND',5,CURRENT_TIMESTAMP))");
        var views = work.list(1L);
        var root = views.stream().filter(v -> v.sessionId().equals("root")).findFirst().orElseThrow();
        var child = views.stream().filter(v -> v.sessionId().equals("child")).findFirst().orElseThrow();
        assertThat(root.unreadCount()).isEqualTo(1);
        assertThat(root.aggregateUnreadCount()).isEqualTo(2);
        assertThat(root.aggregateFailedRunCount()).isEqualTo(1);
        assertThat(child.failedRunCount()).isEqualTo(1);
    }

    private String state(String sessionId, Long userId) {
        return jdbc.queryForObject("SELECT state FROM ai_chat_work_state WHERE session_id=? AND user_id=?",
                String.class, sessionId, userId);
    }
}
