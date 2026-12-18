package com.easyshell.server.ai.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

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

    @Test void delayedViewCannotRegressANewerViewsMessageWatermark() throws Exception {
        work.reopen("root", 1L);
        assertThat(watermark()).isNull();
        jdbc.update("INSERT INTO ai_chat_message(id,session_id,role) VALUES(11,'root','user')");
        var sampled = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var delayed = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... args) {
                sampled.countDown();
                try {
                    assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
                return super.update(sql, args);
            }
        };
        var older = new ChatWorkStateService(delayed, new DataSourceTransactionManager(jdbc.getDataSource()));
        var thread = Executors.newSingleThreadExecutor();
        try {
            var pending = thread.submit(() -> older.view("root", 1L));
            assertThat(sampled.await(10, TimeUnit.SECONDS)).isTrue();
            jdbc.update("INSERT INTO ai_chat_message(id,session_id,role) VALUES(21,'root','assistant')");
            work.view("root", 1L);
            assertThat(watermark()).isEqualTo(21L);
            jdbc.update("INSERT INTO ai_chat_message(id,session_id,role) VALUES(31,'root','assistant')");
            resume.countDown();
            pending.get(10, TimeUnit.SECONDS);
            assertThat(watermark()).isEqualTo(21L);
            assertThat(work.list(1L).get(0).unreadCount()).isOne();
            assertThat(state("root", 1L)).isEqualTo("IN_WORK");
        } finally {
            resume.countDown();
            thread.shutdownNow();
        }
    }

    @Test void emptySampleLosingAnInsertRaceCannotClearTheWinnersWatermark() {
        var raced = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... args) {
                // First caller saw MAX(id)=NULL and missed the UPDATE. Another connection
                // inserts its state before this one can INSERT, forcing a real duplicate key.
                if (sql.startsWith("INSERT INTO ai_chat_work_state")) {
                    jdbc.update("INSERT INTO ai_chat_message(id,session_id,role) VALUES(41,'root','assistant')");
                    work.view("root", 1L);
                }
                return super.update(sql, args);
            }
        };
        var older = new ChatWorkStateService(raced, mock(PlatformTransactionManager.class));
        older.view("root", 1L);
        assertThat(watermark()).isEqualTo(41L);
        assertThat(older.list(1L).get(0).unreadCount()).isZero();
    }

    @Test void viewingTheLastSiblingDoesNotPromoteItIntoTheFirstThousandDescendants() {
        work.view("root", 1L);
        // Together with "child", these fill the breadth-first cap before "zz".
        jdbc.update("INSERT INTO ai_chat_session SELECT CONCAT('s',x),'root',1 FROM SYSTEM_RANGE(1,999)");
        jdbc.update("INSERT INTO ai_chat_session VALUES('zz','root',1)");
        work.view("zz", 1L);
        jdbc.update("INSERT INTO ai_chat_message(session_id,role) VALUES('child','user'),('zz','assistant')");
        var views = work.list(1L);
        assertThat(views).filteredOn(view -> view.sessionId().equals("zz"))
                .singleElement().satisfies(view -> assertThat(view.unreadCount()).isOne());
        assertThat(views).filteredOn(view -> view.sessionId().equals("root"))
                .singleElement().satisfies(view -> assertThat(view.aggregateUnreadCount()).isOne());
    }

    private Long watermark() {
        return jdbc.queryForObject("""
                SELECT last_viewed_message_id FROM ai_chat_work_state WHERE session_id='root' AND user_id=1
                """, Long.class);
    }

    private String state(String sessionId, Long userId) {
        return jdbc.queryForObject("SELECT state FROM ai_chat_work_state WHERE session_id=? AND user_id=?",
                String.class, sessionId, userId);
    }
}
