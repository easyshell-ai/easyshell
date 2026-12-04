package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.support.ChatContinuationSchema;
import db.support.ChatQueueDeliverySchema;
import db.support.ChatQueueSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChatSteerService durable two-phase steer")
class ChatSteerServiceTest {
    private static final String SESSION = "chat_1";
    private static final long USER = 9L;

    @Mock private AiChatSessionRepository sessions;
    @Mock private AiLegacySessionWriter writer;
    @Mock private SessionDeliveryGate gate;
    @Mock private AiChatRuns runs;
    @Mock private LiteUserAccess users;

    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong messageIds = new AtomicLong(100);
    private AiChatQueueRepository queue;
    private ChatSteerService service;
    private AiChatSession session;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:steer_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "");
        try (var connection = dataSource.getConnection()) {
            ChatQueueSchema.install(connection);
            ChatQueueDeliverySchema.install(connection);
            ChatContinuationSchema.install(connection);
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE ai_chat_run_snapshot (run_id VARCHAR(64) NOT NULL, "
                        + "session_id VARCHAR(64) NOT NULL, status VARCHAR(32) NOT NULL, "
                        + "oldest_sequence BIGINT NOT NULL, latest_sequence BIGINT NOT NULL, "
                        + "content LONGTEXT NOT NULL, content_truncated BOOLEAN NOT NULL, "
                        + "events_json LONGTEXT NOT NULL, finished BOOLEAN NOT NULL, "
                        + "assistant_message_id BIGINT NULL)");
            }
        }
        queue = new AiChatQueueRepository(new JdbcTemplate(dataSource));
        service = new ChatSteerService(queue, sessions, writer, gate, runs, users, json);
        session = new AiChatSession();
        session.setId(SESSION);
        session.setUserId(USER);
        session.setProvider("default");
        session.setTitle("test");
        lenient().when(sessions.findByIdForUpdate(SESSION)).thenReturn(Optional.of(session));
        lenient().when(writer.saveUserMessage(eq(SESSION), anyString(), eq(List.of()), eq(USER), isNull()))
                .thenAnswer(invocation -> {
                    AiChatMessage message = new AiChatMessage();
                    message.setSessionId(SESSION);
                    message.setRole("user");
                    message.setContent(invocation.getArgument(1));
                    message.setId(messageIds.incrementAndGet());
                    return message;
                });
    }

    @Test
    void openRunAcceptsSteerWithoutWritingHistory() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        when(runs.deliverySettings(SESSION)).thenReturn(new AiChatRuns.DeliverySettings(
                "run-provider", "run-model", List.of("host-1"), "PLAN", "expert", true));

        AiChatRequest request = request("steer me");
        request.setExecutionMode(ChatExecutionMode.BUILD);

        var vo = service.offer(SESSION, request, USER, "127.0.0.1");

        assertThat(vo.delivery()).isEqualTo("steer");
        assertThat(vo.state()).isEqualTo("PENDING");
        var row = queue.find(vo.id(), USER).orElseThrow();
        assertThat(row.delivery()).isEqualTo("steer");
        assertThat(row.requestJson()).contains("run-provider", "run-model", "host-1", "PLAN");
        verifyNoInteractions(writer);
        assertThat(request.getExecutionMode()).isEqualTo(ChatExecutionMode.PLAN);
    }

    @Test
    void attachmentOrClosingRunFallsBackToQueueWithTheRunExecutionMode() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        when(runs.deliverySettings(SESSION)).thenReturn(planSettings());
        AiChatRequest withAttachment = request("look at this");
        withAttachment.setAttachmentIds(List.of("attachment-1"));

        var attachment = service.offer(SESSION, withAttachment, USER, "127.0.0.1");
        assertThat(attachment.delivery()).isEqualTo("queue");
        assertThat(queue.find(attachment.id(), USER).orElseThrow().requestJson())
                .contains("\"executionMode\":\"PLAN\"");

        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, false, false, true, false, false));
        var closing = service.offer(SESSION, request("too late"), USER, "127.0.0.1");
        assertThat(closing.delivery()).isEqualTo("queue");
        var closingRow = queue.find(closing.id(), USER).orElseThrow();
        assertThat(closingRow.delivery()).isEqualTo("queue");
        assertThat(closingRow.requestJson()).contains("\"executionMode\":\"PLAN\"");
        verifyNoInteractions(writer);
    }

    @Test
    void waitingInputFallbackKeepsRecentPlanSettings() {
        useFinishedRun(planSettings(), true);
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, false, false, false, true, false));

        var offered = service.offer(SESSION, request("old body while waiting"), USER, "127.0.0.1");

        assertThat(offered.delivery()).isEqualTo("queue");
        assertThat(queue.find(offered.id(), USER).orElseThrow().requestJson())
                .contains("\"executionMode\":\"PLAN\"");
    }

    @Test
    void resourceSelectionQueuesANewTurnWithoutInheritingTheActiveRunScope() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        String message = "@knowledge:kb_team Check the handbook";
        var offered = service.offer(SESSION, request(message), USER, "127.0.0.1");

        assertThat(offered.delivery()).isEqualTo("queue");
        assertThat(offered.message()).isEqualTo(message);
        verify(runs, never()).deliverySettings(SESSION);
        verifyNoInteractions(writer);
    }

    @Test
    void finishedRunFallbackKeepsRecentPlanSettings() {
        useFinishedRun(planSettings(), false);
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, false, true, false, false, false));

        var offered = service.offer(SESSION, request("old body after run"), USER, "127.0.0.1");

        assertThat(offered.delivery()).isEqualTo("queue");
        assertThat(queue.find(offered.id(), USER).orElseThrow().requestJson())
                .contains("\"executionMode\":\"PLAN\"");
    }

    @Test
    void sessionWithoutAnyRunKeepsTheRequestsOwnDefaultMode() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, false, true, false, false, false));
        when(runs.deliverySettings(SESSION)).thenReturn(null);
        AiChatRequest request = request("new session");

        var offered = service.offer(SESSION, request, USER, "127.0.0.1");

        assertThat(offered.delivery()).isEqualTo("queue");
        assertThat(queue.find(offered.id(), USER).orElseThrow().requestJson())
                .contains("\"executionMode\":\"BUILD\"");
    }

    @Test
    void oversizedSteerRequestIsRejectedBeforeInsert() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        AiChatRequest request = request("hello");
        request.setModel("x".repeat(300_000));

        assertThatThrownBy(() -> service.offer(SESSION, request, USER, "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(400));
        assertThat(queue.list(USER, SESSION)).isEmpty();
    }

    @Test
    void twentyFirstMessageIsRejectedWithoutDroppingTheFirstTwenty() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        for (int i = 1; i <= 20; i++) {
            assertThat(service.offer(SESSION, request("steer-" + i), USER, "127.0.0.1").id()).isPositive();
        }

        assertThatThrownBy(() -> service.offer(SESSION, request("steer-21"), USER, "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(429));
        assertThat(queue.pendingCount(SESSION, USER)).isEqualTo(20);
        assertThat(queue.list(USER, SESSION).stream().map(AiChatQueueRepository.Row::requestJson).toList())
                .allMatch(text -> text.contains("steer-"));
    }

    @Test
    void phaseAWritesOneHistoryRowThenPhaseBDeletesIt() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        var offered = service.offer(SESSION, request("please use token=secret-123"), USER, "127.0.0.1");

        var claimed = service.claimPending(SESSION);

        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).text()).isEqualTo("please use token=secret-123");
        assertThat(queue.find(offered.id(), USER).orElseThrow().state()).isEqualTo("SENDING");
        verify(writer, times(1)).saveUserMessage(SESSION, "please use token=secret-123",
                List.of(), USER, null);

        var applied = service.confirmDelivered(claimed);

        assertThat(applied).containsExactlyElementsOf(claimed);
        assertThat(queue.find(offered.id(), USER)).isEmpty();
        verify(writer, times(1)).saveUserMessage(anyString(), anyString(), any(), anyLong(), any());
    }

    @Test
    void modelFailureFailsSendingRowsAndNeverResendsThem() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        var offered = service.offer(SESSION, request("model died"), USER, "127.0.0.1");
        var claimed = service.claimPending(SESSION);

        service.completeRun(SESSION, "FAILED", false);

        var failed = queue.find(offered.id(), USER).orElseThrow();
        assertThat(failed.state()).isEqualTo("FAILED");
        assertThat(failed.delivery()).isEqualTo("steer");
        assertThat(claimed).hasSize(1);
        verify(writer, times(1)).saveUserMessage(anyString(), anyString(), any(), anyLong(), any());
    }

    @Test
    void userStopConvertsPendingSteersToQueuePending() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        var first = service.offer(SESSION, request("first"), USER, "127.0.0.1");
        var second = service.offer(SESSION, request("second"), USER, "127.0.0.1");

        service.completeRun(SESSION, "CANCELLED", true);

        for (var row : List.of(first, second)) {
            var converted = queue.find(row.id(), USER).orElseThrow();
            assertThat(converted.delivery()).isEqualTo("queue");
            assertThat(converted.state()).isEqualTo("PENDING");
        }
        verifyNoInteractions(writer);
    }

    @Test
    void failedPendingSteerRetriesAsQueueOnce() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        var offered = service.offer(SESSION, request("retry me"), USER, "127.0.0.1");

        service.completeRun(SESSION, "FAILED", false);
        assertThat(queue.find(offered.id(), USER).orElseThrow().state()).isEqualTo("FAILED");

        assertThat(queue.retry(offered.id(), USER)).isEqualTo(1);
        var retried = queue.find(offered.id(), USER).orElseThrow();
        assertThat(retried.delivery()).isEqualTo("queue");
        assertThat(retried.state()).isEqualTo("PENDING");
        assertThat(queue.retry(offered.id(), USER)).isZero();
    }

    @Test
    void startupRecoveryFailsPendingAndSendingWithoutAutomaticResend() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
        var pending = service.offer(SESSION, request("pending"), USER, "127.0.0.1");
        var sending = service.offer(SESSION, request("sending"), USER, "127.0.0.1");
        assertThat(queue.claimSteer(sending.id())).isTrue();
        // Only mark the selected row SENDING; Phase A would have written its history first.
        assertThat(queue.find(sending.id(), USER).orElseThrow().state()).isEqualTo("SENDING");

        service.recoverSession(SESSION);

        var pendingRow = queue.find(pending.id(), USER).orElseThrow();
        assertThat(pendingRow.delivery()).isEqualTo("queue");
        assertThat(pendingRow.state()).isEqualTo("FAILED");
        var sendingRow = queue.find(sending.id(), USER).orElseThrow();
        assertThat(sendingRow.delivery()).isEqualTo("steer");
        assertThat(sendingRow.state()).isEqualTo("FAILED");
        assertThat(sendingRow.lastError()).isEqualTo(ChatSteerService.RESTART_SENDING_ERROR);
        verify(writer, never()).saveUserMessage(anyString(), anyString(), any(), anyLong(), any());
    }

    private AiChatRuns.DeliverySettings planSettings() {
        return new AiChatRuns.DeliverySettings("run-provider", "run-model", List.of("host-1"),
                "PLAN", "expert", true);
    }

    private void useFinishedRun(AiChatRuns.DeliverySettings settings, boolean waitingInput) {
        AiChatRuns durable = new AiChatRuns();
        var lifetime = new com.easyshell.server.ai.orchestrator.OrchestrationRun();
        if (waitingInput) lifetime.markWaitingInput();
        var finalized = new java.util.concurrent.CompletableFuture<Void>();
        durable.start(SESSION, reactor.core.publisher.Flux.never(), finalized, () -> lifetime,
                ignored -> { }, settings);
        finalized.complete(null);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "runs", durable);
    }

    private AiChatRequest request(String message) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(SESSION);
        request.setMessage(message);
        return request;
    }

}
