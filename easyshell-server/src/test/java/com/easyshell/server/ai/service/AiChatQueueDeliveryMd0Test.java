package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.support.ChatContinuationSchema;
import db.support.ChatQueueDeliverySchema;
import db.support.ChatQueueSchema;
import db.support.ChatTurnSchema;
import db.support.SubagentNotificationSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MD-0 behavioural reproductions for the message-delivery remediation (§1.3).
 *
 * <p>Each test pins the behaviour the fix must produce. Tests that fail before MD-1
 * are disabled with the reason; they are enabled (or replaced by the equivalent
 * send-now test) in the MD-1 commit.</p>
 */
@DisplayName("MD-0 chat delivery defects")
class AiChatQueueDeliveryMd0Test {
    private JdbcTemplate jdbc;
    private AiChatQueueRepository repository;
    private AiChatQueueService service;
    private AiChatSubmissionService submissions;
    private AiChatSessionRepository sessions;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:queue_md0_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = dataSource.getConnection()) {
            ChatQueueSchema.install(connection);
            ChatQueueDeliverySchema.install(connection);
            ChatContinuationSchema.install(connection);
            ChatTurnSchema.install(connection);
            SubagentNotificationSchema.install(connection);
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE ai_chat_run_snapshot (run_id VARCHAR(64) NOT NULL, session_id VARCHAR(64) NOT NULL, "
                        + "status VARCHAR(32) NOT NULL, oldest_sequence BIGINT NOT NULL, latest_sequence BIGINT NOT NULL, "
                        + "content LONGTEXT NOT NULL, content_truncated BOOLEAN NOT NULL, events_json LONGTEXT NOT NULL, "
                        + "finished BOOLEAN NOT NULL, assistant_message_id BIGINT NULL)");
            }
        }
        jdbc = new JdbcTemplate(dataSource);
        repository = new AiChatQueueRepository(jdbc);
        submissions = mock(AiChatSubmissionService.class);
        sessions = mock(AiChatSessionRepository.class);
        when(sessions.findByIdForUpdate("chat_1")).thenReturn(java.util.Optional.of(session("chat_1")));
        service = new AiChatQueueService(repository, sessions,
                mock(LiteUserAccess.class), json, submissions);
    }

    @Test
    void waitingAnswerCountsAsBusy() {
        waitingContinuation("chat_1");

        assertThat(repository.hasActiveRun("chat_1")).isTrue();

        jdbc.update("UPDATE ai_chat_continuation SET state='READY' WHERE session_id='chat_1'");
        assertThat(repository.hasActiveRun("chat_1")).isTrue();
        jdbc.update("UPDATE ai_chat_continuation SET state='RESUMING' WHERE session_id='chat_1'");
        assertThat(repository.hasActiveRun("chat_1")).isTrue();
        jdbc.update("UPDATE ai_chat_continuation SET state='RESUMED' WHERE session_id='chat_1'");
        assertThat(repository.hasActiveRun("chat_1")).isFalse();
    }

    @Test
    void dispatcherDoesNotSendWhileWaitingForAnswer() {
        waitingContinuation("chat_1");
        long id = repository.insert("chat_1", 9L, "127.0.0.1", requestJson("still here?"), Instant.now().minusSeconds(1));

        service.dispatchDue();

        verify(submissions, never()).submit(any(), eq(9L), anyString(), anyString());
        assertThat(repository.find(id, 9L).orElseThrow().state()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_continuation WHERE session_id='chat_1' "
                + "AND state='WAITING'", Integer.class)).isEqualTo(1);

        // Answering the question moves the record to terminal; the resumed run's end
        // is then the first point where the queued message may be dispatched.
        jdbc.update("UPDATE ai_chat_continuation SET state='RESUMED' WHERE session_id='chat_1'");
        when(submissions.submit(any(), eq(9L), anyString(), anyString()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run-1", "chat_1", null));

        service.dispatchDue();

        verify(submissions, times(1)).submit(any(), eq(9L), anyString(), anyString());
        assertThat(repository.find(id, 9L)).isEmpty();
    }

    @Test
    void busySendNowLeavesExactlyOneDispatchForAfterTheRun() {
        long id = repository.insert("chat_1", 9L, "127.0.0.1", requestJson("send me once"),
                Instant.now().minusSeconds(1));
        unfinishedRun("run-1", "chat_1");

        var outcome = service.sendNow(id, 9L);
        assertThat(outcome.action()).isEqualTo("QUEUED_AFTER_RUN");
        var row = repository.find(id, 9L).orElseThrow();
        assertThat(row.state()).isEqualTo("PENDING");

        jdbc.update("UPDATE ai_chat_run_snapshot SET finished=TRUE WHERE run_id='run-1'");
        when(submissions.submit(any(), eq(9L), anyString(), anyString()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run-2", "chat_1", null));

        service.dispatchDue();
        service.dispatchDue();

        verify(submissions, times(1)).submit(any(), eq(9L), anyString(), anyString());
        assertThat(repository.find(id, 9L)).isEmpty();
    }

    @Test
    @Disabled("MD-0: old client path calls complete() on a PENDING row; it deletes nothing and the dispatcher sends a second time. "
            + "MD-1 deletes that client path; the replacement is AiChatQueueSendNowTest.")
    void completingAPendingRowAfterSteerLeavesItDispatchable() {
        long id = repository.insert("chat_1", 9L, "127.0.0.1", requestJson("send me once"), Instant.now().minusSeconds(1));

        // This is what the current frontend does after chat.handleSteer() succeeded.
        assertThat(repository.complete(id)).isZero();
        assertThat(repository.find(id, 9L)).isPresent();

        service.dispatchDue();
        verify(submissions).submit(any(), eq(9L), eq("chat-queue-000000000000000000" + id), anyString());
        assertThat(repository.find(id, 9L)).isEmpty();
    }

    @Test
    void attachmentRowStaysQueuedWhenSentWhileRunning() {
        long id = repository.insert("chat_1", 9L, "127.0.0.1",
                attachmentRequestJson("inspect the log", "attachment-1"), Instant.now());
        unfinishedRun("run-1", "chat_1");

        var outcome = service.sendNow(id, 9L);

        assertThat(outcome.action()).isEqualTo("QUEUED_AFTER_RUN");
        assertThat(outcome.delivery()).isEqualTo("queue");
        var row = repository.find(id, 9L).orElseThrow();
        assertThat(row.state()).isEqualTo("PENDING");
        assertThat(row.requestJson()).contains("attachment-1");
        verify(submissions, never()).submit(any(), anyLong(), anyString(), anyString());
    }

    /*
     * MD-3 replaced the old in-memory cap (which silently dropped the oldest) with the
     * shared durable count. The HTTP 429 path is covered in ChatSteerServiceTest.
     */
    @Test
    void pendingCountCountsQueueAndSteerRowsWithoutDroppingEither() {
        SteerRunFixture.start(jdbc, "chat_1", "run-1", 9L);
        for (int i = 1; i <= 10; i++) {
            repository.insert("chat_1", 9L, "127.0.0.1", requestJson("queue-" + i),
                    Instant.now(), AiChatQueueRepository.DELIVERY_QUEUE);
            repository.insert("chat_1", 9L, "127.0.0.1", requestJson("steer-" + i),
                    Instant.now(), AiChatQueueRepository.DELIVERY_STEER);
        }

        assertThat(repository.pendingCount("chat_1", 9L)).isEqualTo(20);
        assertThat(repository.list(9L, "chat_1")).hasSize(20)
                .extracting(AiChatQueueRepository.Row::delivery)
                .contains("queue", "steer");
    }

    private AiChatSession session(String id) {
        AiChatSession session = new AiChatSession();
        session.setId(id);
        session.setUserId(9L);
        session.setProvider("default");
        session.setTitle("test");
        return session;
    }

    private void waitingContinuation(String sessionId) {        jdbc.update("INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,"
                        + "wait_ref,pending_tool_call_id,pending_tool_name,state,version,payload_version,"
                        + "context_fingerprint,created_at,expires_at) "
                        + "VALUES(?,?,9,'run-0','MAIN','QUESTION',?, 'call-1','askUser','WAITING',1,1,"
                        + "'fingerprint',CURRENT_TIMESTAMP(6),DATEADD('HOUR',1,CURRENT_TIMESTAMP(6)))",
                "continuation-" + sessionId, sessionId, "question-" + sessionId);
    }

    private void unfinishedRun(String runId, String sessionId) {
        jdbc.update("INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,"
                        + "content,content_truncated,events_json,finished) VALUES(?,?,'RUNNING',0,0,'',FALSE,'[]',FALSE)",
                runId, sessionId);
    }

    private String requestJson(String message) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId("chat_1");
        request.setMessage(message);
        try {
            return json.writeValueAsString(request);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String attachmentRequestJson(String message, String attachmentId) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId("chat_1");
        request.setMessage(message);
        request.setAttachmentIds(List.of(attachmentId));
        try {
            return json.writeValueAsString(request);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
