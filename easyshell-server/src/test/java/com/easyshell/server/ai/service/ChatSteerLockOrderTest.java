package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.support.ChatContinuationSchema;
import db.support.ChatQueueDeliverySchema;
import db.support.ChatQueueSchema;
import db.support.ChatTurnSchema;
import db.support.SubagentNotificationSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 1000-round lock-order stress: steer entry and run-end cleanup both take the session
 * row first. Every round must leave exactly one PENDING row (steer or queue), never a
 * lost row and never a stuck SENDING row.
 */
@DisplayName("Chat steer lock order")
class ChatSteerLockOrderTest {
    private static final int ROUNDS = 1000;
    private final ObjectMapper json = new ObjectMapper();

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AiChatQueueRepository queue;
    private ChatSteerService service;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:lock_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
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
                statement.execute("CREATE TABLE ai_chat_session (id VARCHAR(64) PRIMARY KEY, user_id BIGINT)");
            }
        }
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        queue = new AiChatQueueRepository(jdbc);
        AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
        when(sessions.findByIdForUpdate(anyString())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0);
            jdbc.queryForObject("SELECT id FROM ai_chat_session WHERE id=? FOR UPDATE", String.class, id);
            AiChatSession session = new AiChatSession();
            session.setId(id);
            session.setUserId(9L);
            session.setProvider("default");
            session.setTitle("test");
            return Optional.of(session);
        });
        AiChatRuns runs = mock(AiChatRuns.class);
        when(runs.acceptsSteer(anyString())).thenReturn(true);
        when(runs.activeRunId(anyString())).thenAnswer(call -> "run-" + call.getArgument(0));
        service = new ChatSteerService(queue, sessions, mock(AiLegacySessionWriter.class),
                new SessionDeliveryGate(runs, queue, sessions), runs, mock(LiteUserAccess.class), json);
    }

    @Test
    @Timeout(180)
    void offerAndRunEndDoNotLoseOrDuplicateMessages() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < ROUNDS; i++) {
                String sessionId = "round_" + i;
                jdbc.update("INSERT INTO ai_chat_session(id,user_id) VALUES(?,9)", sessionId);
                SteerRunFixture.start(jdbc, sessionId, "run-" + sessionId, 9L);
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                Future<?> offer = pool.submit(() -> {
                    ready.countDown();
                    await(go);
                    tx.execute(status -> service.offer(sessionId, request(sessionId, "steer-" + sessionId),
                            9L, "127.0.0.1"));
                    return null;
                });
                Future<?> finish = pool.submit(() -> {
                    ready.countDown();
                    await(go);
                    tx.execute(status -> {
                        service.completeRun(sessionId, "COMPLETED", false);
                        return null;
                    });
                    return null;
                });
                ready.await();
                go.countDown();
                offer.get();
                finish.get();

                Integer count = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ai_chat_queued_message WHERE session_id=?", Integer.class, sessionId);
                assertThat(count).as("row count in round %s", i).isEqualTo(1);
                var row = queue.list(9L, sessionId).get(0);
                assertThat(row.state()).as("state in round %s", i).isEqualTo("PENDING");
                assertThat(row.delivery()).as("delivery in round %s", i).isIn("queue", "steer");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(180)
    void sendNowAndRunEndDoNotLoseOrDuplicateTheRow() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < ROUNDS; i++) {
                String sessionId = "sendnow_" + i;
                jdbc.update("INSERT INTO ai_chat_session(id,user_id) VALUES(?,9)", sessionId);
                SteerRunFixture.start(jdbc, sessionId, "run-" + sessionId, 9L);
                long id = queue.insert(sessionId, 9L, "127.0.0.1", requestJson("send once"),
                        Instant.now().minusSeconds(5), AiChatQueueRepository.DELIVERY_QUEUE);
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                Future<?> sendNow = pool.submit(() -> {
                    ready.countDown();
                    await(go);
                    tx.execute(status -> {
                        lockSession(sessionId);
                        queue.promoteToSteer(id, 9L);
                        return null;
                    });
                    return null;
                });
                Future<?> runEnd = pool.submit(() -> {
                    ready.countDown();
                    await(go);
                    tx.execute(status -> {
                        lockSession(sessionId);
                        queue.steerPendingToQueuePending(sessionId);
                        return null;
                    });
                    return null;
                });
                ready.await();
                go.countDown();
                sendNow.get();
                runEnd.get();

                var row = queue.find(id, 9L).orElseThrow();
                assertThat(row.state()).as("state in round %s", i).isEqualTo("PENDING");
                assertThat(row.delivery()).as("delivery in round %s", i).isIn("queue", "steer");
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_queued_message WHERE session_id=?",
                        Integer.class, sessionId)).as("row count in round %s", i).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void lockSession(String sessionId) {
        jdbc.queryForObject("SELECT id FROM ai_chat_session WHERE id=? FOR UPDATE", String.class, sessionId);
    }

    private AiChatRequest request(String sessionId, String message) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(sessionId);
        request.setMessage(message);
        return request;
    }

    private String requestJson(String message) {
        try {
            return json.writeValueAsString(request("any", message));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
