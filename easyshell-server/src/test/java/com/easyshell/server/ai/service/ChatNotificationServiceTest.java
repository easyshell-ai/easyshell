package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ChatNotificationServiceTest {
    private JdbcTemplate jdbc;
    private ChatNotificationService notifications;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:notify-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_chat_session(id varchar PRIMARY KEY,user_id bigint,title varchar,parent_session_id varchar)");
        jdbc.execute("CREATE TABLE ai_chat_question(id varchar PRIMARY KEY,state varchar)");
        jdbc.execute("CREATE TABLE dispatch_confirmation(id varchar PRIMARY KEY,status varchar)");
        db.support.ChatNotificationSchema.DDL.forEach(jdbc::execute);
        notifications = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        jdbc.update("INSERT INTO ai_chat_session VALUES('root',1,'Root',NULL),('child',1,'Child','root')");
        notifications.setMetrics(metrics);
    }

    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry metrics =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    @Test void unreadIsPersistentAndCanBeMarkedRead() {
        notifications.runFinished("root", "run-1", "COMPLETED");
        assertThat(notifications.unread(1L, null)).isEqualTo(1);
        var row = notifications.list(1L, null, 20).get(0);
        assertThat(row.kind()).isEqualTo("RUN_COMPLETED");
        assertThat(row.state()).isEqualTo("UNREAD");
        assertThat(notifications.markRead(1L, java.util.List.of(row.id()))).isEqualTo(1);
        assertThat(notifications.unread(1L, null)).isZero();
    }

    @Test void duplicateEventsDoNotCreateDuplicateNotifications() {
        notifications.runFinished("root", "run-1", "COMPLETED");
        notifications.runFinished("root", "run-1", "COMPLETED");
        assertThat(notifications.list(1L, null, 20)).hasSize(1);
    }

    @Test void securityEventUsesStableDedupe() {
        assertThat(notifications.securityEvent(1L, "root", "主机安全提醒",
                "扫描 #1 部分完成", "security:scan:1:partial")).isTrue();
        assertThat(notifications.securityEvent(1L, "root", "主机安全提醒",
                "扫描 #1 部分完成", "security:scan:1:partial")).isTrue();
        var rows = notifications.list(1L, null, 20);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).kind()).isEqualTo("SECURITY_ALERT");
    }

    @Test void childRunStormsCollapseAndExcludeTheActiveSession() {
        notifications.runFinished("child", "child-run-1", "COMPLETED");
        notifications.runFinished("child", "child-run-2", "COMPLETED");
        var rows = notifications.list(1L, null, 20);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).groupSessionId()).isEqualTo("root");
        assertThat(notifications.unread(1L, "child")).isZero();
        assertThat(notifications.unread(1L, "root")).isEqualTo(1);
    }

    @Test void resolvingAQuestionReadsItsNotification() {
        jdbc.update("INSERT INTO ai_chat_question VALUES('q1','PENDING')");
        notifications.questionPending(1L, "child", "run", "q1", "Proceed?");
        assertThat(notifications.list(1L, null, 20).get(0).requestState()).isEqualTo("PENDING");
        notifications.resolveRequest("q1");
        assertThat(notifications.unread(1L, null)).isZero();
    }

    @Test void resolveFailureIsCountedAndDoesNotEscape() {
        jdbc.execute("DROP TABLE ai_chat_notification");

        notifications.resolveRequest("q1");

        assertThat(metrics.counter("easyshell.ai.notification.failures", "stage", "chat-notification-resolve").count())
                .isEqualTo(1.0);
    }
}
