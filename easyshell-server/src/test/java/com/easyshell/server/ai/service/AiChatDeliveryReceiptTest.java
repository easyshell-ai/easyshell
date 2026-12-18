package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiChatDeliveryReceiptTest {
    private final String key = UUID.randomUUID().toString();
    private final ObjectMapper json = new ObjectMapper();
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AiChatRuns runs = mock(AiChatRuns.class);
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AiChatQueueRepository queue;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        queue = new AiChatQueueRepository(jdbc);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(41,'one','x','USER',1),(42,'two','x','USER',1)");
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES(41,3),(42,3)");
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count)
                VALUES('chat',41,'chat',0),('other',41,'other',0),('theirs',42,'theirs',0)
                """);
        jdbc.update("UPDATE ai_chat_session SET provider='inherited' WHERE id IN ('chat','other','theirs')");
    }

    @AfterEach void close() { jdbc.execute("SHUTDOWN"); }

    private AiChatRequest input(String session, String deliveryKey) {
        var input = new AiChatRequest();
        input.setSessionId(session);
        input.setDeliveryKey(deliveryKey);
        input.setDeliveryGeneration(3L);
        input.setMessage("private message");
        return input;
    }

    private AiChatQueueItemVO enqueue(AiChatRequest input, long actor) {
        var service = new AiChatQueueService(new AiChatQueueRepository(jdbc), users, json, null);
        return tx.execute(status -> service.enqueue(input, actor, "private source"));
    }

    private AiChatQueueItemVO offer(AiChatRequest input) {
        var gate = new SessionDeliveryGate(runs, queue);
        var service = new ChatSteerService(queue, null, gate, runs, users, json);
        return tx.execute(status -> service.offer(input.getSessionId(), input, 41L, "private source"));
    }

    @ParameterizedTest
    @CsvSource({"ops_incident_unlinked,false", "ops_config_unlinked,false", "scan_unlinked,false", "opaque,true"})
    void steerAndSendNowFollowTheStoredIncidentBinding(String session, boolean linked) {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,41,'input',0)", session);
        if (linked) {
            jdbc.update("""
                    INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,incident_id,status)
                    VALUES(?,1,1,41,42,'RUNNING')
                    """, session);
        }
        SteerRunFixture.start(jdbc, session, "run", 41L);
        when(runs.acceptsSteer(session)).thenReturn(true);
        when(runs.activeRunId(session)).thenReturn("run");
        var request = input(session, key);
        request.setExpectedRunId("run");
        assertThat(offer(request).delivery()).isEqualTo(linked ? "queue" : "steer");
        var pending = enqueue(input(session, UUID.randomUUID().toString()), 41);
        var dispatch = new AiChatQueueService(queue, users, json, null,
                new SessionDeliveryGate(runs, queue), null, null, tx.getTransactionManager());
        assertThat(dispatch.sendNow(pending.id(), 41L).action()).isEqualTo(linked ? "QUEUED_AFTER_RUN" : "STEER");
        assertThat(queue.list(41, session)).hasSize(2).allSatisfy(row ->
                assertThat(row.delivery()).isEqualTo(linked ? "queue" : "steer"));
    }

    @Test void queueReplaySurvivesRemovalAndFullQueueWithoutSavingSensitiveData() {
        var input = input("chat", key);
        input.setAttachmentIds(List.of("private attachment"));
        var original = enqueue(input, 41);
        assertThat(queue.find(original.id(), 41).orElseThrow().requestJson()).doesNotContain(key, "deliveryKey");
        assertThat(queue.edit(original.id(), 41, "{\"message\":\"edited\"}")).isOne();
        assertThat(enqueue(input, 41)).isEqualTo(original);
        assertThat(queue.find(original.id(), 41).orElseThrow().requestJson()).contains("edited");
        assertThat(queue.delete(original.id(), 41)).isOne();
        assertThat(jdbc.queryForMap("SELECT * FROM ai_chat_delivery_receipt").toString())
                .doesNotContain(key, "private", "attachment", "message", "source_ip");
        assertThat(enqueue(input, 41)).isEqualTo(original);
        assertThat(queue.list(41, "chat")).isEmpty();
        input.setDeliveryKey(UUID.randomUUID().toString());
        assertThat(enqueue(input, 41).id()).isNotEqualTo(original.id());
        for (int i = 1; i < AiChatQueueService.MAX_PER_SESSION; i++) {
            queue.insert("chat", 41, "ip", "{}", Instant.now());
        }
        input.setDeliveryKey(key);
        assertThat(enqueue(input, 41)).isEqualTo(original);
        assertThatThrownBy(() -> enqueue(input("chat", UUID.randomUUID().toString()), 41))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(429));
    }

    private void startRun() {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,run_order,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished) VALUES('run','chat','RUNNING',1,1,0,'',FALSE,'[]',FALSE)
                """);
        new ChatTurnService(jdbc, tx.getTransactionManager(), null).onRunStarted("chat", 41L, "run", null, null, true);
        when(runs.acceptsSteer("chat")).thenReturn(true);
        when(runs.activeRunId("chat")).thenReturn("run");
    }

    @Test void duplicateSteersRaceThenRetryAfterRunEndWithoutFallingBackAgain() throws Exception {
        startRun();
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { barrier.await(); return offer(input("chat", key)); });
            var second = pool.submit(() -> { barrier.await(); return offer(input("chat", key)); });
            var receipt = first.get(10, TimeUnit.SECONDS);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(receipt);
            assertThat(receipt.delivery()).isEqualTo("steer");
            assertThat(queue.list(41, "chat")).hasSize(1);
            assertThat(queue.claimSteer(receipt.id())).isTrue();
            assertThat(queue.deleteSteerSending(receipt.id())).isOne();
            SteerRunFixture.finish(jdbc, "run");
            reset(runs);
            assertThat(offer(input("chat", key))).isEqualTo(receipt);
            assertThat(queue.list(41, "chat")).isEmpty();
            assertThat(offer(input("chat", UUID.randomUUID().toString())).delivery()).isEqualTo("queue");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void terminalFallbackAndRetryLeaveOnlyTheOriginalItem() {
        startRun();
        var receipt = offer(input("chat", key));
        assertThat(receipt.delivery()).isEqualTo("steer");
        SteerRunFixture.finish(jdbc, "run");
        reset(runs);
        var service = new ChatSteerService(queue, null, new SessionDeliveryGate(runs, queue),
                runs, users, json);
        tx.executeWithoutResult(status -> service.onRunEnded(new ChatRunEndedEvent("chat", "run", "COMPLETED", false, false)));
        assertThat(offer(input("chat", key))).isEqualTo(receipt);
        assertThat(queue.list(41, "chat")).singleElement().satisfies(row -> {
            assertThat(row.id()).isEqualTo(receipt.id());
            assertThat(row.delivery()).isEqualTo("queue");
            assertThat(row.requestJson()).contains("inherited").doesNotContain(key);
        });
    }

    @Test void receiptRejectsChangedRoutePayloadSessionActorAndAccountGeneration() {
        enqueue(input("chat", key), 41);
        var changed = input("chat", key);
        changed.setEnableTools(false);
        assertThatThrownBy(() -> enqueue(changed, 41)).hasMessage("Chat delivery request conflict");
        assertThatThrownBy(() -> offer(input("chat", key))).hasMessage("Chat delivery request conflict");
        assertThatThrownBy(() -> enqueue(input("other", key), 41)).hasMessage("Chat delivery request conflict");
        assertThatThrownBy(() -> enqueue(input("theirs", key), 42)).hasMessage("Chat delivery request conflict");
        jdbc.update("UPDATE user_refresh_generation SET generation=4 WHERE user_id=41");
        assertThatThrownBy(() -> enqueue(input("chat", key), 41))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(401));
        var reauthenticated = input("chat", key);
        reauthenticated.setDeliveryGeneration(4L);
        assertThatThrownBy(() -> enqueue(reauthenticated, 41)).hasMessage("Chat delivery request conflict");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_queued_message", Integer.class)).isOne();
    }

    @Test void neitherQueueNorSteerCanStoreACancellationForAutomaticDispatch() {
        var request = input("chat", key);
        request.setCancelQuestion(ChatWaitFixture.CONSENT);
        assertThatThrownBy(() -> enqueue(request, 41)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> offer(request)).isInstanceOf(BusinessException.class);
        assertThat(queue.list(41, "chat")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_delivery_receipt", Integer.class)).isZero();
    }
}
