package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
    private AiChatRuns runs;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        queue = new AiChatQueueRepository(jdbc);
        runs = mock(AiChatRuns.class);
        when(runs.acceptsSteer(anyString())).thenReturn(true);
        when(runs.activeRunId(anyString())).thenAnswer(call -> "run-" + call.getArgument(0));
        service = new ChatSteerService(queue, mock(AiLegacySessionWriter.class),
                new SessionDeliveryGate(runs, queue), runs, mock(LiteUserAccess.class), json);
    }

    @AfterEach
    void close() {
        jdbc.execute("SHUTDOWN");
    }

    @Test
    @Timeout(20)
    void firstAdmissionDelayedBehindSuccessorCannotSteerOrInheritThatRun() throws Exception {
        String sessionId = "delayed";
        insertSession(sessionId);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(9,'steer','x','USER',1)");
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES(9,3)");
        SteerRunFixture.start(jdbc, sessionId, "run-delayed", 9L);
        var request = request(sessionId, "private follow-up");
        request.setDeliveryKey(UUID.randomUUID().toString());
        request.setDeliveryGeneration(3L);
        request.setExpectedRunId("run-delayed");
        var locked = new CountDownLatch(1);
        var offered = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var successor = pool.submit(() -> tx.executeWithoutResult(status -> {
                lockSession(sessionId);
                locked.countDown();
                await(offered);
                SteerRunFixture.finish(jdbc, "run-delayed");
                SteerRunFixture.start(jdbc, sessionId, "successor", 9L);
                when(runs.activeRunId(sessionId)).thenReturn("successor");
            }));
            await(locked);
            assertThatThrownBy(() -> tx.execute(status -> {
                offered.countDown();
                return service.offer(sessionId, request, 9L, "ip");
            })).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
            successor.get();
            verify(runs, never()).deliverySettings(anyString(), anyString());
            assertThat(queue.list(9, sessionId)).isEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_delivery_receipt", Integer.class)).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(180)
    void offerAndRunEndDoNotLoseOrDuplicateMessages() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < ROUNDS; i++) {
                String sessionId = "round_" + i;
                insertSession(sessionId);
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
                        service.onRunEnded(new ChatRunEndedEvent(sessionId, "run-" + sessionId, "COMPLETED", false, false));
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
                insertSession(sessionId);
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
                        service.onRunEnded(new ChatRunEndedEvent(sessionId, "run-" + sessionId, "COMPLETED", false, false));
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

    private void insertSession(String sessionId) {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,9,'chat',0)", sessionId);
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
