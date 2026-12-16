package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.common.exception.BusinessException;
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
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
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
import static org.mockito.Mockito.mock;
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
    private static final long OTHER = 19L;
    private static final String RUN = "run-1";

    @Mock private AiChatSessionRepository sessions;
    @Mock private AiLegacySessionWriter writer;
    @Mock private SessionDeliveryGate gate;
    @Mock private AiChatRuns runs;
    @Mock private LiteUserAccess users;

    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong messageIds = new AtomicLong(100);
    private JdbcTemplate jdbc;
    private OrchestrationRun execution;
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
        queue = new AiChatQueueRepository(jdbc);
        service = new ChatSteerService(queue, sessions, writer, gate, runs, users, json);
        session = new AiChatSession();
        session.setId(SESSION);
        session.setUserId(USER);
        session.setProvider("default");
        session.setTitle("test");
        execution = new OrchestrationRun(RUN);
        execution.bindSession(SESSION, ignored -> { });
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

    private void openRun(long actor) {
        SteerRunFixture.start(jdbc, SESSION, RUN, actor);
        lenient().when(runs.activeRunId(SESSION)).thenReturn(RUN);
        lenient().when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, true, false, true, false, false));
    }

    private void linkReport(long id, long actor) {
        jdbc.update("""
                INSERT INTO ai_chat_subagent_notification(notification_id,parent_session_id,child_session_id,
                    child_run_id,user_id,agent_name,description,terminal_status,result_body,state,queue_item_id)
                VALUES(?,?,'child',?,?,'worker','check','COMPLETED','original result','DELIVERED',?)
                """, "notification-" + id, SESSION, "child-run-" + id, actor, id);
    }

    @Test
    void sessionOwnerCannotSteerAnotherActorsRunOrInheritItsSettings() throws Exception {
        openRun(OTHER);
        lenient().when(runs.deliverySettings(SESSION, RUN)).thenReturn(planSettings());

        var offered = service.offer(SESSION, request("owner follow-up"), USER, "127.0.0.1");
        var claimed = execution.call(() -> service.claimPending(SESSION, execution::snapshotSegment));

        assertThat(claimed.steers()).isEmpty();
        assertThat(offered.delivery()).isEqualTo("queue");
        var row = queue.find(offered.id(), USER).orElseThrow();
        assertThat(row.state()).isEqualTo("PENDING");
        assertThat(row.requestJson()).doesNotContain("run-provider", "run-model", "host-1", "expert");
        assertThat(json.readValue(row.requestJson(), AiChatRequest.class).getExecutionMode())
                .isEqualTo(ChatExecutionMode.BUILD);
        verifyNoInteractions(writer);

        var submissions = mock(AiChatSubmissionService.class);
        var dispatcher = new AiChatQueueService(queue, sessions, users, json, submissions);
        dispatcher.dispatchSession(SESSION);
        verifyNoInteractions(submissions);
        SteerRunFixture.finish(jdbc, RUN);
        when(submissions.submit(any(), eq(USER), anyString(), eq("127.0.0.1")))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "owner-run", SESSION, null));
        dispatcher.dispatchSession(SESSION);
        verify(submissions).submit(any(), eq(USER), anyString(), eq("127.0.0.1"));
        assertThat(queue.find(offered.id(), USER)).isEmpty();
    }

    @Test
    void sendNowCannotPromoteAnotherActorsMessage() throws Exception {
        openRun(OTHER);
        long id = queue.insert(SESSION, USER, "127.0.0.1", json.writeValueAsString(request("queued")), Instant.now());
        var queueService = new AiChatQueueService(queue, sessions, users, json, null, gate, null);

        assertThat(queueService.sendNow(id, USER).action()).isEqualTo("REJECTED");
        assertThat(queue.find(id, USER).orElseThrow().delivery()).isEqualTo("queue");
        assertThat(execution.call(() -> service.claimPending(SESSION))).isEmpty();
        verifyNoInteractions(writer);
    }

    @Test
    void legacyUnboundSteersCannotTriggerAPlanTurnOrSealHistoryOnClose() throws Exception {
        openRun(USER);
        for (long user : List.of(USER, OTHER)) {
            long id = queue.insert(SESSION, user, "127.0.0.1", json.writeValueAsString(request("old steer")), Instant.now());
            jdbc.update("UPDATE ai_chat_queued_message SET delivery='steer' WHERE id=?", id);
        }
        when(runs.tryBeginClosing(SESSION)).thenReturn(true);

        assertThat(execution.call(() -> service.hasPending(SESSION))).isFalse();
        var closed = execution.call(() -> service.closeAndClaim(SESSION, () -> {
            throw new AssertionError("An unbound steer must not seal assistant history");
        }));
        assertThat(closed.steers()).isEmpty();
        verifyNoInteractions(writer);
    }

    @Test
    void claimRechecksTheDurableActorBeforeWritingOrSealing() {
        openRun(USER);
        var offered = service.offer(SESSION, request("owner instruction"), USER, "127.0.0.1");
        jdbc.update("UPDATE ai_chat_turn SET user_id=? WHERE active_run_id=?", OTHER, RUN);

        assertThat(execution.call(() -> service.hasPending(SESSION))).isFalse();
        assertThat(execution.call(() -> service.claimPending(SESSION, () -> {
            throw new AssertionError("A foreign steer must not seal assistant history");
        })).steers()).isEmpty();
        service.completeRun(SESSION, "COMPLETED", false);
        assertThat(queue.find(offered.id(), USER).orElseThrow().delivery()).isEqualTo("queue");
        verifyNoInteractions(writer);
    }

    @Test
    void missingOrAmbiguousRunEvidenceDisablesSteeringAtOfferAndClaim() {
        openRun(USER);
        var first = service.offer(SESSION, request("before ambiguity"), USER, "127.0.0.1");
        SteerRunFixture.start(jdbc, SESSION, "run-2", OTHER);
        assertThat(service.offer(SESSION, request("ambiguous"), USER, "127.0.0.1").delivery()).isEqualTo("queue");
        assertThat(execution.call(() -> service.claimPending(SESSION))).isEmpty();

        SteerRunFixture.finish(jdbc, "run-2");
        jdbc.update("DELETE FROM ai_chat_run_attempt WHERE run_id=?", RUN);
        assertThat(service.offer(SESSION, request("missing attempt"), USER, "127.0.0.1").delivery()).isEqualTo("queue");
        assertThat(execution.call(() -> service.claimPending(SESSION))).isEmpty();
        assertThat(queue.find(first.id(), USER).orElseThrow().state()).isEqualTo("PENDING");
        verifyNoInteractions(writer);
    }

    @Test
    void staleCallbackCannotCloseSuccessorAndSuccessorOnlyConsumesItsOwnPromotion() throws Exception {
        openRun(USER);
        var stale = service.offer(SESSION, request("old run"), USER, "127.0.0.1");
        SteerRunFixture.finish(jdbc, RUN);
        SteerRunFixture.start(jdbc, SESSION, "run-2", USER);
        var next = new OrchestrationRun("run-2");
        next.bindSession(SESSION, ignored -> { });
        when(runs.activeRunId(SESSION)).thenReturn("run-2");
        long promoted = queue.insert(SESSION, USER, null, json.writeValueAsString(request("new run")), Instant.now());
        assertThat(queue.promoteToSteer(promoted, USER)).isOne();

        assertThat(service.claimPending(SESSION)).isEmpty();
        assertThat(execution.call(() -> service.closeAndClaim(SESSION))).isEmpty();
        service.onRunEnded(new ChatRunEndedEvent(SESSION, RUN, "COMPLETED", false, false));
        verify(runs, never()).tryBeginClosing(SESSION);
        when(runs.tryBeginClosing(SESSION)).thenReturn(true);
        assertThat(next.call(() -> service.hasPending(SESSION))).isTrue();
        assertThat(next.call(() -> service.closeAndClaim(SESSION)))
                .extracting(ChatSteerService.SteerItem::rowId).containsExactly(promoted);
        assertThat(queue.find(stale.id(), USER).orElseThrow().state()).isEqualTo("PENDING");
        verify(writer).saveUserMessage(SESSION, "new run", List.of(), USER, null);
    }

    @Test
    void backgroundReportsCanOnlyJoinTheMatchingActorsRun() throws Exception {
        openRun(USER);
        long foreign = queue.insert(SESSION, OTHER, null, json.writeValueAsString(request("foreign report")),
                Instant.now(), AiChatQueueRepository.DELIVERY_STEER);
        long own = queue.insert(SESSION, USER, null, json.writeValueAsString(request("my report")),
                Instant.now(), AiChatQueueRepository.DELIVERY_STEER);
        linkReport(foreign, OTHER);
        linkReport(own, USER);

        assertThat(queue.find(foreign, OTHER).orElseThrow().delivery()).isEqualTo("queue");
        var claimed = execution.call(() -> service.claimPending(SESSION));
        assertThat(claimed).extracting(ChatSteerService.SteerItem::rowId).containsExactly(own);
        assertThat(claimed.get(0).report()).isTrue();
        assertThat(claimed.get(0).text()).contains("<background-result", "original result").doesNotContain("my report");
    }

    @Test
    void legacyReportCannotBeEditedTakenPromotedOrUsedToCancelAWaitingQuestion() throws Exception {
        openRun(USER);
        long id = queue.insert(SESSION, USER, null, json.writeValueAsString(request("legacy")), Instant.now());
        linkReport(id, USER);
        var submissions = mock(AiChatSubmissionService.class);
        var dispatcher = new AiChatQueueService(queue, sessions, users, json, submissions, gate, null);

        assertThat(dispatcher.list(USER, SESSION)).isEmpty();
        assertThatThrownBy(() -> dispatcher.edit(id, USER, "replacement")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> dispatcher.take(id, USER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> dispatcher.dispatchNow(id, USER)).isInstanceOf(BusinessException.class);
        assertThat(dispatcher.sendNow(id, USER).action()).isEqualTo("REJECTED");
        assertThat(queue.take(id, USER)).isFalse();
        assertThat(queue.promoteToSteer(id, USER)).isZero();
        assertThat(queue.edit(id, USER, "{}")).isZero();
        assertThat(queue.dispatchNow(id, USER)).isZero();
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, false, false, false, true, false));
        assertThat(dispatcher.sendNow(id, USER).action()).isEqualTo("REJECTED");
        assertThat(queue.find(id, USER).orElseThrow().state()).isEqualTo("PENDING");
        queue.fail(id, "failed");
        assertThatThrownBy(() -> dispatcher.retry(id, USER)).isInstanceOf(BusinessException.class);
        assertThat(queue.retry(id, USER)).isZero();
        verifyNoInteractions(submissions);
    }

    @Test
    void dispatchUsesOutboxProvenanceEvenForEditedLegacyPayloadAndIdenticalHumanText() throws Exception {
        var legacy = request("@knowledge:kb_test replacement");
        legacy.setEnableTools(true);
        legacy.setConnectorId("connector");
        legacy.setIncidentRef("incident");
        legacy.setTargetAgentIds(List.of("target"));
        legacy.setPlanConfirmed(true);
        long id = queue.insert(SESSION, USER, "client", json.writeValueAsString(legacy), Instant.now());
        linkReport(id, USER);
        String sameText = queue.reportContext(queue.find(id, USER).orElseThrow()).orElseThrow();
        var human = request(sameText);
        human.setEnableTools(true);
        human.setConnectorId("user-selected");
        queue.insert(SESSION, USER, "subagent-report", json.writeValueAsString(human), Instant.now());
        var submissions = mock(AiChatSubmissionService.class);
        var dispatcher = new AiChatQueueService(queue, sessions, users, json, submissions);
        when(submissions.submit(any(), eq(USER), anyString(), anyString()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run", SESSION, null));

        dispatcher.dispatchSession(SESSION);
        dispatcher.dispatchSession(SESSION);

        var sent = ArgumentCaptor.forClass(AiChatRequest.class);
        verify(submissions, times(2)).submit(sent.capture(), eq(USER), anyString(), anyString());
        var report = sent.getAllValues().get(0);
        assertThat(report.getMessage()).isEqualTo(sameText).contains("original result");
        assertThat(report.isSiteSubmission()).isFalse();
        assertThat(report.getEnableTools()).isFalse();
        assertThat(report.getConnectorId()).isNull();
        assertThat(report.getIncidentRef()).isNull();
        assertThat(report.getTargetAgentIds()).isNull();
        assertThat(report.getPlanConfirmed()).isNull();
        var user = sent.getAllValues().get(1);
        assertThat(user.getMessage()).isEqualTo(sameText);
        assertThat(user.isQueuedChat()).isTrue();
        assertThat(user.getEnableTools()).isTrue();
        assertThat(user.getConnectorId()).isEqualTo("user-selected");
    }

    @Test
    void priorManualPromotionCannotAttachAReportToAnUnrelatedRun() {
        openRun(USER);
        var offered = service.offer(SESSION, request("old promoted report"), USER, "client");
        linkReport(offered.id(), USER);

        assertThat(execution.call(() -> service.hasPending(SESSION))).isFalse();
        assertThat(execution.call(() -> service.claimPending(SESSION))).isEmpty();
        verifyNoInteractions(writer);
    }

    @Test
    void inconsistentReportAssociationFailsClosedInsteadOfFallingBackToHumanDispatch() throws Exception {
        long id = queue.insert(SESSION, USER, "client", json.writeValueAsString(request("legacy")), Instant.now());
        linkReport(id, OTHER);
        var submissions = mock(AiChatSubmissionService.class);
        new AiChatQueueService(queue, sessions, users, json, submissions).dispatchSession(SESSION);
        assertThat(queue.find(id, USER).orElseThrow().state()).isEqualTo("FAILED");
        verifyNoInteractions(submissions);
    }

    @Test
    void openRunAcceptsSteerWithoutWritingHistory() {
        openRun(USER);
        when(runs.deliverySettings(SESSION, RUN)).thenReturn(planSettings());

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
        openRun(USER);
        when(runs.deliverySettings(SESSION, RUN)).thenReturn(planSettings());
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
    void implicitReadRequestsCannotJoinAnActiveActionEvenThroughPromotionOrLegacyClaims() {
        openRun(USER);
        var dispatcher = new AiChatQueueService(queue, sessions, users, json, null, gate, null);
        for (var query : List.of("Summarize the deployment Skill", "昨天有哪些告警？", "What does the manual say?",
                "查看本次聊天的资料", "Run a search for the deployment guide", "第二条呢？", "继续")) {
            var offered = service.offer(SESSION, request(query), USER, "127.0.0.1");
            assertThat(offered.delivery()).isEqualTo("queue");
            assertThat(offered.message()).isEqualTo(query);
            dispatcher.sendNow(offered.id(), USER);
            assertThat(queue.find(offered.id(), USER).orElseThrow().delivery()).isEqualTo("queue");
            assertThat(queue.promoteToSteer(offered.id(), USER)).isOne();
            assertThat(execution.call(() -> service.claimPending(SESSION))).isEmpty();
            var deferred = queue.find(offered.id(), USER).orElseThrow();
            assertThat(deferred.delivery()).isEqualTo("queue");
            assertThat(deferred.state()).isEqualTo("PENDING");
        }
        verifyNoInteractions(writer);
    }

    @Test
    void resourceSelectionQueuesANewTurnWithoutInheritingTheActiveRunScope() {
        openRun(USER);
        String message = "@knowledge:kb_team Check the handbook";
        var offered = service.offer(SESSION, request(message), USER, "127.0.0.1");

        assertThat(offered.delivery()).isEqualTo("queue");
        assertThat(offered.message()).isEqualTo(message);
        verify(runs, never()).deliverySettings(eq(SESSION), anyString());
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
    void finishedRunOfAnotherActorCannotSupplyQueueSettings() {
        useFinishedRun(planSettings(), false);
        jdbc.update("UPDATE ai_chat_turn SET user_id=?", OTHER);
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, false, true, false, false, false));

        var offered = service.offer(SESSION, request("new turn"), USER, "127.0.0.1");
        assertThat(queue.find(offered.id(), USER).orElseThrow().requestJson())
                .doesNotContain("run-provider", "run-model", "host-1", "expert", "PLAN");
    }

    @Test
    void sessionWithoutAnyRunKeepsTheRequestsOwnDefaultMode() {
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, false, true, false, false, false));
        when(runs.deliverySource(SESSION)).thenReturn(null);
        AiChatRequest request = request("new session");

        var offered = service.offer(SESSION, request, USER, "127.0.0.1");

        assertThat(offered.delivery()).isEqualTo("queue");
        assertThat(queue.find(offered.id(), USER).orElseThrow().requestJson())
                .contains("\"executionMode\":\"BUILD\"");
    }

    @Test
    void oversizedSteerRequestIsRejectedBeforeInsert() {
        openRun(USER);
        AiChatRequest request = request("hello");
        request.setModel("x".repeat(300_000));

        assertThatThrownBy(() -> service.offer(SESSION, request, USER, "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(400));
        assertThat(queue.list(USER, SESSION)).isEmpty();
    }

    @Test
    void twentyFirstMessageIsRejectedWithoutDroppingTheFirstTwenty() {
        openRun(USER);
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
        openRun(USER);
        var offered = service.offer(SESSION, request("please use token=secret-123"), USER, "127.0.0.1");

        var claimed = execution.call(() -> service.claimPending(SESSION));

        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).report()).isFalse();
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
        openRun(USER);
        var offered = service.offer(SESSION, request("model died"), USER, "127.0.0.1");
        var claimed = execution.call(() -> service.claimPending(SESSION));

        service.completeRun(SESSION, "FAILED", false);

        var failed = queue.find(offered.id(), USER).orElseThrow();
        assertThat(failed.state()).isEqualTo("FAILED");
        assertThat(failed.delivery()).isEqualTo("steer");
        assertThat(claimed).hasSize(1);
        verify(writer, times(1)).saveUserMessage(anyString(), anyString(), any(), anyLong(), any());
    }

    @Test
    void userStopConvertsPendingSteersToQueuePending() {
        openRun(USER);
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
    void failedPendingSteerRetriesAsQueueOnce() throws Exception {
        openRun(USER);
        var offered = service.offer(SESSION, request("retry me"), USER, "127.0.0.1");

        service.completeRun(SESSION, "FAILED", false);
        assertThat(queue.find(offered.id(), USER).orElseThrow().state()).isEqualTo("FAILED");

        assertThat(queue.retry(offered.id(), USER)).isEqualTo(1);
        var retried = queue.find(offered.id(), USER).orElseThrow();
        assertThat(retried.delivery()).isEqualTo("queue");
        assertThat(retried.state()).isEqualTo("PENDING");
        assertThat(json.readValue(retried.requestJson(), AiChatRequest.class).getMessage()).isEqualTo("retry me");
        assertThat(queue.retry(offered.id(), USER)).isZero();
    }

    @Test
    void startupRecoveryFailsPendingAndSendingWithoutAutomaticResend() {
        openRun(USER);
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
        var lifetime = new OrchestrationRun();
        if (waitingInput) lifetime.markWaitingInput();
        var finalized = new java.util.concurrent.CompletableFuture<Void>();
        var started = durable.start(SESSION, reactor.core.publisher.Flux.never(), finalized, () -> lifetime,
                ignored -> { }, settings);
        finalized.complete(null);
        SteerRunFixture.start(jdbc, SESSION, started.runId(), USER);
        SteerRunFixture.finish(jdbc, started.runId());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "runs", durable);
    }

    private AiChatRequest request(String message) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(SESSION);
        request.setMessage(message);
        return request;
    }

}
