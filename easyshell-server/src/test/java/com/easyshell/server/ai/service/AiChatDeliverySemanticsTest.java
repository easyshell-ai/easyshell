package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Chat queue delivery semantics")
class AiChatDeliverySemanticsTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private AiChatQueueRepository queue;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        SteerRunFixture.start(jdbc, "chat", "run-1", 9L);
        queue = new AiChatQueueRepository(jdbc);
    }

    @AfterEach void close() { jdbc.execute("SHUTDOWN"); }

    @Test
    void dueAndQueueClaimsIgnoreSteerRows() {
        long queueId = insert("queue", "PENDING");
        long steerId = insert("steer", "PENDING");

        assertThat(queue.due(Instant.now().plusSeconds(1), 10))
                .extracting(AiChatQueueRepository.Row::id).containsExactly(queueId);
        assertThat(queue.firstQueueForSessionForUpdate("chat", Instant.now().plusSeconds(1), 10))
                .extracting(AiChatQueueRepository.Row::id).containsExactly(queueId);
        assertThat(queue.claimQueue(queue.find(steerId, 9).orElseThrow())).isNull();
        assertThat(queue.claimSteer(queueId)).isFalse();
        assertThat(queue.claimQueue(queue.find(queueId, 9).orElseThrow())).isNotNull();
        assertThat(queue.claimSteer(steerId)).isTrue();
    }

    @Test
    void takeDispatchNowAndCompleteOnlyTouchQueueRows() {
        long queueId = insert("queue", "PENDING");
        long steerId = insert("steer", "PENDING");

        assertThat(queue.take(steerId, 9L)).isFalse();
        assertThat(queue.take(queueId, 9L)).isTrue();
        assertThat(queue.completeTaken(steerId, 9)).isZero();
        assertThat(queue.completeTaken(queueId, 9)).isEqualTo(1);

        long queue2 = insert("queue", "PENDING");
        long steer2 = insert("steer", "PENDING");
        assertThat(queue.dispatchNow(steer2, 9L)).isZero();
        assertThat(queue.dispatchNow(queue2, 9L)).isEqualTo(1);
    }

    @Test
    void staleSendingRecoveryOnlyResetsQueueRows() {
        long queueId = insert("queue", "PENDING");
        assertThat(queue.claimQueue(queue.find(queueId, 9).orElseThrow())).isNotNull();
        long steerId = insert("steer", "SENDING");
        jdbc.update("UPDATE ai_chat_queued_message SET updated_at=DATEADD('HOUR',-2,CURRENT_TIMESTAMP(6))");

        var stale = queue.staleSending();
        assertThat(stale).hasSize(1);
        queue.reconcile(stale.get(0), true);

        assertThat(queue.find(queueId, 9L).orElseThrow().state()).isEqualTo("PENDING");
        assertThat(queue.find(steerId, 9L).orElseThrow().state()).isEqualTo("SENDING");
    }

    @Test
    void retryRequiresProofTheFailedSteerWasNotAdmittedToHistory() {
        long queueId = insert("queue", "FAILED");
        long steerId = insert("steer", "PENDING");
        long uncertain = insert("steer", "FAILED");
        queue.recoverPendingSteers("chat", "interrupted");

        assertThat(queue.retry(queueId, 9L)).isEqualTo(1);
        assertThat(queue.retry(steerId, 9L)).isEqualTo(1);
        assertThat(queue.retry(uncertain, 9L)).isZero();
        assertThat(queue.find(uncertain, 9L).orElseThrow().state()).isEqualTo("FAILED");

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
