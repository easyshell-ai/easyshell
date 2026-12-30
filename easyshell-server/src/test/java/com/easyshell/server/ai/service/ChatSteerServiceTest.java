package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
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
import static org.mockito.Mockito.reset;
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

    @Mock private AiLegacySessionWriter writer;
    @Mock private SessionDeliveryGate gate;
    @Mock private AiChatRuns runs;
    @Mock private LiteUserAccess users;

    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong messageIds = new AtomicLong(100);
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private OrchestrationRun execution;
    private AiChatQueueRepository queue;
    private ChatSteerService service;
    private AiChatQueueRepository.DeliverySession session;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(?,'steer','x','USER',1)", USER);
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES(?,3)", USER);
        queue = new AiChatQueueRepository(jdbc);
        service = new ChatSteerService(queue, writer, gate, runs, users, json);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,provider) VALUES(?,?,'test',0,'default')",
                SESSION, USER);
        session = queue.requireSession(SESSION);
        execution = new OrchestrationRun(RUN);
        execution.bindSession(SESSION, ignored -> { });
        lenient().when(writer.saveUserMessage(eq(SESSION), anyString(), eq(List.of()), eq(USER), isNull()))
                .thenAnswer(invocation -> {
                    AiChatMessage message = new AiChatMessage();
                    message.setSessionId(SESSION);
                    message.setRole("user");
                    message.setContent(invocation.getArgument(1));
                    message.setId(messageIds.incrementAndGet());
                    jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(?,?,'user',?)",
                            message.getId(), SESSION, message.getContent());
                    return message;
                });
    }

    @AfterEach
    void close() {
        jdbc.execute("SHUTDOWN");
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
    void pendingHumanSteerIsDeferredIfAnIncidentOwnsTheTranscriptAtClaim() throws Exception {
        openRun(USER);
        var offered = service.offer(SESSION, request("follow-up"), USER, "ip");
        assertThat(offered.delivery()).isEqualTo("steer");
        jdbc.update("""
                INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(1,1,1,1,?,'{}','FIRING',?,'{}','{}','[]',NOW(),NOW())
                """, USER, SESSION);
        var claimed = execution.call(() -> service.claimPending(SESSION, execution::snapshotSegment));
        assertThat(claimed.steers()).isEmpty();
        assertThat(queue.find(offered.id(), USER).orElseThrow().delivery()).isEqualTo("queue");
        verifyNoInteractions(writer);
    }

    @Test
    void oldPromotionWithAnAttachmentIsDeferredBeforeSealingOrWritingAnyHistory() throws Exception {
        openRun(USER);
        var input = request("attached");
        input.setAttachmentIds(List.of("file-1"));
        long id = queue.insert(SESSION, USER, "ip", json.writeValueAsString(input), Instant.now());
        assertThat(queue.promoteToSteer(id, USER)).isOne();
        var claimed = execution.call(() -> service.claimPending(SESSION, () -> {
            throw new AssertionError("An attachment needs its own turn");
        }));
        assertThat(claimed.steers()).isEmpty();
        var deferred = queue.find(id, USER).orElseThrow();
        assertThat(deferred.delivery()).isEqualTo("queue");
        assertThat(json.readValue(deferred.requestJson(), AiChatRequest.class).getAttachmentIds()).containsExactly("file-1");
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_input")).isEmpty();
        verifyNoInteractions(writer);
    }

    @Test
    void pendingSteerCannotWriteAfterTheRootChangesOwner() {
        openRun(USER);
        var accepted = service.offer(SESSION, request("private"), USER, "ip");
        jdbc.update("UPDATE ai_chat_session SET user_id=? WHERE id=?", OTHER, SESSION);
        var result = execution.call(() -> service.claimPending(SESSION, () -> {
            throw new AssertionError("A rejected steer must not seal history");
        }));
        assertThat(result.steers()).isEmpty();
        assertThat(queue.find(accepted.id(), USER).orElseThrow().state()).isEqualTo("FAILED");
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_input")).isEmpty();
        verifyNoInteractions(writer);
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
        var dispatcher = new AiChatQueueService(queue, users, json, submissions);
        dispatcher.dispatchSession(SESSION);
        verifyNoInteractions(submissions);
        SteerRunFixture.finish(jdbc, RUN);
        when(submissions.submit(any(), eq(USER), anyString(), eq("127.0.0.1"), any()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "owner-run", SESSION, null));
        dispatcher.dispatchSession(SESSION);
        verify(submissions).submit(any(), eq(USER), anyString(), eq("127.0.0.1"), any());
        assertThat(queue.find(offered.id(), USER)).isEmpty();
    }

    @Test
    void sendNowAndLateClientCompletionCannotDispatchAnAcceptedSteerAgain() throws Exception {
        openRun(USER);
        when(runs.acceptsSteer(SESSION)).thenReturn(true);
        var submissions = mock(AiChatSubmissionService.class);
        var dispatcher = new AiChatQueueService(queue, users, json, submissions,
                new SessionDeliveryGate(runs, queue), null, null, tx.getTransactionManager());
        long id = queue.insert(SESSION, USER, "ip", json.writeValueAsString(request("once")), Instant.now().minusSeconds(1));

        var promotion = dispatcher.sendNow(id, USER);
        assertThat(promotion.id()).isEqualTo(id);
        assertThat(promotion.action()).isEqualTo("STEER");
        assertThat(promotion.delivery()).isEqualTo("steer");
        assertThatThrownBy(() -> dispatcher.complete(id, USER))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        var claimed = claim().steers();
        assertThat(claimed).extracting(ChatSteerService.SteerItem::rowId).containsExactly(id);
        assertThat(confirm(claimed)).containsExactlyElementsOf(claimed);
        assertThat(confirm(claimed)).isEmpty();
        SteerRunFixture.finish(jdbc, RUN);
        dispatcher.dispatchDue();
        assertThat(queue.list(USER, SESSION)).isEmpty();
        verify(writer).saveUserMessage(SESSION, "once", List.of(), USER, null);
        assertThat(jdbc.queryForList("""
                SELECT queue_item_id FROM ai_chat_input WHERE input_kind='CHAT' AND session_id=? AND run_id=?
                    AND offered_as='queue' AND send_now=TRUE AND delivery='STEER' AND requested_by=? AND message_id=?
                    AND delivered_digest IS NULL
                """, Long.class, SESSION, RUN, USER, claimed.get(0).messageId())).containsExactly(id);
        verifyNoInteractions(submissions);
    }

    @Test
    void sendNowCannotPromoteAnotherActorsMessage() throws Exception {
        openRun(OTHER);
        long id = queue.insert(SESSION, USER, "127.0.0.1", json.writeValueAsString(request("queued")), Instant.now());
        var queueService = new AiChatQueueService(queue, users, json, null, gate, null);

        assertThat(queueService.sendNow(id, USER).action()).isEqualTo("REJECTED");
        assertThat(queue.find(id, USER).orElseThrow().delivery()).isEqualTo("queue");
        assertThat(claim().steers()).isEmpty();
        verifyNoInteractions(writer);
    }

    @Test
    void legacyUnboundSteersCannotTriggerAnotherTurnOrSealHistoryOnClose() throws Exception {
        openRun(USER);
        for (long user : List.of(USER, OTHER)) {
            long id = queue.insert(SESSION, user, "127.0.0.1", json.writeValueAsString(request("old steer")), Instant.now());
            jdbc.update("UPDATE ai_chat_queued_message SET delivery='steer' WHERE id=?", id);
        }
        when(runs.tryBeginClosing(SESSION)).thenReturn(true);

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

        assertThat(execution.call(() -> service.claimPending(SESSION, () -> {
            throw new AssertionError("A foreign steer must not seal assistant history");
        })).steers()).isEmpty();
        completeRun("COMPLETED", false);
        assertThat(queue.find(offered.id(), USER).orElseThrow().delivery()).isEqualTo("queue");
        verifyNoInteractions(writer);
    }

    @Test
    void missingOrAmbiguousRunEvidenceDisablesSteeringAtOfferAndClaim() {
        openRun(USER);
        var first = service.offer(SESSION, request("before ambiguity"), USER, "127.0.0.1");
        SteerRunFixture.start(jdbc, SESSION, "run-2", OTHER);
        assertThat(service.offer(SESSION, request("ambiguous"), USER, "127.0.0.1").delivery()).isEqualTo("queue");
        assertThat(claim().steers()).isEmpty();

        SteerRunFixture.finish(jdbc, "run-2");
        jdbc.update("DELETE FROM ai_chat_run_attempt WHERE run_id=?", RUN);
        assertThat(service.offer(SESSION, request("missing attempt"), USER, "127.0.0.1").delivery()).isEqualTo("queue");
        assertThat(claim().steers()).isEmpty();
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

        assertThat(service.claimPending(SESSION, execution::snapshotSegment).steers()).isEmpty();
        assertThat(execution.call(() -> service.closeAndClaim(SESSION, execution::snapshotSegment)).steers()).isEmpty();
        service.onRunEnded(new ChatRunEndedEvent(SESSION, RUN, "COMPLETED", false, false));
        assertThat(queue.find(stale.id(), USER).orElseThrow().delivery()).isEqualTo("queue");
        verify(runs, never()).tryBeginClosing(SESSION);
        when(runs.tryBeginClosing(SESSION)).thenReturn(true);
        assertThat(next.call(() -> service.closeAndClaim(SESSION, next::snapshotSegment)).steers())
                .extracting(ChatSteerService.SteerItem::rowId).containsExactly(promoted);
        assertThat(queue.find(stale.id(), USER).orElseThrow().state()).isEqualTo("PENDING");
        verify(writer).saveUserMessage(SESSION, "new run", List.of(), USER, null);
    }

    @Test
    void lateFailureAfterBothRunsEndOnlySettlesItsOwnPendingAndSendingRows() {
        openRun(USER);
        var oldSending = service.offer(SESSION, request("old sending"), USER, null);
        assertThat(queue.claimSteer(oldSending.id())).isTrue();
        var oldPending = service.offer(SESSION, request("old pending"), USER, null);
        SteerRunFixture.finish(jdbc, RUN);
        SteerRunFixture.start(jdbc, SESSION, "run-2", USER);
        when(runs.activeRunId(SESSION)).thenReturn("run-2");
        var nextSending = service.offer(SESSION, request("next sending"), USER, null);
        assertThat(queue.claimSteer(nextSending.id())).isTrue();
        var nextPending = service.offer(SESSION, request("next pending"), USER, null);
        SteerRunFixture.finish(jdbc, "run-2");
        reset(runs);

        var before = queue.list(USER, SESSION);
        service.completeRun(SESSION, "FAILED", false);
        service.onRunEnded(new ChatRunEndedEvent(SESSION, null, "FAILED", false, false));
        assertThat(queue.list(USER, SESSION)).isEqualTo(before);
        service.onRunEnded(new ChatRunEndedEvent(SESSION, RUN, "FAILED", false, false));
        completeRun("COMPLETED", false);
        assertThat(queue.find(oldSending.id(), USER).orElseThrow().lastError())
                .isEqualTo(ChatSteerService.SENDING_ENDED_ERROR);
        assertThat(queue.find(oldPending.id(), USER).orElseThrow().lastError())
                .isEqualTo(ChatSteerService.PENDING_ENDED_ERROR);
        assertThat(queue.list(USER, SESSION)).contains(before.get(2), before.get(3));
        verifyNoInteractions(runs);

        service.onRunEnded(new ChatRunEndedEvent(SESSION, "run-2", "COMPLETED", false, false));
        assertThat(queue.find(nextPending.id(), USER).orElseThrow().delivery()).isEqualTo("queue");
        assertThat(queue.find(nextSending.id(), USER).orElseThrow().lastError())
                .isEqualTo(ChatSteerService.SENDING_ENDED_ERROR);
    }

    @Test
    void protectedCleanupOnlyRequeuesLinkedReportsOfTheOriginatingRun() {
        openRun(USER);
        var oldHuman = service.offer(SESSION, request("old human"), USER, null);
        long oldReport = queue.insert(SESSION, USER, null, "{}", Instant.now(), AiChatQueueRepository.DELIVERY_STEER);
        linkReport(oldReport, USER);
        SteerRunFixture.finish(jdbc, RUN);
        SteerRunFixture.start(jdbc, SESSION, "run-2", USER);
        when(runs.activeRunId(SESSION)).thenReturn("run-2");
        var newHuman = service.offer(SESSION, request("new human"), USER, null);
        long newReport = queue.insert(SESSION, USER, null, "{}", Instant.now(), AiChatQueueRepository.DELIVERY_STEER);
        linkReport(newReport, USER);
        var access = mock(AiSessionAccess.class);
        when(access.isInvestigation(SESSION)).thenReturn(true);
        var protectedService = new ChatSteerService(new AiChatQueueRepository(jdbc, access),
                writer, gate, runs, users, json);

        protectedService.onRunEnded(new ChatRunEndedEvent(SESSION, RUN, "FAILED", false, false));

        assertThat(queue.find(oldHuman.id(), USER).orElseThrow().lastError())
                .isEqualTo(AiChatQueueRepository.INVESTIGATION_PROTECTED);
        var report = queue.find(oldReport, USER).orElseThrow();
        assertThat(report.state()).isEqualTo("PENDING");
        assertThat(report.delivery()).isEqualTo("queue");
        assertThat(queue.find(newHuman.id(), USER).orElseThrow().state()).isEqualTo("PENDING");
        assertThat(queue.find(newReport, USER).orElseThrow().delivery()).isEqualTo("steer");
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

        var background = new AiChatMessage();
        background.setId(247L);
        background.setSessionId(SESSION);
        background.setRole(AiChatMessage.BACKGROUND);
        var refs = ArgumentCaptor.forClass(String.class);
        when(writer.saveRunMessageWithTrustedResults(eq(SESSION), eq("background"), eq("original result"),
                isNull(), isNull(), eq(List.of()), refs.capture())).thenReturn(background);
        assertThat(queue.find(foreign, OTHER).orElseThrow().delivery()).isEqualTo("queue");
        var claimed = claim().steers();
        assertThat(claimed).extracting(ChatSteerService.SteerItem::rowId).containsExactly(own);
        assertThat(claimed.get(0).report()).isTrue();
        assertThat(claimed.get(0).displayText()).isEqualTo("original result");
        assertThat(claimed.get(0).text()).contains("<background-result", "original result").doesNotContain("my report");
        assertThat(json.readTree(refs.getValue()).required("childRunId").asText()).isEqualTo("child-run-" + own);
        assertThat(confirm(claimed)).containsExactlyElementsOf(claimed);
        assertThat(queue.find(own, USER)).isEmpty();
        assertThat(jdbc.queryForList("""
                SELECT i.queue_item_id FROM ai_chat_input i JOIN ai_chat_subagent_notification n
                    ON n.notification_id=i.source_ref AND n.queue_item_id=i.queue_item_id
                WHERE i.input_kind='REPORT' AND i.delivery='STEER' AND i.requested_by IS NULL
                    AND i.execution_user_id=? AND i.message_id=247 AND i.run_id=? AND i.delivered_digest IS NULL
                """, Long.class, USER, RUN)).containsExactly(own);
        verify(writer, never()).saveUserMessage(anyString(), anyString(), any(), anyLong(), any());
    }

    @Test
    void legacyReportCannotBeEditedTakenPromotedOrUsedToCancelAWaitingQuestion() throws Exception {
        openRun(USER);
        long id = queue.insert(SESSION, USER, null, json.writeValueAsString(request("legacy")), Instant.now());
        linkReport(id, USER);
        var submissions = mock(AiChatSubmissionService.class);
        var dispatcher = new AiChatQueueService(queue, users, json, submissions, gate, null);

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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyUnclaimedReportsReturnToTheInboxOnFailureOrRestart(boolean restart) {
        openRun(USER);
        long pending = queue.insert(SESSION, USER, null, "{}", Instant.now(), AiChatQueueRepository.DELIVERY_STEER);
        long sending = queue.insert(SESSION, USER, null, "{}", Instant.now(), AiChatQueueRepository.DELIVERY_STEER);
        linkReport(pending, USER);
        linkReport(sending, USER);
        assertThat(queue.claimSteer(sending)).isTrue();
        var human = service.offer(SESSION, request("unfinished"), USER, null);

        if (restart) service.recoverSession(SESSION);
        else completeRun("FAILED", false);
        service.recoverSession(SESSION);

        var available = queue.due(Instant.now().plusSeconds(60), 10);
        assertThat(available).extracting(AiChatQueueRepository.Row::id).containsExactly(pending);
        assertThat(queue.report(available.get(0)).orElseThrow().childRunId()).isEqualTo("child-run-" + pending);
        assertThat(queue.find(sending, USER).orElseThrow().state()).isEqualTo("FAILED");
        assertThat(queue.retry(sending, USER)).isZero();
        assertThat(queue.find(human.id(), USER).orElseThrow().state()).isEqualTo("FAILED");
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
        human.setDeliveryKey(UUID.randomUUID().toString());
        human.setExpectedRunId(RUN);
        queue.insert(SESSION, USER, "subagent-report", json.writeValueAsString(human), Instant.now());
        var submissions = mock(AiChatSubmissionService.class);
        var dispatcher = new AiChatQueueService(queue, users, json, submissions);
        when(submissions.submit(any(), eq(USER), anyString(), anyString(), any()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run", SESSION, null));

        dispatcher.dispatchSession(SESSION);
        dispatcher.dispatchSession(SESSION);

        var sent = ArgumentCaptor.forClass(AiChatRequest.class);
        verify(submissions, times(2)).submit(sent.capture(), eq(USER), anyString(), anyString(), any());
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
        assertThat(user.getDeliveryKey()).isNull();
        assertThat(user.getExpectedRunId()).isNull();
    }

    @Test
    void priorManualPromotionCannotAttachAReportToAnUnrelatedRun() {
        openRun(USER);
        var offered = service.offer(SESSION, request("old promoted report"), USER, "client");
        linkReport(offered.id(), USER);

        assertThat(claim().steers()).isEmpty();
        verifyNoInteractions(writer);
    }

    @Test
    void inconsistentReportAssociationFailsClosedInsteadOfFallingBackToHumanDispatch() throws Exception {
        long id = queue.insert(SESSION, USER, "client", json.writeValueAsString(request("legacy")), Instant.now());
        linkReport(id, OTHER);
        var submissions = mock(AiChatSubmissionService.class);
        new AiChatQueueService(queue, users, json, submissions).dispatchSession(SESSION);
        assertThat(queue.find(id, USER).orElseThrow().state()).isEqualTo("FAILED");
        verifyNoInteractions(submissions);
    }

    @ParameterizedTest
    @ValueSource(strings = {"steer me", "Show yesterday's incidents", "第二条呢？", "Search the project notes",
            "Continue", "Prepare an ops plan"})
    void openRunAcceptsSteerWithoutClassifyingTheTextOrWritingHistory(String text) {
        openRun(USER);
        when(runs.deliverySettings(SESSION, RUN)).thenReturn(planSettings());

        AiChatRequest request = request(text);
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
    void explicitDefaultSelectionCannotInheritTheActiveRunsModel() {
        openRun(USER);
        when(runs.deliverySettings(SESSION, RUN)).thenReturn(planSettings());
        var request = request("follow up");
        request.setProvider("default");
        var receipt = service.offer(SESSION, request, USER, "127.0.0.1");
        assertThat(queue.find(receipt.id(), USER).orElseThrow().requestJson())
                .contains("default", "PLAN", "host-1").doesNotContain("run-provider", "run-model");
    }

    @Test
    void twoSeparateSteersWithIdenticalWhitespaceSurviveReplayAndAcknowledgement() throws Exception {
        openRun(USER);
        when(runs.deliverySettings(SESSION, RUN)).thenReturn(planSettings());
        String text = "  line one\n  café 🚀  \n";
        var first = targetedRequest();
        first.setMessage(text);
        var accepted = offer(first);
        assertThat(accepted.message()).isEqualTo(text);
        assertThat(offer(first)).isEqualTo(accepted);
        var second = offer(request(text));
        assertThat(jdbc.queryForList("SELECT * FROM ai_chat_input")).isEmpty();
        var claimed = claim().steers();
        assertThat(claimed).extracting(ChatSteerService.SteerItem::text).containsExactly(text, text);
        assertThat(jdbc.queryForList("SELECT delivered_digest FROM ai_chat_input", String.class)).containsExactly(null, null);
        var delivered = confirm(claimed);
        assertThat(delivered).containsExactlyElementsOf(claimed);
        assertThat(offer(first)).isEqualTo(accepted);
        assertThat(queue.list(USER, SESSION)).isEmpty();
        assertThat(jdbc.queryForList("""
                SELECT queue_item_id FROM ai_chat_input WHERE offered_as='steer' AND send_now=FALSE
                    AND delivery='STEER' AND requested_by=? AND run_id=? ORDER BY id
                """, Long.class, USER, RUN)).containsExactly(accepted.id(), second.id());
        String digest = "17d366909a15a752523a11182d3ffcfba93a8f1ba25ca0c7c16c41bc49b4ddfa";
        assertThat(jdbc.queryForList("SELECT delivered_digest FROM ai_chat_input", String.class)).containsExactly(digest, digest);
        verify(writer, times(2)).saveUserMessage(SESSION, text, List.of(), USER, null);
    }

    @Test
    void targetedReceiptReplaysAfterDeletionAndSuccessorWithoutRebindingOrChangingIntent() {
        openRun(USER);
        var request = targetedRequest();
        var receipt = offer(request);
        assertThat(receipt.delivery()).isEqualTo("steer");
        var row = queue.find(receipt.id(), USER).orElseThrow();
        assertThat(row.steerRunId()).isEqualTo(RUN);
        assertThat(row.requestJson()).doesNotContain("expectedRunId", "deliveryKey");
        assertThat(queue.delete(row.id(), USER)).isOne();
        SteerRunFixture.finish(jdbc, RUN);
        reset(runs);
        assertThat(offer(request)).isEqualTo(receipt);
        SteerRunFixture.start(jdbc, SESSION, "run-2", USER);
        lenient().when(runs.activeRunId(SESSION)).thenReturn("run-2");
        assertThat(offer(request)).isEqualTo(receipt);

        request.setExpectedRunId("run-2");
        assertThatThrownBy(() -> offer(request))
                .hasMessage("Chat delivery request conflict");
        request.setExpectedRunId(null);
        assertThatThrownBy(() -> offer(request))
                .hasMessage("Chat delivery request conflict");
        assertThat(queue.list(USER, SESSION)).isEmpty();
        verifyNoInteractions(runs);
    }

    @Test
    void closingTheExpectedRunQueuesOnceWithoutPersistingAdmissionFields() {
        openRun(USER);
        when(gate.evaluateLocked(SESSION)).thenReturn(
                new SessionDeliveryGate.Decision(session, false, false, true, false, false));
        when(runs.deliverySettings(SESSION, RUN)).thenReturn(planSettings());
        var request = targetedRequest();
        var receipt = offer(request);
        assertThat(receipt.delivery()).isEqualTo("queue");
        assertThat(queue.find(receipt.id(), USER).orElseThrow().requestJson())
                .contains("run-model", "PLAN").doesNotContain("expectedRunId", "deliveryKey", RUN);
        SteerRunFixture.finish(jdbc, RUN);
        when(runs.activeRunId(SESSION)).thenReturn(null);
        assertThat(offer(request)).isEqualTo(receipt);
        assertThatThrownBy(() -> offer(targetedRequest()))
                .hasMessage("Chat delivery request conflict");
        assertThat(queue.list(USER, SESSION)).hasSize(1);
    }

    @Test
    void targetingRequiresAKeyAndMatchingLiveAndDurableEvidenceEvenForFallbacks() {
        openRun(USER);
        var request = targetedRequest();
        var dispatcher = new AiChatQueueService(queue, users, json, null);
        assertThatThrownBy(() -> dispatcher.enqueue(request, USER, null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        request.setDeliveryKey(null);
        request.setExpectedRunId(RUN);
        assertThatThrownBy(() -> offer(request))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        SteerRunFixture.finish(jdbc, RUN);
        SteerRunFixture.start(jdbc, SESSION, "run-2", USER);
        var selected = targetedRequest();
        selected.setConnectorId("connector");
        assertThatThrownBy(() -> offer(selected))
                .hasMessage("Chat delivery request conflict");
        when(runs.activeRunId(SESSION)).thenReturn("run-2");
        var attachment = targetedRequest();
        attachment.setAttachmentIds(List.of("attachment"));
        assertThatThrownBy(() -> offer(attachment))
                .hasMessage("Chat delivery request conflict");
        assertThat(queue.list(USER, SESSION)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_delivery_receipt", Integer.class)).isZero();
        verify(runs, never()).deliverySettings(anyString(), anyString());
    }

    @Test
    void omittedExpectationKeepsThePreUpgradeDigest() {
        var legacy = new AiChatRequest();
        legacy.setSessionId("chat");
        legacy.setMessage("private message");
        legacy.setDeliveryKey("11111111-1111-1111-1111-111111111111");
        assertThat(AiChatSubmissionService.freeze(json, legacy).digest())
                .isEqualTo("6176ccf094382d3b43dfc09c684bb668b5e6feafb087dd7a1b2269f84ae75d67");
        legacy.setDeliveryKey(null);
        assertThat(AiChatSubmissionService.freeze(json, legacy).digest())
                .isEqualTo("298c1680c7e14fd265f9c774ddbcdeabaf573ce0d236bd1c1ddb585f56d56727");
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
    void legacyConfirmationCannotEnterTheActiveRunEvenFromAPromotedRow() throws Exception {
        openRun(USER);
        var legacy = request("Continue");
        legacy.setPlanConfirmed(true);
        assertThatThrownBy(() -> service.offer(SESSION, legacy, USER, "127.0.0.1"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(queue.list(USER, SESSION)).isEmpty();
        long id = queue.insert(SESSION, USER, "ip", json.writeValueAsString(legacy), Instant.now());
        assertThat(queue.promoteToSteer(id, USER)).isOne();
        assertThat(claim().steers()).isEmpty();
        assertThat(queue.find(id, USER).orElseThrow().delivery()).isEqualTo("queue");
        verifyNoInteractions(writer);
    }

    @Test
    void explicitSelectionsStayWithTheirOwnQueuedTurnEvenAfterLegacyPromotion() throws Exception {
        openRun(USER);
        var dispatcher = new AiChatQueueService(queue, users, json, null, gate, null);
        var incident = request("next");
        incident.setIncidentRef("ops:1");
        var connector = request("next");
        connector.setConnectorId("0123456789abcdef0123456789abcdef:3");
        for (var input : List.of(incident, connector, request("@knowledge:kb_team Check the handbook"),
                request("@record:ops:8 Investigate"), request("@block:invalid Invalid reference"),
                request("@skill:ext_" + "a".repeat(40) + " Review"))) {
            var offered = service.offer(SESSION, input, USER, "127.0.0.1");
            assertThat(offered.delivery()).isEqualTo("queue");
            assertThat(offered.message()).isEqualTo(input.getMessage());
            dispatcher.sendNow(offered.id(), USER);
            assertThat(queue.find(offered.id(), USER).orElseThrow().delivery()).isEqualTo("queue");
            assertThat(queue.promoteToSteer(offered.id(), USER)).isOne();
            assertThat(claim().steers()).isEmpty();
            var deferred = queue.find(offered.id(), USER).orElseThrow();
            assertThat(deferred.delivery()).isEqualTo("queue");
            assertThat(deferred.state()).isEqualTo("PENDING");
            var saved = json.readValue(deferred.requestJson(), AiChatRequest.class);
            assertThat(saved.getIncidentRef()).isEqualTo(input.getIncidentRef());
            assertThat(saved.getConnectorId()).isEqualTo(input.getConnectorId());
            assertThat(saved.getMessage()).isEqualTo(input.getMessage());
        }
        verify(runs, never()).deliverySettings(eq(SESSION), anyString());
        verifyNoInteractions(writer);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void receiptIsClosedBeforeRegistrationAndQueuedOffersKeepOnlyTheirOwnActorsSettings(boolean otherActor) {
        var registry = useFinishedRun(planSettings(), false);
        if (otherActor) jdbc.update("UPDATE ai_chat_turn SET user_id=?", OTHER);
        var source = registry.deliverySource(SESSION);
        var delivery = new SessionDeliveryGate(registry, queue);
        service = new ChatSteerService(queue, writer, delivery, registry, users, json);
        var ended = new java.util.ArrayList<ChatRunEndedEvent>();
        registry.setEventPublisher(event -> ended.add((ChatRunEndedEvent) event));
        var finalized = new java.util.concurrent.CompletableFuture<Void>();
        var receipt = registry.startAdmitted(SESSION, reactor.core.publisher.Flux.never(), finalized, () -> null,
                id -> SteerRunFixture.start(jdbc, SESSION, id, USER), AiChatRuns.DeliverySettings.forDraftReceipt(),
                id -> {
                    assertThat(registry.acceptsSteer(SESSION)).isFalse();
                    assertThat(registry.tryBeginClosing(SESSION)).isFalse();
                });
        try {
            assertThat(delivery.evaluateLocked(SESSION).canDispatch()).isFalse();
            assertThat(registry.deliverySettings(SESSION, receipt.runId())).isNull();
            var input = targetedRequest();
            input.setExpectedRunId(receipt.runId());
            var during = offer(input);
            assertThat(during.delivery()).isEqualTo("queue");
            assertThat(queue.find(during.id(), USER).orElseThrow().steerRunId()).isNull();
        } finally {
            SteerRunFixture.finish(jdbc, receipt.runId());
            finalized.complete(null);
        }
        assertThat(ended).singleElement().satisfies(event -> assertThat(event.draftReceipt()).isTrue());
        assertThat(registry.deliverySource(SESSION).runId()).isEqualTo(source.runId());
        assertThat(registry.deliverySettings(SESSION)).isEqualTo(planSettings());
        var after = offer(request("after receipt"));
        assertThat(after.delivery()).isEqualTo("queue");
        assertThat(queue.list(USER, SESSION)).hasSize(2).allSatisfy(row -> {
            if (otherActor) assertThat(row.requestJson()).doesNotContain("run-provider", "run-model", "host-1", "expert", "PLAN");
            else assertThat(row.requestJson()).contains("run-provider", "run-model", "host-1", "expert", "PLAN");
        });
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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void phaseASealsAssistantBeforeTheSteerAndPhaseBDeletesOnlyTheQueueRow(boolean closing) {
        openRun(USER);
        var offered = service.offer(SESSION, request("please use token=secret-123"), USER, "127.0.0.1");
        execution.append("partial");
        var assistant = new AiChatMessage();
        assistant.setId(99L);
        when(writer.saveRunMessageWithTrustedResults(eq(SESSION), eq("assistant"), eq("partial"),
                isNull(), isNull(), eq(List.of()), any())).thenReturn(assistant);
        if (closing) when(runs.tryBeginClosing(SESSION)).thenReturn(true);
        var result = closing ? execution.call(() -> tx.execute(status ->
                service.closeAndClaim(SESSION, execution::snapshotSegment))) : claim();
        assertThat(result.sealedAssistant().messageId()).isEqualTo(99L);
        assertThat(result.sealedAssistant().content()).isEqualTo("partial");
        var claimed = result.steers();

        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).report()).isFalse();
        assertThat(claimed.get(0).text()).isEqualTo("please use token=secret-123");
        assertThat(queue.find(offered.id(), USER).orElseThrow().state()).isEqualTo("SENDING");
        var order = org.mockito.Mockito.inOrder(writer);
        order.verify(writer).saveRunMessageWithTrustedResults(eq(SESSION), eq("assistant"), eq("partial"),
                isNull(), isNull(), eq(List.of()), any());
        order.verify(writer).saveUserMessage(SESSION, "please use token=secret-123", List.of(), USER, null);

        var applied = confirm(claimed);

        assertThat(applied).containsExactlyElementsOf(claimed);
        assertThat(queue.find(offered.id(), USER)).isEmpty();
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_message", Long.class)).containsExactly(claimed.get(0).messageId());
        verify(writer, times(1)).saveUserMessage(anyString(), anyString(), any(), anyLong(), any());
    }

    @Test
    void acknowledgementRollsBackWithQueueRemovalAndCannotBeRecreatedAfterDeletion() {
        openRun(USER);
        var offered = offer(request("exact"));
        var claimed = claim().steers();
        tx.executeWithoutResult(status -> {
            assertThat(confirm(claimed)).containsExactlyElementsOf(claimed);
            assertThat(queue.find(offered.id(), USER)).isEmpty();
            assertThat(jdbc.queryForObject("SELECT delivered_digest FROM ai_chat_input", String.class)).hasSize(64);
            status.setRollbackOnly();
        });
        assertThat(queue.find(offered.id(), USER).orElseThrow().state()).isEqualTo("SENDING");
        assertThat(queue.deleteSteerSending(offered.id())).isOne();
        assertThat(confirm(claimed)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT delivered_digest FROM ai_chat_input", String.class)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE ai_chat_input SET requested_by=19", "UPDATE ai_chat_input SET execution_user_id=19",
            "UPDATE ai_chat_input SET session_id='other'", "UPDATE ai_chat_input SET run_id='other'",
            "UPDATE ai_chat_input SET message_id=42", "UPDATE ai_chat_input SET queue_item_id=42",
            "UPDATE ai_chat_input SET input_kind='REPORT'", "UPDATE ai_chat_input SET delivery='QUEUE'",
            "UPDATE ai_chat_input SET offered_as='STEER'", "UPDATE ai_chat_input SET send_now=TRUE",
            "UPDATE ai_chat_input SET offered_as=NULL,send_now=NULL", "UPDATE ai_chat_message SET role='assistant'",
            "UPDATE ai_chat_message SET content='Exact'", "UPDATE ai_chat_message SET session_id='other'",
            "UPDATE ai_chat_queued_message SET request_json='{}'", "UPDATE ai_chat_queued_message SET user_id=19",
            "UPDATE ai_chat_queued_message SET send_now=TRUE", "UPDATE ai_chat_queued_message SET offered_as='queue'"
    })
    void phaseBDoesNotProveDriftedOrLegacyInputs(String change) {
        openRun(USER);
        offer(request("exact"));
        var claimed = claim().steers();
        assertThat(jdbc.update(change)).isOne();
        confirm(claimed);
        assertThat(jdbc.queryForObject("SELECT delivered_digest FROM ai_chat_input", String.class)).isNull();
    }

    @Test
    void anotherExecutionCannotAcknowledgeAClaim() {
        openRun(USER);
        offer(request("exact"));
        var claimed = claim().steers();
        var other = new OrchestrationRun("other");
        other.bindSession(SESSION, ignored -> { });
        other.call(() -> tx.execute(status -> service.confirmDelivered(claimed)));
        assertThat(jdbc.queryForObject("SELECT delivered_digest FROM ai_chat_input", String.class)).isNull();
    }

    @Test
    void modelFailureFailsSendingRowsAndNeverResendsThem() {
        openRun(USER);
        var offered = service.offer(SESSION, request("model died"), USER, "127.0.0.1");
        var claimed = claim().steers();

        completeRun("FAILED", false);

        var failed = queue.find(offered.id(), USER).orElseThrow();
        assertThat(failed.state()).isEqualTo("FAILED");
        assertThat(failed.delivery()).isEqualTo("steer");
        assertThat(claimed).hasSize(1);
        assertThat(confirm(claimed)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT delivered_digest FROM ai_chat_input", String.class)).isNull();
        verify(writer, times(1)).saveUserMessage(anyString(), anyString(), any(), anyLong(), any());
    }

    @Test
    void userStopConvertsPendingSteersToQueuePending() {
        openRun(USER);
        var first = service.offer(SESSION, request("first"), USER, "127.0.0.1");
        var second = service.offer(SESSION, request("second"), USER, "127.0.0.1");

        completeRun("CANCELLED", true);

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

        completeRun("FAILED", false);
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
        long legacy = queue.insert(SESSION, USER, null, "{}", Instant.now());
        jdbc.update("UPDATE ai_chat_queued_message SET delivery='steer' WHERE id=?", legacy);
        var pending = service.offer(SESSION, request("pending"), USER, "127.0.0.1");
        var sending = service.offer(SESSION, request("sending"), USER, "127.0.0.1");
        assertThat(queue.claimSteer(sending.id())).isTrue();
        // Only mark the selected row SENDING; Phase A would have written its history first.
        assertThat(queue.find(sending.id(), USER).orElseThrow().state()).isEqualTo("SENDING");

        service.recoverSession(SESSION);

        assertThat(queue.find(legacy, USER).orElseThrow().lastError()).isEqualTo(ChatSteerService.RESTART_PENDING_ERROR);
        var pendingRow = queue.find(pending.id(), USER).orElseThrow();
        assertThat(pendingRow.delivery()).isEqualTo("queue");
        assertThat(pendingRow.state()).isEqualTo("FAILED");
        var sendingRow = queue.find(sending.id(), USER).orElseThrow();
        assertThat(sendingRow.delivery()).isEqualTo("steer");
        assertThat(sendingRow.state()).isEqualTo("FAILED");
        assertThat(sendingRow.lastError()).isEqualTo(ChatSteerService.RESTART_SENDING_ERROR);
        verify(writer, never()).saveUserMessage(anyString(), anyString(), any(), anyLong(), any());
    }

    private ChatSteerService.ClaimResult claim() {
        return execution.call(() -> tx.execute(status -> service.claimPending(SESSION, execution::snapshotSegment)));
    }

    private List<ChatSteerService.SteerItem> confirm(List<ChatSteerService.SteerItem> items) {
        return execution.call(() -> tx.execute(status -> service.confirmDelivered(items)));
    }

    private void completeRun(String status, boolean stoppedByUser) {
        execution.call(() -> {
            service.completeRun(SESSION, status, stoppedByUser);
            return null;
        });
    }

    private AiChatRequest targetedRequest() {
        var request = request("steer this run");
        request.setDeliveryKey(UUID.randomUUID().toString());
        request.setDeliveryGeneration(3L);
        request.setExpectedRunId(RUN);
        return request;
    }

    private AiChatQueueItemVO offer(AiChatRequest request) {
        return tx.execute(status -> service.offer(SESSION, request, USER, null));
    }

    private AiChatRuns.DeliverySettings planSettings() {
        return new AiChatRuns.DeliverySettings("run-provider", "run-model", List.of("host-1"),
                "PLAN", "expert", true);
    }

    private AiChatRuns useFinishedRun(AiChatRuns.DeliverySettings settings, boolean waitingInput) {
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
        return durable;
    }

    private AiChatRequest request(String message) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(SESSION);
        request.setMessage(message);
        return request;
    }

}
