package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiChatQuestionServiceTest {
    private JdbcTemplate jdbc;
    private AiChatQuestionService service;
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AiSessionAccess access = mock(AiSessionAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiChatSession session = new AiChatSession();
    private AiChatContinuationService continuations;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        var user = new User(); user.setId(1L); user.setUsername("operator"); user.setStatus(1);
        when(users.requireActive(1L)).thenReturn(user);
        when(access.requireReadable(anyString(), eq(1L))).thenReturn(session);
        var transactions = new DataSourceTransactionManager(source);
        service = new AiChatQuestionService(jdbc, new ObjectMapper(), users, access, audit,
                new SensitiveDataFilter(), transactions);
        continuations = new AiChatContinuationService(jdbc, new ObjectMapper(), transactions);
        ReflectionTestUtils.setField(service, "continuations", continuations);
    }

    @Test void questionCreationTimestampUsesTheStorageClockForTimelineOrdering() {
        service.ask(new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global()),
                "Which host?", List.of("a", "b"), false, true, false, 30);
        var createdAt = jdbc.query("SELECT created_at FROM ai_chat_question WHERE session_id='chat_1'",
                rs -> rs.next() ? rs.getTimestamp(1).toLocalDateTime() : null);
        assertThat(createdAt).isNotNull();
        assertThat(java.time.Duration.between(createdAt, StorageTime.now()).abs())
                .isLessThan(java.time.Duration.ofMinutes(2));
    }

    @Test void optionlessQuestionsAcceptTextEvenForOlderUnanswerableSchemasButChoicesStayRestricted() {
        insert("open", "chat_1", "PENDING", "{\"options\":[],\"allowText\":false}");
        var answer = new AiChatQuestionService.AnswerRequest("ANSWER", List.of(), "host-a", 1);
        assertThat(service.list("chat_1", 1L, false).get(0).allowText()).isTrue();
        assertThat(service.answer("open", answer, 1L, "ip").question().answerText()).isEqualTo("host-a");
        service.ask(ACTOR, "Host?", List.of(), false, false, false, 60);
        var question = service.list("chat_1", 1L, false).get(0);
        assertThat(question.allowText()).isTrue();
        assertThat(service.answer(question.id(), answer, 1L, "ip").question().state()).isEqualTo("ANSWERED");
        insert("choice", "chat_1", "PENDING", "{\"options\":[\"a\"],\"allowText\":false}");
        assertThatThrownBy(() -> service.answer("choice", answer, 1L, "ip"))
                .isInstanceOf(BusinessException.class).hasMessage("QUESTION_TEXT_NOT_ALLOWED");
    }

    @Test void questionIsDurableAndTheAnswerIsAtomic() {
        var context = new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global());
        var notifications = mock(ChatNotificationService.class);
        ReflectionTestUtils.setField(service, "notifications", notifications);
        String waiting = service.ask(context, "Which host?", List.of("a", "b"), false, true, true, 30);
        assertThat(waiting).contains("\"status\":\"WAITING_INPUT\"");
        String id = jdbc.query("SELECT id FROM ai_chat_question WHERE state='PENDING'",
                rs -> rs.next() ? rs.getString(1) : null);
        assertThat(id).isNotNull();
        verify(notifications).questionPending(1L, "chat_1", null, id, "Which host?");
        assertThat(service.list("chat_1", 1L, false)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactly(id);

        var answer = service.answer(id, new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("b"), "because it is the target", 1), 1L, "ip");
        var view = answer.question();
        assertThat(view.state()).isEqualTo("ANSWERED");
        assertThat(answer.suspended()).isFalse();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id=?", String.class, id))
                .isEqualTo("ANSWERED");
        assertThat(service.history("chat_1", 1L, true)).extracting(AiChatQuestionService.QuestionView::id)
                .contains(id);
        assertThat(service.history("chat_1", 1L, true).get(0).answerValues()).containsExactly("b");
    }

    private static final AiToolContext ACTOR = new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global());
    private static final AiChatQuestionService.AnswerRequest ANSWER =
            new AiChatQuestionService.AnswerRequest("ANSWER", List.of("a"), null, 1);

    private record Staged(String id, java.time.LocalDateTime deadline, ChatTurnService turns,
                          ChatNotificationService notices, DataSourceTransactionManager tx) {}

    private Staged stage() {
        return stage(1L);
    }

    private Staged stage(long creator) {
        var tx = new DataSourceTransactionManager(jdbc.getDataSource());
        var turns = new ChatTurnService(jdbc, tx, null);
        var notices = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        continuations = new AiChatContinuationService(jdbc, new ObjectMapper(), tx, access);
        ReflectionTestUtils.setField(service, "continuations", continuations);
        ReflectionTestUtils.setField(service, "notifications", notices);
        var runs = mock(AiChatRuns.class);
        when(runs.isActive("origin")).thenReturn(true);
        ReflectionTestUtils.setField(service, "runs", runs);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat_1',?,'chat',0)", creator);
        new ChatRunRepository(jdbc).save(new ChatRunRepository.Row("origin", "chat_1", "RUNNING",
                1, 0, "", false, "[]", false, null));
        turns.onRunStarted("chat_1", 1L, "origin", "auth", "runtime", true);
        String result = service.ask(ACTOR, "Which host?", List.of("a", "b"), false, true, true, 300);
        String id = service.waitingQuestionId(ACTOR, "askUser", result);
        var pending = service.pendingQuestion(ACTOR, id);
        assertThat(pending.runId()).isEqualTo("origin");
        return new Staged(id, pending.expiresAt(), turns, notices, tx);
    }

    private String publish(Staged q, DataSourceTransactionManager manager) {
        var publisher = new AiChatContinuationService(jdbc, new ObjectMapper(), manager, access);
        return publisher.createWaiting("chat_1", 1L, "origin", "MAIN", "QUESTION", q.id(),
                "call-1", "askUser", payload(), "fp", q.deadline());
    }

    @ParameterizedTest
    @ValueSource(longs = {1L, 2L})
    void onlyTheOwnerCanReplaceAnOtherwiseAnswerableSharedAsk(long creator) {
        var q = stage(creator);
        publish(q, q.tx());
        restart(q, "WAITING_INPUT");
        assertThat(service.snapshot(new AiChatReadScope("chat_1", 1L, Set.of("chat_1"))).pending())
                .singleElement().satisfies(card -> {
                    assertThat(card.id()).isEqualTo(q.id());
                    assertThat(card.canReplaceWithMessage()).isEqualTo(creator == 1L);
                });
    }

    private Staged dueAsk() {
        return dueAsk(1L);
    }

    private Staged dueAsk(long creator) {
        var q = stage(creator);
        publish(q, q.tx());
        ReflectionTestUtils.setField(continuations, "chatTurns", q.turns());
        ReflectionTestUtils.setField(service, "chatTurns", q.turns());
        var deadline = q.deadline().minusDays(1);
        jdbc.update("UPDATE ai_chat_question SET expires_at=?", deadline);
        jdbc.update("UPDATE ai_chat_continuation SET expires_at=?", deadline);
        return q;
    }

    @ParameterizedTest
    @ValueSource(strings = {"question", "continuation", "draining", "closed"})
    void sharedRootExpiresTheExecutingActorsAskAndAcceptsAnotherMessage(String first) {
        var q = dueAsk(2L);
        if ("draining".equals(first)) service.expirePending();
        restart(q, "WAITING_INPUT");
        var turn = q.turns().current("chat_1");
        assertThat(turn.userId()).isEqualTo(1L);
        assertThat(turn.questionId()).isEqualTo(q.id());
        switch (first) {
            case "question" -> service.expirePending();
            case "closed" -> {
                jdbc.update("UPDATE ai_chat_question SET state='EXPIRED',resolved_at=NOW(6)");
                jdbc.update("UPDATE ai_chat_continuation SET state='EXPIRED',payload_json=NULL,resolved_at=NOW(6)");
                q.turns().markWaitClosed("chat_1", "origin", "CANCELLED", "QUESTION_EXPIRED");
                continuations.repairOrphanedWaitingRuns();
            }
            default -> assertThat(continuations.expireDue()).isOne();
        }
        restart(q, "CANCELLED");
        assertThat(continuations.findByWaitRef(q.id()).state()).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question", String.class)).isEqualTo("EXPIRED");
        assertThat(q.turns().current("chat_1").status()).isEqualTo("CANCELLED");
        assertThat(q.turns().attempts(turn.id())).singleElement()
                .satisfies(attempt -> assertThat(attempt.status()).isEqualTo("CANCELLED"));
        continuations.checkMessage("chat_1", 1L, null);
        var publish = new TransactionTemplate(q.tx()).execute(tx ->
                continuations.admitMessage("chat_1", 1L, null, "next", null, null, null));
        publish.run();
        assertThat(q.turns().current("chat_1").activeRunId()).isEqualTo("next");
    }

    @ParameterizedTest
    @ValueSource(strings = {"question", "continuation", "draining", "persisted", "orphan"})
    void mainAskExpiryCancelsOnlyTheSuspendedRunAcrossWorkerAndRestartOrders(String first) {
        var q = dueAsk();
        if ("draining".equals(first)) {
            service.expirePending();
            assertThat(continuations.expireDue()).isZero();
            assertThat(continuations.findByWaitRef(q.id()).state()).isEqualTo("WAITING");
            assertThat(q.turns().current("chat_1").status()).isEqualTo("RUNNING");
        }
        if ("persisted".equals(first) || "orphan".equals(first)) {
            jdbc.update("UPDATE ai_chat_question SET state='EXPIRED',resolved_at=NOW(6)");
            jdbc.update("""
                    UPDATE ai_chat_continuation SET state='EXPIRED',payload_json=NULL,resolved_at=NOW(6),version=2
                    """);
        }
        restart(q, "WAITING_INPUT");
        switch (first) {
            case "question" -> service.expirePending();
            case "persisted" -> continuations.interruptResuming();
            case "orphan" -> continuations.repairOrphanedWaitingRuns();
            default -> assertThat(continuations.expireDue()).isOne();
        }
        restart(q, "CANCELLED");
        var closed = q.turns().current("chat_1");
        assertThat(closed.status()).isEqualTo("CANCELLED");
        assertThat(q.turns().attempts(closed.id())).singleElement()
                .satisfies(attempt -> assertThat(attempt.status()).isEqualTo("CANCELLED"));
        assertThat(service.history("chat_1", 1L, false)).singleElement()
                .satisfies(card -> assertThat(card.state()).isEqualTo("EXPIRED"));
        var wait = continuations.findByWaitRef(q.id());
        assertThat(wait.state()).isEqualTo("EXPIRED");
        assertThat(wait.payloadJson()).isNull();
        assertThat(wait.version()).isEqualTo(2);
        assertThat(wait.successorRunId()).isNull();
        continuations.repairOrphanedWaitingRuns();
        service.expirePending();
        assertThat(continuations.expireDue()).isZero();
        restart(q, "CANCELLED");
        assertThat(continuations.findByWaitRef(q.id())).isEqualTo(wait);
        assertThat(q.turns().current("chat_1")).isEqualTo(closed);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPDATE ai_chat_question SET requested_by=2",
            "UPDATE ai_chat_question SET run_id='other'", "UPDATE ai_chat_question SET expires_at=NOW(6)",
            "UPDATE ai_chat_question SET request_type='SKILL_APPROVAL'",
            "UPDATE ai_chat_continuation SET successor_run_id='other'",
            "UPDATE ai_chat_continuation SET answer_json='{}'",
            "UPDATE ai_chat_turn SET user_id=2",
            "UPDATE ai_chat_run_attempt SET session_id='other'"})
    void mainAskRepairRequiresTheOriginalUnansweredBinding(String change) {
        var q = dueAsk();
        restart(q, "WAITING_INPUT");
        jdbc.update("UPDATE ai_chat_question SET state='EXPIRED',resolved_at=NOW(6)");
        jdbc.update("UPDATE ai_chat_continuation SET state='EXPIRED',payload_json=NULL,resolved_at=NOW(6)");
        jdbc.update(change);
        continuations.markExpiredByWaitRef(q.id());
        continuations.repairOrphanedWaitingRuns();
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_run_snapshot", String.class))
                .isEqualTo("WAITING_INPUT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPDATE ai_chat_turn SET user_id=2",
            "UPDATE ai_chat_turn SET session_id='other'", "UPDATE ai_chat_turn SET active_run_id='other'",
            "UPDATE ai_chat_turn SET question_id='other'", "UPDATE ai_chat_run_attempt SET turn_id='other'",
            "UPDATE ai_chat_run_attempt SET session_id='other'", "DELETE FROM ai_chat_run_attempt",
            "UPDATE ai_chat_question SET requested_by=2", "UPDATE ai_chat_continuation SET user_id=2",
            "UPDATE ai_chat_session SET parent_session_id='parent'"})
    void sharedRootCannotBorrowAnotherActorsAttemptOrQuestion(String change) {
        var q = dueAsk(2L);
        restart(q, "WAITING_INPUT");
        assertThat(jdbc.update(change)).isOne();
        var before = continuations.findByWaitRef(q.id());
        continuations.markExpiredByWaitRef(q.id());
        assertThat(continuations.expireDue()).isZero();
        continuations.repairOrphanedWaitingRuns();
        assertThat(continuations.findByWaitRef(q.id())).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question", String.class)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_run_snapshot", String.class))
                .isEqualTo("WAITING_INPUT");
    }

    @Test void aPersistedExpiryCannotReplaceAnExistingFailure() {
        var q = dueAsk();
        restart(q, "WAITING_INPUT");
        jdbc.update("UPDATE ai_chat_question SET state='EXPIRED',resolved_at=NOW(6)");
        jdbc.update("UPDATE ai_chat_continuation SET state='EXPIRED',payload_json=NULL,resolved_at=NOW(6)");
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='FAILED'");
        continuations.repairOrphanedWaitingRuns();
        restart(q, "FAILED");
        assertThat(q.turns().current("chat_1").status()).isEqualTo("FAILED");
    }

    private Staged configurationQuestion() {
        var q = stage();
        ReflectionTestUtils.setField(continuations, "chatTurns", q.turns());
        ReflectionTestUtils.setField(continuations, "notifications", q.notices());
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled,wake_enabled,wake_version)
                VALUES(12,1,3,'Setup','{"enabled":true}',TRUE,TRUE,1)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,run_id,status,
                                         trigger_kind,requested_by,wake_version)
                VALUES('chat_1',12,3,1,'origin','WAITING','AUTO_CONFIGURE',1,1)
                """);
        return q;
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE ai_ops_plan SET wake_enabled=FALSE,wake_version=2",
            "UPDATE ai_ops_plan SET wake_version=3",
            "UPDATE ai_ops_plan SET version=4",
            "UPDATE ai_ops_plan SET deleted=TRUE,enabled=FALSE",
            "UPDATE ai_ops_start SET status='CANCELLED'",
            "UPDATE ai_ops_start SET status='COMPLETED'",
            "INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status) VALUES('new',12,3,1,'PENDING')"
    })
    void obsoleteConfigurationQuestionIsReadOnlyEvenBeforeRecovery(String change) {
        var q = configurationQuestion();
        String waitId = publish(q, q.tx());
        restart(q, "WAITING_INPUT");
        var original = service.list("chat_1", 1L, false).get(0);
        assertThat(q.notices().unread(1L, null)).isOne();
        jdbc.update(change);

        var cards = service.snapshot(new AiChatReadScope("chat_1", 1L, Set.of("chat_1")));
        assertThat(cards.pending()).isEmpty();
        assertThat(service.list("chat_1", 1L, true)).isEmpty();
        assertThat(cards.history()).singleElement().satisfies(card -> {
            assertThat(card.state()).isEqualTo("CANCELLED");
            assertThat(card.id()).isEqualTo(original.id());
            assertThat(card.question()).isEqualTo(original.question());
            assertThat(card.options()).isEqualTo(original.options());
        });
        for (String action : List.of("ANSWER", "SKIP", "REJECT")) {
            var answer = new AiChatQuestionService.AnswerRequest(action, List.of("a"), null, 1);
            assertThatThrownBy(() -> service.answer(q.id(), answer, 1L, "ip"))
                    .isInstanceOf(BusinessException.class).hasMessage("QUESTION_RUN_ENDED");
        }
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question", String.class)).isEqualTo("PENDING");
        assertThat(continuations.find(waitId).state()).isEqualTo("WAITING");
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_input WHERE delivery='DECISION'")).isEmpty();

        continuations.expireDue();
        var closed = continuations.find(waitId);
        assertThat(closed.state()).isEqualTo("CANCELLED");
        assertThat(closed.payloadJson()).isNull();
        assertThat(closed.successorRunId()).isNull();
        assertThat(q.turns().current("chat_1").status()).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_run_snapshot", String.class)).isEqualTo("CANCELLED");
        assertThat(q.notices().unread(1L, null)).isZero();
        assertThat(service.history("chat_1", 1L, false)).isEqualTo(cards.history());
        continuations.expireDue();
        assertThat(continuations.find(waitId)).isEqualTo(closed);
    }

    @Test void configurationWithdrawalPreservesAnAlreadyExpiredQuestion() {
        var q = configurationQuestion();
        String waitId = publish(q, q.tx());
        restart(q, "WAITING_INPUT");
        var deadline = q.deadline().minusDays(2);
        jdbc.update("UPDATE ai_chat_question SET expires_at=?", deadline);
        jdbc.update("UPDATE ai_chat_continuation SET expires_at=?", deadline);
        var history = service.history("chat_1", 1L, false);
        assertThat(history).singleElement().satisfies(card -> assertThat(card.state()).isEqualTo("EXPIRED"));
        jdbc.update("UPDATE ai_ops_plan SET enabled=FALSE");
        continuations.expireDue();
        assertThat(continuations.find(waitId).state()).isEqualTo("EXPIRED");
        assertThat(service.history("chat_1", 1L, false)).isEqualTo(history);
        assertThat(q.notices().unread(1L, null)).isZero();
    }

    @Test void configurationWithdrawalFencesPublicationAndNotification() {
        var q = configurationQuestion();
        jdbc.update("UPDATE ai_ops_plan SET enabled=FALSE");
        assertThatThrownBy(() -> publish(q, q.tx())).hasMessage("QUESTION_RUN_ENDED");
        assertThat(continuations.findByWaitRef(q.id())).isNull();
        assertThat(service.history("chat_1", 1L, false)).isEmpty();
        assertThat(q.notices().unread(1L, null)).isZero();
    }

    @Test void legacyQuestionWithoutRunOrRequesterIsReadOnlyOnACancelledSetup() {
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status)
                VALUES('chat_1',12,3,1,'CANCELLED')
                """);
        insert("legacy", "chat_1", "PENDING", "{}");
        assertThat(service.list("chat_1", 1L, false)).isEmpty();
        var history = service.history("chat_1", 1L, false);
        assertThat(history).singleElement().satisfies(card -> {
            assertThat(card.id()).isEqualTo("legacy");
            assertThat(card.state()).isEqualTo("CANCELLED");
        });
        assertThatThrownBy(() -> service.answer("legacy", ANSWER, 1L, "ip")).hasMessage("QUESTION_RUN_ENDED");
        assertThatThrownBy(() -> service.ask(ACTOR, "Host?", List.of("a"), false, false, false, 60))
                .hasMessage("QUESTION_RUN_ENDED");
        service.cancelOrphanedPending();
        assertThat(service.history("chat_1", 1L, false)).isEqualTo(history);
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question", String.class)).isEqualTo("CANCELLED");
    }

    @Test void manualSetupCanAskOnANewTurnAfterCompletionWhileAutomaticWakeIsOff() {
        var q = configurationQuestion();
        jdbc.update("UPDATE ai_ops_plan SET wake_enabled=FALSE,wake_version=2");
        jdbc.update("""
                UPDATE ai_ops_start SET status='COMPLETED',run_id='first',trigger_kind='MANUAL_RUN',wake_version=NULL
                """);
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,finished_at)
                VALUES('setup','chat_1',1,'COMPLETED',NOW(6))
                """);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,finished_at)
                VALUES('first','setup','chat_1',1,'COMPLETED',NOW(6))
                """);
        String wait = publish(q, q.tx());
        restart(q, "WAITING_INPUT");
        continuations.expireDue();
        assertThat(service.list("chat_1", 1L, true)).extracting(AiChatQuestionService.QuestionView::id).containsExactly(q.id());
        assertThat(service.answer(q.id(), ANSWER, 1L, "ip").question().state()).isEqualTo("ANSWERED");
        assertThat(continuations.find(wait).state()).isEqualTo("READY");
        jdbc.update("UPDATE ai_ops_plan SET version=4");
        assertThat(continuations.claimReady(wait)).isNull();
        continuations.expireDue();
        assertThat(continuations.find(wait).state()).isEqualTo("CANCELLED");
        var history = service.history("chat_1", 1L, false);
        assertThat(history).singleElement().satisfies(card -> {
            assertThat(card.state()).isEqualTo("ANSWERED");
            assertThat(card.answerValues()).containsExactly("a");
        });
    }

    private void restart(Staged q, String expectedRun) {
        var store = new JdbcChatRunStore(new ChatRunRepository(jdbc), new ObjectMapper(), q.tx());
        store.interruptActive();
        service.cancelOrphanedPending();
        q.turns().reconcile();
        assertThat(jdbc.queryForObject("""
                SELECT status FROM ai_chat_run_snapshot WHERE run_id='origin' AND finished=TRUE
                """, String.class)).isEqualTo(expectedRun);
    }

    @Test void stagingAloneCannotBeListedNotifiedOrDecidedEvenOnAnActiveRun() {
        var q = stage();
        assertThat(service.list("chat_1", 1L, false)).isEmpty();
        assertThat(service.snapshot(new AiChatReadScope("chat_1", 1L, Set.of("chat_1"))).pending()).isEmpty();
        assertThat(q.notices().unread(1L, null)).isZero();
        for (String action : List.of("ANSWER", "SKIP", "REJECT")) {
            assertThatThrownBy(() -> service.answer(q.id(), new AiChatQuestionService.AnswerRequest(
                    action, List.of("a"), null, 1), 1L, "ip")).hasMessage("QUESTION_RUN_ENDED");
        }
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE answer_json IS NULL", String.class))
                .isEqualTo("PENDING");
        restart(q, "INTERRUPTED");
        assertThat(q.turns().current("chat_1").status()).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question", String.class)).isEqualTo("CANCELLED");
        assertThat(service.history("chat_1", 1L, false)).isEmpty();
        assertThat(q.notices().list(1L, null, 10)).isEmpty();
    }

    @Test void failedRunCleansUpItsPrivateStageWithoutWaitingForRestart() {
        var run = new OrchestrationRun("admitted");
        run.start(Runnable::run, () -> {
            service.ask(ACTOR, "Which host?", List.of("a"), false, false, false, 300);
            run.fail();
        });
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE run_id='admitted'", String.class))
                .isEqualTo("CANCELLED");
    }

    @Test void missingActiveRunCannotVerifyAPrivateStage() {
        var q = stage();
        jdbc.update("UPDATE ai_chat_run_snapshot SET finished=TRUE, status='INTERRUPTED' WHERE run_id='origin'");
        var receipt = "{\"status\":\"WAITING_INPUT\",\"questionId\":\"" + q.id() + "\"}";
        assertThat(service.waitingQuestionId(ACTOR, "askUser", receipt)).isNull();
        assertThat(service.pendingQuestion(ACTOR, q.id())).isNull();
        assertThat(service.list("chat_1", 1L, false)).isEmpty();
        assertThat(q.notices().unread(1L, null)).isZero();
    }

    @Test void unboundToolRunCannotCreateALegacyPublicQuestion() {
        var run = new OrchestrationRun();
        assertThatThrownBy(() -> run.call(() -> service.ask(ACTOR, "Which host?", List.of("a"),
                false, true, false, 300))).isInstanceOf(BusinessException.class).hasMessage("QUESTION_RUN_ENDED");
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_question", String.class)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"state='CANCELLED'", "run_id='other'", "requested_by=2", "session_id='other'",
            "request_version=2", "request_type='MCP_APPROVAL'", "answer_json='{}'", "expires_at=NOW(6)"})
    void publicationRechecksTheLockedQuestionAfterToolPreflight(String change) {
        var q = stage();
        jdbc.update("UPDATE ai_chat_question SET " + change + " WHERE id=?", q.id());
        assertThatThrownBy(() -> publish(q, q.tx())).hasMessage("QUESTION_RUN_ENDED");
        assertThat(continuations.findByWaitRef(q.id())).isNull();
        assertThat(q.notices().unread(1L, null)).isZero();
    }

    @Test void answerWaitsForPublicationCommitAndCannotLeaveALateUnreadNotice() throws Exception {
        var q = stage();
        var inserted = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var publisher = new DataSourceTransactionManager(jdbc.getDataSource()) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                inserted.complete(null);
                release.orTimeout(10, TimeUnit.SECONDS).join();
                super.doCommit(status);
            }
        };
        var publishing = CompletableFuture.supplyAsync(() -> publish(q, publisher));
        var deciding = new CompletableFuture<Void>();
        when(access.lockDecisionTurn("chat_1", "origin", 1L)).thenAnswer(call -> {
            deciding.complete(null);
            return null;
        });
        CompletableFuture<AiChatQuestionService.AnswerResult> decision;
        try {
            inserted.get(10, TimeUnit.SECONDS);
            assertThat(service.list("chat_1", 1L, true)).isEmpty();
            assertThat(q.notices().unread(1L, null)).isZero();
            decision = CompletableFuture.supplyAsync(() -> service.answer(q.id(), ANSWER, 1L, "ip"));
            deciding.get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> decision.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        } finally {
            release.complete(null);
        }
        String id = publishing.get(10, TimeUnit.SECONDS);
        assertThat(decision.get(10, TimeUnit.SECONDS).suspended()).isTrue();
        assertThat(continuations.find(id).state()).isEqualTo("READY");
        service.notifySuspendedAsk(id);
        assertThat(q.notices().list(1L, null, 10)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pending_tool_name='different'", "user_id=2", "session_id='other'",
            "suspended_run_id='other'", "expires_at=NOW(6)", "answer_json='{}'", "successor_run_id='next'"})
    void waitRefAloneCannotPublishOrAcceptAnAsk(String change) {
        var q = stage();
        String id = publish(q, q.tx());
        jdbc.update("UPDATE ai_chat_continuation SET " + change + " WHERE id=?", id);
        service.notifySuspendedAsk(id);
        assertThat(q.notices().unread(1L, null)).isZero();
        assertThat(service.list("chat_1", 1L, false)).isEmpty();
        assertThatThrownBy(() -> service.answer(q.id(), ANSWER, 1L, "ip")).isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question", String.class)).isEqualTo("PENDING");
        restart(q, "INTERRUPTED");
    }

    @Test void committedWaitSurvivesLostAcknowledgementAndRestartBeforeWaitingInput() {
        var q = stage();
        var publisher = new DataSourceTransactionManager(jdbc.getDataSource()) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                super.doCommit(status);
                throw new TransactionSystemException("lost acknowledgement");
            }
        };
        assertThatThrownBy(() -> publish(q, publisher)).hasMessageContaining("lost acknowledgement");
        var id = continuations.findByWaitRef(q.id()).id();
        assertThat(service.committedAsk(ACTOR, "origin", "MAIN", "QUESTION", q.id(), "call-1", "askUser"))
                .isEqualTo(id);
        assertThat(service.committedAsk(ACTOR, "origin", "MAIN", "QUESTION", q.id(), "other", "askUser")).isNull();
        restart(q, "WAITING_INPUT");
        restart(q, "WAITING_INPUT");
        assertThat(q.turns().current("chat_1").questionId()).isEqualTo(q.id());
        assertThat(q.turns().current("chat_1").status()).isEqualTo("WAITING_QUESTION");
        assertThat(q.notices().list(1L, null, 10)).extracting(ChatNotificationService.NotificationView::requestId)
                .containsExactly(q.id());
        assertThat(service.list("chat_1", 1L, true)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactly(q.id());
        assertThat(service.list("chat_1", 2L, false)).isEmpty();
        assertThat(service.answer(q.id(), ANSWER, 1L, "ip").suspended()).isTrue();
        assertThat(q.notices().unread(1L, null)).isZero();
        assertThat(continuations.find(id).state()).isEqualTo("READY");
        resume(q, id);
        restart(q, "WAITING_INPUT");
        assertThat(continuations.claimReady(id)).isNull();
        assertThat(jdbc.queryForList("SELECT successor_run_id FROM ai_chat_continuation WHERE wait_ref=?",
                String.class, q.id())).containsExactly("next");
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_question", String.class)).containsExactly(q.id());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveryNeverDiscardsAnAnswerOrReplaysABoundSuccessor(boolean alreadyResumed) {
        var q = stage();
        var id = publish(q, q.tx());
        assertThat(service.answer(q.id(), ANSWER, 1L, "ip").suspended()).isTrue();
        if (alreadyResumed) resume(q, id);
        var before = continuations.find(id);
        restart(q, "WAITING_INPUT");
        assertThat(continuations.find(id)).isEqualTo(before);
        assertThat(before.answerJson()).contains("ANSWERED");
        assertThat(q.notices().list(1L, null, 10)).isEmpty();
        if (!alreadyResumed) {
            assertThat(continuations.readyIds(1)).containsExactly(id);
            assertThat(q.turns().current("chat_1").status()).isEqualTo("WAITING_QUESTION");
            resume(q, id);
        }
        assertThat(continuations.find(id).state()).isEqualTo("RESUMED");
        assertThat(continuations.claimReady(id)).isNull();
        assertThat(q.turns().current("chat_1").activeRunId()).isEqualTo("next");
        assertThat(jdbc.queryForList("""
                SELECT i.source_ref FROM ai_chat_input i JOIN ai_chat_continuation c ON i.continuation_id=c.id
                WHERE c.suspended_run_id=i.run_id AND c.session_id=i.session_id AND c.successor_run_id='next'
                    AND i.decision='ANSWERED' AND i.input_kind='ASK' AND i.requested_by=1 AND i.execution_user_id=1
                """, String.class)).containsExactly(q.id());
    }

    private void resume(Staged q, String id) {
        var claim = continuations.claimReady(id);
        new TransactionTemplate(q.tx()).executeWithoutResult(status -> {
            assertThat(continuations.bindSuccessor(claim, "next")).isTrue();
            q.turns().registerResume(claim, "next", "auth", "runtime");
        });
    }

    @Test void legacyRepeatedCallCannotRequestAnAnswerOrRestartExecution() {
        var q = stage();
        var child = continuations.createWaitingWithFingerprint("chat_1", 1L, "origin", "SUBAGENT",
                "QUESTION", q.id(), "call-1", "askUser", payload(),
                new AiChatContinuationService.Fingerprint(null, null, "fp"), q.deadline());
        jdbc.update("UPDATE ai_chat_continuation SET wait_kind='REPEATED_CALL', pending_tool_name='listHosts', "
                + "parent_link_required=TRUE WHERE id=?", child);
        assertThat(continuations.interruptResuming()).isZero();
        assertThat(continuations.find(child).state()).isEqualTo("WAITING");
        assertThatThrownBy(() -> service.answer(q.id(), ANSWER, 1L, "ip")).hasMessage("QUESTION_RUN_ENDED");
        // The production run registry fences unfinished executions before startup recovery.
        restart(q, "INTERRUPTED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id=?", String.class, q.id()))
                .isEqualTo("PENDING");
        assertThat(continuations.interruptResuming()).isOne();
        assertThat(continuations.interruptResuming()).isZero();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id=?", String.class, q.id()))
                .isEqualTo("CANCELLED");
        assertThat(q.turns().current("chat_1").lastError()).isEqualTo("INTERRUPTED");
        assertThat(service.list("chat_1", 1L, false)).isEmpty();
        assertThat(q.notices().unread(1L, null)).isZero();
        assertThatThrownBy(() -> service.answer(q.id(), ANSWER, 1L, "ip")).isInstanceOf(BusinessException.class);
        assertThat(continuations.find(child).answerJson()).isNull();
        assertThat(continuations.claimReady(child)).isNull();
    }

    @Test void answerRejectsWrongVersionAndInvalidOptionWithoutChangingTheRow() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[\"a\",\"b\"],\"multiple\":false,\"allowText\":true,\"allowSkip\":true}");
        assertThatThrownBy(() -> service.answer("q1", new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("c"), null, 1), 1L, "ip")).hasMessage("QUESTION_OPTION_INVALID");
        assertThatThrownBy(() -> service.answer("q1", new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("a"), null, 2), 1L, "ip")).hasMessage("QUESTION_VERSION_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("PENDING");
    }

    @Test void onlyActiveOwnedPathsAreTraversedAndCyclesTerminate() {
        jdbc.update("""
                INSERT INTO ai_chat_session(id,parent_session_id,user_id,title,message_count,archived_at) VALUES
                    ('chat_1','child',1,'root',0,NULL), ('child','chat_1',1,'child',0,NULL),
                    ('other',NULL,1,'other',0,NULL), ('foreign','chat_1',2,'foreign',0,NULL),
                    ('archived','chat_1',1,'archived',0,NOW(6)), ('underForeign','foreign',1,'hidden',0,NULL),
                    ('underArchived','archived',1,'hidden',0,NULL)
                """);
        for (String id : List.of("chat_1", "child", "other", "foreign", "archived", "underForeign", "underArchived")) {
            insert("pending-" + id, id, "PENDING", "{}");
            insert("history-" + id, id, "REJECTED", "{}");
        }
        assertThat(service.list("chat_1", 1L, true)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactlyInAnyOrder("pending-chat_1", "pending-child");
        assertThat(service.history("chat_1", 1L, true)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactlyInAnyOrder("history-chat_1", "history-child");
        assertThat(service.list("chat_1", 1L, false)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactly("pending-chat_1");
        when(access.requireReadable("chat_1", 1L)).thenThrow(new BusinessException(403, "denied"));
        assertThatThrownBy(() -> service.history("chat_1", 1L, true)).hasMessage("denied");
        assertThatThrownBy(() -> service.list("chat_1", 1L, false)).hasMessage("denied");
    }

    @Test void scopeIncludesTheRootInItsCapAndFailsInsteadOfTruncating() {
        jdbc.update("""
                INSERT INTO ai_chat_session(id,parent_session_id,user_id,title,message_count)
                SELECT CONCAT('child-',n),'root',1,'child',0 FROM SYSTEM_RANGE(1,999) AS children(n)
                """);
        insert("atLimit", "child-999", "PENDING", "{}");
        assertThat(service.list("root", 1L, true)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactly("atLimit");
        jdbc.update("""
                INSERT INTO ai_chat_session(id,parent_session_id,user_id,title,message_count)
                VALUES('grandchild','child-999',1,'over limit',0)
                """);
        assertThatThrownBy(() -> service.history("root", 1L, true)).hasMessage("QUESTION_SCOPE_TOO_LARGE");
    }

    @Test void readsProjectExpiryWithoutDmlAndLeaveCleanupToOneTimerWinnerAfterRestart() throws Exception {
        var turns = mock(ChatTurnService.class);
        var notifications = mock(ChatNotificationService.class);
        ReflectionTestUtils.setField(service, "chatTurns", turns);
        ReflectionTestUtils.setField(service, "notifications", notifications);
        insert("due", "chat_1", "PENDING", "{}");
        var deadline = StorageTime.now().minusMinutes(1);
        jdbc.update("UPDATE ai_chat_question SET run_id='run-1',request_version=7,expires_at=? WHERE id='due'", deadline);
        var wait = continuations.createWaiting("chat_1", 1L, "run-1", "MAIN", "QUESTION", "due",
                "call-1", "askUser", payload(), "fingerprint", deadline);
        service.cancelOrphanedPending();

        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            var cards = service.snapshot(new AiChatReadScope("chat_1", 1L, Set.of("chat_1")));
            assertThat(cards.pending()).isEmpty();
            assertThat(cards.history()).singleElement().satisfies(card -> {
                assertThat(card.id()).isEqualTo("due");
                assertThat(card.state()).isEqualTo("EXPIRED");
                assertThat(card.version()).isEqualTo(7);
            });
            assertThat(service.list("chat_1", 1L, true)).isEmpty();
            assertThat(service.history("chat_1", 1L, true)).isEqualTo(cards.history());
            assertThat(jdbc.queryForList("""
                    SELECT LOWER(TRIM(sql_statement)) FROM information_schema.query_statistics
                    WHERE LOWER(sql_statement) LIKE '%ai_chat_question%'
                    """, String.class)).isNotEmpty().allMatch(sql -> sql.startsWith("select"));
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='due' AND resolved_at IS NULL",
                String.class)).isEqualTo("PENDING");
        assertThat(continuations.find(wait).state()).isEqualTo("WAITING");
        verifyNoInteractions(turns, notifications);

        CompletableFuture.allOf(CompletableFuture.runAsync(service::expirePending),
                CompletableFuture.runAsync(service::expirePending)).get(10, TimeUnit.SECONDS);
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='due' AND resolved_at IS NOT NULL",
                String.class)).isEqualTo("EXPIRED");
        assertThat(continuations.find(wait).state()).isEqualTo("EXPIRED");
        verify(turns).markQuestionExpired("chat_1", "run-1", "due");
        verify(notifications).resolveRequest("due");
    }

    @Test void restartRepairsTheWaitAndTurnEvenWhenBothNotificationAttemptsFail() {
        var tx = new DataSourceTransactionManager(jdbc.getDataSource());
        var turns = new ChatTurnService(jdbc, tx, null);
        var notices = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat_1',1,'chat',0)");
        turns.onRunStarted("chat_1", 1L, "run-1", "auth", "runtime", true);
        insert("due", "chat_1", "PENDING", "{}");
        var deadline = StorageTime.now().minusMinutes(1);
        jdbc.update("UPDATE ai_chat_question SET requested_by=1,run_id='run-1',expires_at=? WHERE id='due'", deadline);
        var wait = continuations.createWaiting("chat_1", 1L, "run-1", "MAIN", "QUESTION", "due",
                "call-1", "askUser", payload(), "fingerprint", deadline);
        turns.onRunEnded(new ChatRunEndedEvent("chat_1", "run-1", "WAITING_INPUT", false, true));
        notices.questionPending(1L, "chat_1", "run-1", "due", "Proceed?");

        // Stop at the first callback, after the question's independent commit.
        var interrupted = mock(AiChatContinuationService.class);
        doThrow(new IllegalStateException("interrupted")).when(interrupted).markExpiredByWaitRef("due");
        ReflectionTestUtils.setField(service, "continuations", interrupted);
        ReflectionTestUtils.setField(service, "chatTurns", turns);
        ReflectionTestUtils.setField(service, "notifications", notices);
        assertThatThrownBy(service::expirePending).hasMessage("interrupted");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='due'", String.class))
                .isEqualTo("EXPIRED");
        assertThat(continuations.find(wait).state()).isEqualTo("WAITING");
        assertThat(turns.current("chat_1").status()).isEqualTo("WAITING_QUESTION");
        assertThat(notices.unread(1L, null)).isOne();

        var restartedWaits = new AiChatContinuationService(jdbc, new ObjectMapper(), tx);
        var restartedTurns = new ChatTurnService(jdbc, tx, null);
        var restartedNotices = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        var metrics = new SimpleMeterRegistry();
        restartedNotices.setMetrics(metrics);
        ReflectionTestUtils.setField(restartedWaits, "notifications", restartedNotices);
        jdbc.execute("ALTER TABLE ai_chat_notification ADD CONSTRAINT fail_read CHECK (state='UNREAD')");
        new ContinuationResumer(restartedWaits, mock(AiChatService.class)).onStartup();
        assertThat(restartedWaits.find(wait).state()).isEqualTo("EXPIRED");
        assertThat(metrics.counter("easyshell.ai.notification.failures", "stage", "chat-notification-resolve").count())
                .isEqualTo(1.0);
        restartedTurns.reconcile();
        var turn = restartedTurns.current("chat_1");
        assertThat(turn.status()).isEqualTo("CANCELLED");
        assertThat(turn.lastError()).isEqualTo("WAIT_EXPIRED");
        assertThat(restartedTurns.attempts(turn.id())).singleElement().satisfies(attempt -> {
            assertThat(attempt.status()).isEqualTo("CANCELLED");
            assertThat(attempt.finished()).isTrue();
        });
        restartedNotices.reconcileTerminalQuestions();
        assertThat(metrics.counter("easyshell.ai.notification.failures", "stage",
                "chat-question-notification-reconcile").count()).isEqualTo(1.0);
        assertThat(restartedNotices.unread(1L, null)).isOne();
        jdbc.execute("ALTER TABLE ai_chat_notification DROP CONSTRAINT fail_read");
        restartedNotices.reconcileTerminalQuestions();
        assertThat(restartedNotices.unread(1L, null)).isZero();
        var readAt = restartedNotices.list(1L, null, 1).get(0).readAt();
        assertThat(readAt).isNotNull();
        restartedNotices.reconcileTerminalQuestions();
        assertThat(restartedNotices.list(1L, null, 1).get(0).readAt()).isEqualTo(readAt);
    }

    @Test void notificationRepairPagesPastLiveNoticesAndUsesOneGuardedBulkWritePerBatch() {
        int batch = ChatNotificationService.QUESTION_NOTICE_BATCH;
        var notices = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,request_type,question_text,schema_json,state,expires_at)
                SELECT CONCAT('q-',n),'root','ASK','question','{}','ANSWERED',NOW(6) FROM SYSTEM_RANGE(1,?) AS items(n)
                """, batch + 1);
        jdbc.update("""
                INSERT INTO ai_chat_notification(id,user_id,session_id,request_id,kind,title,dedupe_key)
                SELECT CONCAT('b-',id),1,'root',id,'QUESTION_PENDING','notice',id FROM ai_chat_question
                """);
        insert("live", "root", "PENDING", "{}");
        jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id='live'", StorageTime.now().minusMinutes(1));
        jdbc.update("""
                INSERT INTO ai_chat_notification(id,user_id,session_id,request_id,kind,title,dedupe_key)
                SELECT CONCAT('a-',n),1,'root','live','QUESTION_PENDING','notice',CONCAT('live-',n)
                FROM SYSTEM_RANGE(1,?) AS items(n)
                """, batch);
        for (String state : List.of("CANCELLED", "REJECTED", "SKIPPED")) {
            insert(state, "root", state, "{}");
            jdbc.update("""
                    INSERT INTO ai_chat_notification(id,user_id,session_id,request_id,kind,title,dedupe_key)
                    VALUES(?,1,'root',?,'QUESTION_PENDING','notice',?)
                    """, "z-" + state, state, state);
        }
        jdbc.update("UPDATE ai_chat_question SET requested_by=1 WHERE id='CANCELLED'");
        jdbc.update("""
                INSERT INTO ai_chat_notification(id,user_id,session_id,request_id,kind,title,dedupe_key) VALUES
                ('z-approval',1,'root','CANCELLED','APPROVAL_PENDING','notice','approval'),
                ('z-actor',2,'root','CANCELLED','QUESTION_PENDING','notice','other-actor'),
                ('z-session',1,'other','CANCELLED','QUESTION_PENDING','notice','other-session'),
                ('z-missing',1,'root','missing','QUESTION_PENDING','notice','missing')
                """);

        notices.reconcileTerminalQuestions();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_notification WHERE state='READ'", Integer.class))
                .isZero();
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            notices.reconcileTerminalQuestions();
            assertThat(jdbc.queryForObject("""
                    SELECT SUM(execution_count) FROM information_schema.query_statistics
                    WHERE LOWER(sql_statement) LIKE '%ai_chat_notification%'
                      AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                    """, Integer.class)).isEqualTo(2);
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_notification WHERE state='READ'", Integer.class))
                .isEqualTo(batch);
        notices.reconcileTerminalQuestions();
        assertThat(jdbc.queryForList("""
                SELECT DISTINCT request_id FROM ai_chat_notification WHERE state='UNREAD' AND read_at IS NULL
                """, String.class)).containsExactlyInAnyOrder("live", "CANCELLED", "missing");
        assertThat(jdbc.queryForList("""
                SELECT id FROM ai_chat_notification WHERE state='UNREAD' AND id LIKE 'z-%'
                """, String.class)).containsExactlyInAnyOrder("z-approval", "z-actor", "z-session", "z-missing");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_notification WHERE state='READ'", Integer.class))
                .isEqualTo(batch + 4);
    }

    @Test void deadlineIsExclusiveForAnswersAndBothListsUseOneInstant() {
        insert("due", "chat_1", "PENDING", "{}");
        insert("future", "chat_1", "PENDING", "{}");
        var deadline = StorageTime.now().withNano(123456000);
        jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id='due'", deadline);
        jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id='future'", deadline.plusNanos(1000));
        try (var clock = mockStatic(StorageTime.class, CALLS_REAL_METHODS)) {
            clock.when(StorageTime::now).thenReturn(deadline, deadline.plusSeconds(1));
            var cards = service.snapshot(new AiChatReadScope("chat_1", 1L, Set.of("chat_1")));
            assertThat(cards.pending()).extracting(AiChatQuestionService.QuestionView::id).containsExactly("future");
            assertThat(cards.history()).extracting(AiChatQuestionService.QuestionView::id).containsExactly("due");
            clock.when(StorageTime::now).thenReturn(deadline);
            assertThatThrownBy(() -> service.answer("due", new AiChatQuestionService.AnswerRequest(
                    "REJECT", List.of(), null, 1), 1L, "ip")).hasMessage("QUESTION_EXPIRED");
        }
    }

    @Test void mcpRequiresTheRequestingActorAndOnlyDurableWaitsAreActionable() {
        for (String id : List.of("staged", "mine", "foreign", "expired-mine", "expired-foreign")) {
            insert(id, "chat_1", "PENDING", "{}");
        }
        jdbc.update("""
                UPDATE ai_chat_question SET request_type='MCP_APPROVAL',run_id='run-1',
                    requested_by=CASE WHEN id LIKE '%foreign' THEN 2 ELSE 1 END
                """);
        jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id LIKE 'expired-%'", StorageTime.now().minusMinutes(1));
        continuations.createWaiting("chat_1", 1L, "run-1", "MAIN", "QUESTION", "mine",
                "call-1", "mcpLookup_test", QuestionWaitFixture.payload("call-1", "mcpLookup_test", "ip", null, null, ""),
                "fingerprint", StorageTime.now().plusMinutes(5));

        var cards = service.snapshot(new AiChatReadScope("chat_1", 1L, Set.of("chat_1")));
        assertThat(cards.pending()).extracting(AiChatQuestionService.QuestionView::id).containsExactly("mine");
        assertThat(cards.history()).extracting(AiChatQuestionService.QuestionView::id).containsExactly("expired-mine");
    }

    @Test void latestHistoryAndEarlierPageUseAnExclusiveTimestampAndIdAcrossTies() {
        var created = StorageTime.parse("2026-11-01T01:30:00.123456-04:00");
        var ids = IntStream.rangeClosed(1000, 1200).mapToObj(n -> "q" + n).toList();
        jdbc.batchUpdate("""
                INSERT INTO ai_chat_question(id,session_id,request_type,question_text,schema_json,state,
                    request_version,created_at,expires_at) VALUES(?,'chat_1','ASK','question','{}','ANSWERED',3,?,?)
                """, ids.stream().map(id -> new Object[]{id, created, created.plusDays(1)}).toList());
        var page = service.history("chat_1", 1L, false);
        assertThat(page).extracting(AiChatQuestionService.QuestionView::id).containsExactlyElementsOf(ids.subList(1, 201));
        assertThat(service.snapshot(new AiChatReadScope("chat_1", 1L, Set.of("chat_1"))).history()).isEqualTo(page);

        var oldest = page.get(0);
        String cursor = OffsetDateTime.parse(oldest.createdAt()).withOffsetSameInstant(ZoneOffset.ofHours(-5)).toString();
        insert("new", "chat_1", "REJECTED", "{}");
        jdbc.update("UPDATE ai_chat_question SET created_at=? WHERE id='new'", created.plusNanos(1000));
        var earlier = service.history("chat_1", 1L, false, cursor, oldest.id());
        assertThat(earlier).extracting(AiChatQuestionService.QuestionView::id).containsExactly("q1000");
        assertThat(service.history("chat_1", 1L, false, earlier.get(0).createdAt(), "q1000")).isEmpty();
        assertThat(service.history("chat_1", 1L, false, StorageTime.iso(created.plusNanos(1000)), "new"))
                .isEqualTo(page);
        assertThatThrownBy(() -> service.history("chat_1", 1L, false, cursor, null))
                .hasMessage("QUESTION_HISTORY_CURSOR_INVALID");
        assertThatThrownBy(() -> service.history("chat_1", 1L, false, null, "q1000"))
                .hasMessage("QUESTION_HISTORY_CURSOR_INVALID");
        assertThatThrownBy(() -> service.history("chat_1", 1L, false, "2026-11-01T01:30:00", "q1000"))
                .hasMessage("TIME_OFFSET_REQUIRED");
    }

    @Test void answerIsRejectedWhenItsRunIsNoLongerActive() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[\"a\"],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        jdbc.update("UPDATE ai_chat_question SET run_id='run-ended' WHERE id='q1'");
        var runs = mock(AiChatRuns.class);
        when(runs.isActive("run-ended")).thenReturn(false);
        ReflectionTestUtils.setField(service, "runs", runs);

        assertThatThrownBy(() -> service.answer("q1", new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("a"), null, 1), 1L, "ip")).hasMessage("QUESTION_RUN_ENDED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("PENDING");
    }

    @Test void suspendModeCreatesTheQuestionWithoutHoldingAThread() {

        String result = service.ask(new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global()),
                "Which host?", List.of("a", "b"), false, true, false, null);

        assertThat(result).contains("\"status\":\"WAITING_INPUT\"");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE session_id='chat_1'", String.class))
                .isEqualTo("PENDING");
    }

    @Test void answerResumesAWaitingContinuationEvenThoughTheOldRunEnded() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[\"a\"],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        jdbc.update("UPDATE ai_chat_question SET run_id='run-ended' WHERE id='q1'");
        var runs = mock(AiChatRuns.class);
        when(runs.isActive("run-ended")).thenReturn(false);
        ReflectionTestUtils.setField(service, "runs", runs);
        String continuationId = continuations.createWaiting("chat_1", 1L, "run-ended", "MAIN", "QUESTION",
                "q1", "call-1", "askUser", payload(), "fingerprint",
                continuations.questionExpiry("q1"));
        var resumer = mock(ContinuationResumer.class);
        when(resumer.tryResume(continuationId)).thenReturn("run-2");
        ReflectionTestUtils.setField(service, "continuationResumer", resumer);

        var answer = service.answer("q1", new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("a"), null, 1), 1L, "ip");

        assertThat(answer.question().state()).isEqualTo("ANSWERED");
        assertThat(answer.resumedRunId()).isEqualTo("run-2");
        assertThat(answer.suspended()).isTrue();
        assertThat(continuations.find(continuationId).state()).isEqualTo("READY");
        assertThat(continuations.find(continuationId).answerJson()).contains("\"status\":\"ANSWERED\"");
        verify(resumer).tryResume(continuationId);
    }

    @Test void startupKeepsQuestionsOwnedByAnActiveContinuation() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        continuations.createWaiting("chat_1", 1L, "run-1", "MAIN", "QUESTION", "q1", "call-1",
                "askUser", payload(), "fingerprint",
                StorageTime.now().plusMinutes(10));

        service.cancelOrphanedPending();

        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("PENDING");
    }

    @Test void startupCancelsEveryOrphanedPendingQuestion() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        insert("q2", "chat_1", "ANSWERED", "{\"options\":[],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");

        service.cancelOrphanedPending();

        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q2'", String.class))
                .isEqualTo("ANSWERED");
    }

    private com.easyshell.server.ai.orchestrator.ContinuationPayload payload() {
        return QuestionWaitFixture.ask("call-1");
    }

    private void insert(String id, String sessionId, String state, String schema) {
        jdbc.update("INSERT INTO ai_chat_question(id,session_id,request_type,question_text,schema_json,state,"
                        + "request_version,expires_at) VALUES(?,?,?,?,?,?,1,?)",
                id, sessionId, "ASK", "question " + id, schema, state, StorageTime.now().plusMinutes(5));
    }
}
