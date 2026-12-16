package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.support.ChatContinuationSchema;
import db.support.ChatQueueDeliverySchema;
import db.support.ChatQueueSchema;
import db.support.ChatTurnSchema;
import db.support.SubagentNotificationSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Chat queue delivery semantics")
class AiChatDeliverySemanticsTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private AiChatQueueRepository queue;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:delivery_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "");
        try (var connection = dataSource.getConnection()) {
            ChatQueueSchema.install(connection);
            ChatQueueDeliverySchema.install(connection);
            ChatContinuationSchema.install(connection);
            ChatTurnSchema.install(connection);
            SubagentNotificationSchema.install(connection);
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE ai_chat_run_snapshot (run_id VARCHAR(64) NOT NULL, "
                        + "session_id VARCHAR(64) NOT NULL, status VARCHAR(32) NOT NULL, "
                        + "oldest_sequence BIGINT NOT NULL, latest_sequence BIGINT NOT NULL, "
                        + "content LONGTEXT NOT NULL, content_truncated BOOLEAN NOT NULL, "
                        + "events_json LONGTEXT NOT NULL, finished BOOLEAN NOT NULL, "
                        + "assistant_message_id BIGINT NULL)");
            }
        }
        jdbc = new JdbcTemplate(dataSource);
        SteerRunFixture.start(jdbc, "chat", "run-1", 9L);
        queue = new AiChatQueueRepository(jdbc);
    }

    @Test
    void dueAndQueueClaimsIgnoreSteerRows() {
        long queueId = insert("queue", "PENDING");
        long steerId = insert("steer", "PENDING");

        assertThat(queue.due(Instant.now().plusSeconds(1), 10))
                .extracting(AiChatQueueRepository.Row::id).containsExactly(queueId);
        assertThat(queue.firstQueueForSessionForUpdate("chat", Instant.now().plusSeconds(1), 10))
                .extracting(AiChatQueueRepository.Row::id).containsExactly(queueId);
        assertThat(queue.claimQueue(steerId)).isFalse();
        assertThat(queue.claimSteer(queueId)).isFalse();
        assertThat(queue.claimQueue(queueId)).isTrue();
        assertThat(queue.claimSteer(steerId)).isTrue();
    }

    @Test
    void takeDispatchNowAndCompleteOnlyTouchQueueRows() {
        long queueId = insert("queue", "PENDING");
        long steerId = insert("steer", "PENDING");

        assertThat(queue.take(steerId, 9L)).isFalse();
        assertThat(queue.take(queueId, 9L)).isTrue();
        assertThat(queue.complete(steerId)).isZero();
        assertThat(queue.complete(queueId)).isEqualTo(1);

        long queue2 = insert("queue", "PENDING");
        long steer2 = insert("steer", "PENDING");
        assertThat(queue.dispatchNow(steer2, 9L)).isZero();
        assertThat(queue.dispatchNow(queue2, 9L)).isEqualTo(1);
    }

    @Test
    void staleSendingRecoveryOnlyResetsQueueRows() {
        long queueId = insert("queue", "SENDING");
        long steerId = insert("steer", "SENDING");
        jdbc.update("UPDATE ai_chat_queued_message SET updated_at=DATEADD('HOUR',-2,CURRENT_TIMESTAMP(6))");

        assertThat(queue.recoverStaleSending(Instant.now().minusSeconds(600))).isEqualTo(1);

        assertThat(queue.find(queueId, 9L).orElseThrow().state()).isEqualTo("PENDING");
        assertThat(queue.find(steerId, 9L).orElseThrow().state()).isEqualTo("SENDING");
    }

    @Test
    void retryConvertsFailedSteerToQueueAndKeepsQueueQueue() {
        long queueId = insert("queue", "FAILED");
        long steerId = insert("steer", "FAILED");

        assertThat(queue.retry(queueId, 9L)).isEqualTo(1);
        assertThat(queue.retry(steerId, 9L)).isEqualTo(1);

        var queueRow = queue.find(queueId, 9L).orElseThrow();
        var steerRow = queue.find(steerId, 9L).orElseThrow();
        assertThat(queueRow.delivery()).isEqualTo("queue");
        assertThat(queueRow.state()).isEqualTo("PENDING");
        assertThat(steerRow.delivery()).isEqualTo("queue");
        assertThat(steerRow.state()).isEqualTo("PENDING");
    }

    @Test
    void editRejectsSteerAndDeleteRefusesOnlyClaimedSteer() {
        long steerId = insert("steer", "PENDING");
        assertThat(queue.edit(steerId, 9L, requestJson("changed"))).isZero();
        assertThat(queue.delete(steerId, 9L)).isEqualTo(1);

        long sendingSteer = insert("steer", "SENDING");
        assertThat(queue.delete(sendingSteer, 9L)).isZero();
        assertThat(queue.find(sendingSteer, 9L)).isPresent();

        long failedSteer = insert("steer", "FAILED");
        assertThat(queue.delete(failedSteer, 9L)).isEqualTo(1);
    }

    @Test
    void listAndCountIncludeBothDeliveries() {
        insert("queue", "PENDING");
        insert("steer", "PENDING");
        insert("queue", "FAILED");

        var rows = queue.list(9L, "chat");
        assertThat(rows).hasSize(3);
        assertThat(rows).extracting(AiChatQueueRepository.Row::delivery).containsExactly("queue", "steer", "queue");
        assertThat(queue.pendingCount("chat", 9L)).isEqualTo(2);
    }

    @Test
    void queueFailNeverTouchesSteer() {
        long steerId = insert("steer", "PENDING");

        assertThat(queue.fail(steerId, "nope")).isZero();
        assertThat(queue.find(steerId, 9L).orElseThrow().state()).isEqualTo("PENDING");
    }

    private long insert(String delivery, String state) {
        long id = queue.insert("chat", 9L, "127.0.0.1", requestJson("hello"),
                Instant.now().minusSeconds(5), delivery);
        if (!"PENDING".equals(state)) {
            jdbc.update("UPDATE ai_chat_queued_message SET state=? WHERE id=?", state, id);
        }
        return id;
    }

    private String requestJson(String message) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId("chat");
        request.setMessage(message);
        try {
            return json.writeValueAsString(request);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
