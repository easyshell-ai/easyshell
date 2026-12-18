package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.*;

class AiChildAskExpiryTest {
    private final DriverManagerDataSource db = new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(db);
    private final DataSourceTransactionManager manager = new DataSourceTransactionManager(db);
    private final ObjectMapper json = new ObjectMapper();
    private final AiSessionAccess access = mock(AiSessionAccess.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final SessionDeliveryGate gate = mock(SessionDeliveryGate.class);
    private final SubagentTerminalNotificationService reports = new SubagentTerminalNotificationService(
            jdbc, sessions, new AiChatQueueRepository(jdbc), gate, new SensitiveDataFilter(), json, manager);
    private final ChatTurnService turns = new ChatTurnService(jdbc, manager, null);
    private final AiChatContinuationService waits = newWaits();
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiChatQuestionService questions = new AiChatQuestionService(jdbc, json, users,
            access, audit, new SensitiveDataFilter(), manager);
    private final JdbcChatRunStore store = new JdbcChatRunStore(new ChatRunRepository(jdbc), json, manager);
    private final LocalDateTime future = StorageTime.now().plusHours(1).withNano(0);
    private final LocalDateTime past = future.minusDays(1);
    private final ContinuationPayload payload = QuestionWaitFixture.payload("call", "askUser", "scheduler", null,
            new ContinuationPayload.SubAgentSpec("worker", "private instructions", "[]", "provider", "model"),
            "private partial");

    private AiChatContinuationService newWaits() {
        return newWaits(manager);
    }

    private AiChatContinuationService newWaits(DataSourceTransactionManager transactions) {
        var service = new AiChatContinuationService(jdbc, json, transactions, access);
        ReflectionTestUtils.setField(service, "subagentNotifications", reports);
        ReflectionTestUtils.setField(service, "chatTurns", turns);
        return service;
    }

    @BeforeEach void setUp() {
        var actor = new User();
        actor.setId(7L);
        actor.setUsername("actor");
        actor.setStatus(1);
        when(users.requireActive(7L)).thenReturn(actor);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(7,'actor','x','USER',1)");
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,parent_session_id,agent_name,title,message_count)
                VALUES('parent',7,NULL,NULL,'root',0),('child',7,'parent','worker','task',0)
                """);
        var mapper = BeanPropertyRowMapper.newInstance(AiChatSession.class);
        when(sessions.findById(anyString())).thenAnswer(call -> jdbc.query(
                "SELECT * FROM ai_chat_session WHERE id=?", mapper, call.getArgument(0, String.class)).stream().findFirst());
        ReflectionTestUtils.setField(questions, "continuations", waits);
        ReflectionTestUtils.setField(questions, "chatTurns", turns);
    }

    @AfterEach void close() {
        jdbc.execute("SHUTDOWN");
        verifyNoInteractions(gate);
    }

    private void snapshot(String id, String status, boolean finished) {
        snapshot("child", id, status, finished);
    }

    private void snapshot(String session, String id, String status, boolean finished) {
        store.save(new ChatRunRecord(new AiChatRuns.Snapshot(id, session, status, 1, 0,
                "private partial", false, List.of(), "PERSISTENT", 42L), finished));
    }

    private String ask(String runId) {
        String ref = "q";
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,
                    state,request_version,requested_by,expires_at)
                VALUES(?,'child',?,'ASK','private question','{}','PENDING',1,7,?)
                """, ref, runId, future);
        return waits.createWaitingWithFingerprint("child", 7L, runId, "SUBAGENT",
                "QUESTION", ref, "call", "askUser", payload, null, future);
    }

    private void deadline() {
        deadline("q");
    }

    private void deadline(String ref) {
        new TransactionTemplate(manager).executeWithoutResult(tx -> {
            assertThat(jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id=?", past, ref)).isOne();
            assertThat(jdbc.update("UPDATE ai_chat_continuation SET expires_at=? WHERE wait_ref=?", past, ref)).isOne();
        });
    }

    private String status(String id) {
        return store.find(id).orElseThrow().snapshot().status();
    }

    private String questionState() {
        return jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q'", String.class);
    }

    private void assertReport(String id) {
        assertThat(status(id)).isEqualTo("FAILED");
        var report = reports.findByChildRunId(id).orElseThrow();
        assertThat(report.childSessionId()).isEqualTo("child");
        assertThat(report.parentSessionId()).isEqualTo("parent");
        assertThat(report.userId()).isEqualTo(7L);
        assertThat(report.sourceIp()).isNull();
        assertThat(report.terminalStatus()).isEqualTo("FAILED");
        assertThat(report.resultBody()).doesNotContain("private");
        assertThat(report.state()).isEqualTo("PENDING");
        assertThat(report.queueItemId()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_subagent_notification", Integer.class)).isOne();
        assertThat(waits.readyIds(10)).isEmpty();
    }

    private void assertFailed(String session, String run) {
        assertThat(status(run)).isEqualTo("FAILED");
        var turn = turns.current(session);
        assertThat(turn.status()).isEqualTo("FAILED");
        assertThat(turn.activeRunId()).isNull();
        assertThat(turns.attempts(turn.id())).filteredOn(a -> a.runId().equals(run)).singleElement()
                .satisfies(a -> {
                    assertThat(a.status()).isEqualTo("FAILED");
                    assertThat(a.finished()).isTrue();
                });
    }

    private AiChatContinuationService.Row stopBeforeSettlement(boolean answered) {
        var runs = new AiChatRuns(store) {
            @Override void scheduleSubscription(Runnable task) { task.run(); }
        };
        runs.setContinuations(waits);
        String run;
        String id;
        try {
            var execution = new OrchestrationRun();
            run = runs.start("child", Flux.never(), new CompletableFuture<>(), () -> execution).runId();
            turns.onRunStarted("child", 7L, run, null, null, true);
            id = ask(run);
            execution.markWaitingInput();
            if (answered) {
                new TransactionTemplate(manager).executeWithoutResult(tx -> {
                    jdbc.update("""
                            UPDATE ai_chat_question SET state='ANSWERED',answer_json='{}',resolved_by=7,resolved_at=NOW(6)
                            WHERE id='q'
                            """);
                    assertThat(waits.markReady("q", "{}")).isNotNull();
                });
            }
            runs.stop(run);
            assertThat(status(run)).isEqualTo("STOPPING");
        } finally {
            runs.shutdownFlushWorkers();
        }
        var stopped = waits.find(id);
        assertThat(stopped.suspendedRunId()).isEqualTo(run);
        return stopped;
    }

    private AiChatQuestionService.AnswerResult answer() {
        return questions.answer("q", new AiChatQuestionService.AnswerRequest("ANSWER", null, "yes", 1), 7L, "ip");
    }

    private void assertNoDecision(String state) {
        assertThat(jdbc.queryForList("""
                SELECT state FROM ai_chat_question WHERE id='q' AND answer_json IS NULL AND resolved_by IS NULL
                """, String.class)).containsExactly(state);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_subagent_notification", Integer.class)).isZero();
        verifyNoInteractions(audit);
    }

    @Test void stoppingRejectsAnAnswerBeforeRestart() {
        var before = stopBeforeSettlement(false);
        assertThatThrownBy(this::answer).isInstanceOf(BusinessException.class).hasMessage("QUESTION_RUN_ENDED");
        assertThat(waits.find(before.id())).isEqualTo(before);
        assertThat(status(before.suspendedRunId())).isEqualTo("STOPPING");
        assertNoDecision("PENDING");
    }

    @Test void answerCannotOvertakeTheStartupScanOfAnInterruptedWait() throws Exception {
        var before = stopBeforeSettlement(false);
        store.interruptActive();
        assertThat(status(before.suspendedRunId())).isEqualTo("INTERRUPTED");
        assertThat(before.state()).isEqualTo("WAITING");
        assertThat(before.version()).isOne();

        var scanned = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var restarted = newWaits(new DataSourceTransactionManager(db) {
            @Override protected void doBegin(Object tx, TransactionDefinition definition) {
                // The candidate page has been read. Pause before interruptClaim locks the origin.
                scanned.complete(null);
                release.orTimeout(10, TimeUnit.SECONDS).join();
                super.doBegin(tx, definition);
            }
        });
        var chat = mock(AiChatService.class);
        var resumer = new ContinuationResumer(restarted, chat);
        ReflectionTestUtils.setField(questions, "continuations", restarted);
        ReflectionTestUtils.setField(questions, "continuationResumer", resumer);
        var startup = CompletableFuture.runAsync(resumer::onStartup);
        Throwable rejected;
        try {
            scanned.get(10, TimeUnit.SECONDS);
            assertThat(waits.find(before.id())).isEqualTo(before);
            rejected = catchThrowable(this::answer);
        } finally {
            release.complete(null);
            startup.get(10, TimeUnit.SECONDS);
        }

        var closed = restarted.find(before.id());
        assertThat(closed.state()).isEqualTo("INTERRUPTED");
        assertThat(rejected).isInstanceOf(BusinessException.class).hasMessage("QUESTION_RUN_ENDED");
        assertThat(closed.version()).isEqualTo(2);
        assertThat(closed.answerJson()).isNull();
        assertThat(closed.successorRunId()).isNull();
        assertThat(closed.payloadJson()).isNull();
        turns.reconcile();
        resumer.retryReady();
        assertThat(restarted.findActiveBySession("child")).isNull();
        assertThat(turns.current("child").lastError()).isEqualTo("INTERRUPTED");
        assertThat(turns.attempts(turns.current("child").id())).singleElement().satisfies(attempt -> {
            assertThat(attempt.runId()).isEqualTo(before.suspendedRunId());
            assertThat(attempt.finished()).isTrue();
        });
        assertNoDecision("CANCELLED");
        verifyNoInteractions(chat);
    }

    @ParameterizedTest
    @CsvSource({"parent,RUNNING,false", "child,RUNNING,true", "child,WAITING_INPUT,false", "child,UNKNOWN,true"})
    void aConflictingSnapshotIsNotAMissingLegacyOrigin(String session, String status, boolean finished) {
        snapshot(session, "origin", status, finished);
        var before = waits.find(ask("origin"));
        assertThatThrownBy(this::answer).isInstanceOf(BusinessException.class).hasMessage("QUESTION_RUN_ENDED");
        assertThat(waits.find(before.id())).isEqualTo(before);
        assertNoDecision("PENDING");
    }

    @ParameterizedTest
    @CsvSource({"RUNNING,false", "WAITING_INPUT,true", ",false"})
    void fastSettledAndPreSnapshotAnswersCanStillResume(String status, boolean finished) {
        if (status != null) snapshot("origin", status, finished);
        String id = ask("origin");
        if (status == null) jdbc.update("UPDATE ai_chat_question SET requested_by=NULL WHERE id='q'");
        var result = answer();
        assertThat(result.suspended()).isTrue();
        assertThat(result.question().answerText()).isEqualTo("yes");
        assertThat(result.question().resolvedBy()).isEqualTo(7L);
        assertThat(waits.find(id).state()).isEqualTo("READY");
        var claim = waits.claimReady(id);
        assertThat(claim).isNotNull();
        var next = new ChatRunRecord(new AiChatRuns.Snapshot("next", "child", "RUNNING", 1, 0,
                "", false, List.of(), "PERSISTENT"), false);
        assertThat(store.admit(next, () -> waits.bindSuccessor(claim, "next"))).isTrue();
        assertThat(waits.find(id).successorRunId()).isEqualTo("next");
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void stoppedChildCannotResumeAfterCrashBeforeTerminalCommit(boolean answered, boolean reconcileFirst) {
        var stopped = stopBeforeSettlement(answered);
        String run = stopped.suspendedRunId();
        String id = stopped.id();
        store.interruptActive();
        if (reconcileFirst) turns.reconcile();
        var chat = mock(AiChatService.class);
        var restarted = newWaits();
        var resumer = new ContinuationResumer(restarted, chat);
        resumer.onStartup();
        turns.reconcile();
        resumer.retryReady();
        verifyNoInteractions(chat);
        assertThat(status(run)).isEqualTo("INTERRUPTED");
        assertThat(restarted.findActiveBySession("child")).isNull();
        var closed = restarted.find(id);
        assertThat(closed.state()).isEqualTo("INTERRUPTED");
        assertThat(closed.successorRunId()).isNull();
        assertThat(closed.answerJson()).isEqualTo(answered ? "{}" : null);
        assertThat(questionState()).isEqualTo(answered ? "ANSWERED" : "CANCELLED");
        var turn = turns.current("child");
        assertThat(turn.lastError()).isEqualTo("INTERRUPTED");
        assertThat(turns.attempts(turn.id())).singleElement().satisfies(attempt -> {
            assertThat(attempt.runId()).isEqualTo(run);
            assertThat(attempt.finished()).isTrue();
        });
        assertThat(reports.findByChildRunId(run)).isEmpty();
    }

    @Test void aConflictingInterruptedAskIsNeitherClaimedNorRewritten() {
        snapshot("origin", "INTERRUPTED", true);
        var id = ask("origin");
        assertThat(waits.markReady("q", "{}")).isNotNull();
        jdbc.update("UPDATE ai_chat_question SET requested_by=8 WHERE id='q'");
        var before = waits.find(id);
        var chat = mock(AiChatService.class);
        new ContinuationResumer(waits, chat).onStartup();
        verifyNoInteractions(chat);
        assertThat(waits.claimReady(id)).isNull();
        assertThat(waits.find(id)).isEqualTo(before);
        assertThat(questionState()).isEqualTo("PENDING");
    }

    private String historicalWait() {
        turns.onRunStarted("child", 7L, "origin", null, null, true);
        snapshot("origin", "WAITING_INPUT", true);
        var id = ask("origin");
        jdbc.update("UPDATE ai_chat_continuation SET parent_link_required=TRUE WHERE id=?", id);
        turns.onRunEnded(new ChatRunEndedEvent("child", "origin", "WAITING_INPUT", false, true));
        assertThat(turns.current("child").status()).isEqualTo("WAITING_QUESTION");
        return id;
    }

    @Test void interruptionRollsBackEveryWriteAndOnlyPublishesTheExactCommittedDecision() {
        var id = historicalWait();
        var before = waits.find(id);
        var notices = mock(ChatNotificationService.class);
        ReflectionTestUtils.setField(waits, "notifications", notices);
        jdbc.execute("ALTER TABLE ai_chat_run_attempt ADD CONSTRAINT reject_close CHECK (status<>'FAILED')");
        assertThatThrownBy(waits::interruptResuming).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(waits.find(id)).isEqualTo(before);
        assertThat(questionState()).isEqualTo("PENDING");
        assertThat(status("origin")).isEqualTo("WAITING_INPUT");
        assertThat(turns.current("child").status()).isEqualTo("WAITING_QUESTION");
        verifyNoInteractions(notices);
        jdbc.execute("ALTER TABLE ai_chat_run_attempt DROP CONSTRAINT reject_close");
        assertThat(waits.interruptResuming()).isOne();
        assertThat(waits.interruptResuming()).isZero();
        assertThat(waits.find(id).state()).isEqualTo("INTERRUPTED");
        assertThat(waits.find(id).answerJson()).isNull();
        assertThat(waits.find(id).payloadJson()).isNull();
        assertThat(questionState()).isEqualTo("CANCELLED");
        assertFailed("child", "origin");
        verify(notices).resolveRequest("q");
        assertThat(reports.findByChildRunId("origin")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"actor", "session", "run", "version", "deadline", "type", "turn", "attempt",
            "duplicate-turn", "unknown-attempt"})
    void historicalWaitCannotConsumeAnUnrelatedQuestionOrAttempt(String mismatch) {
        var id = historicalWait();
        switch (mismatch) {
            case "actor" -> jdbc.update("UPDATE ai_chat_question SET requested_by=8 WHERE id='q'");
            case "session" -> jdbc.update("UPDATE ai_chat_question SET session_id='parent' WHERE id='q'");
            case "run" -> jdbc.update("UPDATE ai_chat_question SET run_id='other' WHERE id='q'");
            case "version" -> jdbc.update("UPDATE ai_chat_question SET request_version=2 WHERE id='q'");
            case "deadline" -> jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id='q'", future.plusDays(1));
            case "type" -> jdbc.update("UPDATE ai_chat_question SET request_type='MCP_APPROVAL' WHERE id='q'");
            case "turn" -> jdbc.update("UPDATE ai_chat_turn SET question_id='other' WHERE active_run_id='origin'");
            case "attempt" -> jdbc.update("UPDATE ai_chat_run_attempt SET session_id='parent' WHERE run_id='origin'");
            case "unknown-attempt" -> {
                jdbc.update("UPDATE ai_chat_run_snapshot SET status='UNKNOWN' WHERE run_id='origin'");
                jdbc.update("UPDATE ai_chat_run_attempt SET session_id='parent' WHERE run_id='origin'");
            }
            case "duplicate-turn" -> jdbc.update("""
                    INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id,question_id,created_at)
                    VALUES('older','child',7,'WAITING_QUESTION','origin','q',?)
                    """, past);
        }
        var originalStatus = status("origin");
        var before = waits.find(id);
        var turn = turns.current("child");
        var attempts = turns.attempts(turn.id());
        var notices = mock(ChatNotificationService.class);
        ReflectionTestUtils.setField(waits, "notifications", notices);
        questions.cancelOrphanedPending();
        assertThat(waits.interruptResuming()).isZero();
        waits.repairOrphanedWaitingRuns();
        questions.cancelOrphanedPending();
        turns.reconcile();
        assertThat(waits.find(id)).isEqualTo(before);
        assertThat(questionState()).isEqualTo("PENDING");
        assertThat(status("origin")).isEqualTo(originalStatus);
        assertThat(turns.current("child")).isEqualTo(turn);
        assertThat(turns.attempts(turn.id())).isEqualTo(attempts);
        assertThat(reports.findByChildRunId("origin")).isEmpty();
        verifyNoInteractions(notices);
    }

    @Test void unknownWaitVersionCannotBeExpiredThroughTheQuestionTimer() {
        var id = historicalWait();
        deadline();
        jdbc.update("UPDATE ai_chat_continuation SET payload_version=99,loop_kind='MAIN',parent_link_required=FALSE WHERE id=?", id);
        var before = waits.find(id);
        assertThat(waits.interruptResuming()).isZero();
        assertThat(waits.expireDue()).isZero();
        questions.expirePending();
        waits.repairOrphanedWaitingRuns();
        turns.reconcile();
        assertThat(waits.find(id)).isEqualTo(before);
        assertThat(questionState()).isEqualTo("PENDING");
        assertThat(status("origin")).isEqualTo("WAITING_INPUT");
        assertThat(turns.current("child").status()).isEqualTo("WAITING_QUESTION");
        assertThat(reports.findByChildRunId("origin")).isEmpty();
    }

    @Test void interruptedWaitCannotTurnAnUnknownOutcomeIntoAFailureOrAReport() {
        var id = historicalWait();
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='UNKNOWN' WHERE run_id='origin'");
        assertThat(waits.interruptResuming()).isOne();
        waits.repairOrphanedWaitingRuns();
        turns.reconcile();
        assertThat(waits.find(id).state()).isEqualTo("INTERRUPTED");
        assertThat(status("origin")).isEqualTo("UNKNOWN");
        assertThat(turns.current("child").status()).isEqualTo("UNKNOWN");
        assertThat(turns.attempts(turns.current("child").id())).extracting(ChatTurnService.Attempt::status)
                .containsExactly("UNKNOWN");
        assertThat(reports.findByChildRunId("origin")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eitherDeadlineWorkerCanWinWithoutReplayingAnAsk(boolean questionFirst) {
        turns.onRunStarted("child", 7L, "origin", null, null, true);
        snapshot("origin", "WAITING_INPUT", true);
        String id = ask("origin");
        turns.onRunEnded(new ChatRunEndedEvent("child", "origin", "WAITING_INPUT", false, true));
        assertThat(turns.current("child").status()).isEqualTo("WAITING_QUESTION");
        waits.markExpiredByWaitRef("q");
        assertThat(waits.find(id).state()).isEqualTo("WAITING");
        assertThat(reports.findByChildRunId("origin")).isEmpty();
        deadline();
        if (questionFirst) questions.expirePending();
        else assertThat(waits.expireDue()).isOne();
        assertReport("origin");
        turns.reconcile();
        var turn = turns.current("child");
        assertThat(turn.status()).isEqualTo("FAILED");
        assertThat(turn.activeRunId()).isNull();
        assertThat(turns.attempts(turn.id())).singleElement()
                .satisfies(attempt -> assertThat(attempt.status()).isEqualTo("FAILED"));
        var expired = waits.find(id);
        assertThat(expired.state()).isEqualTo("EXPIRED");
        assertThat(expired.payloadJson()).isNull();
        assertThat(expired.successorRunId()).isNull();
        assertThat(questionState()).isEqualTo("EXPIRED");
        assertThat(store.find("origin").orElseThrow().snapshot().assistantMessageId()).isEqualTo(42L);
        questions.expirePending();
        waits.expireDue();
        waits.markExpiredByWaitRef("q");
        newWaits().repairOrphanedWaitingRuns();
        assertThat(waits.find(id)).isEqualTo(expired);
        assertReport("origin");
    }

    @Test void competingWorkersCannotSeeOrPublishAPartialExpiry() throws Exception {
        snapshot("origin", "WAITING_INPUT", true);
        String child = ask("origin");
        deadline();
        var written = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var paused = newWaits(new DataSourceTransactionManager(db) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                written.complete(null);
                release.orTimeout(10, TimeUnit.SECONDS).join();
                super.doCommit(status);
            }
        });
        var first = CompletableFuture.runAsync(() -> paused.markExpiredByWaitRef("q"));
        CompletableFuture<Void> second;
        try {
            written.get(5, TimeUnit.SECONDS);
            assertThat(status("origin")).isEqualTo("WAITING_INPUT");
            assertThat(waits.find(child).state()).isEqualTo("WAITING");
            assertThat(questionState()).isEqualTo("PENDING");
            assertThat(reports.findByChildRunId("origin")).isEmpty();
            second = CompletableFuture.runAsync(questions::expirePending);
        } finally {
            release.complete(null);
        }
        CompletableFuture.allOf(first, second).get(10, TimeUnit.SECONDS);
        assertThat(waits.find(child).version()).isEqualTo(2);
        assertReport("origin");
    }

    @ParameterizedTest
    @ValueSource(strings = {"continuation", "question", "legacy"})
    void rollbackPreservesTheExactSnapshotForRestartAfterEitherIndependentCommit(String first) {
        snapshot("origin", "WAITING_INPUT", true);
        String id = ask("origin");
        deadline();
        jdbc.execute("ALTER TABLE ai_chat_subagent_notification ADD CONSTRAINT reject_outbox CHECK (user_id<>7)");
        switch (first) {
            case "question" -> assertThatThrownBy(questions::expirePending)
                    .isInstanceOf(DataIntegrityViolationException.class);
            case "legacy" -> {
                jdbc.update("UPDATE ai_chat_question SET state='EXPIRED',resolved_at=NOW(6) WHERE id='q'");
                jdbc.update("""
                        UPDATE ai_chat_continuation SET state='EXPIRED',payload_json=NULL,resolved_at=NOW(6),
                            version=version+1 WHERE id=?
                        """, id);
            }
            default -> assertThat(waits.expireDue()).isZero();
        }
        waits.repairOrphanedWaitingRuns();
        assertThat(questionState()).isEqualTo("continuation".equals(first) ? "PENDING" : "EXPIRED");
        assertThat(waits.find(id).state()).isEqualTo("legacy".equals(first) ? "EXPIRED" : "WAITING");
        assertThat(status("origin")).isEqualTo("WAITING_INPUT");
        assertThat(reports.findByChildRunId("origin")).isEmpty();
        jdbc.execute("ALTER TABLE ai_chat_subagent_notification DROP CONSTRAINT reject_outbox");
        var restarted = newWaits();
        store.interruptActive();
        restarted.interruptResuming();
        restarted.expireDue();
        restarted.repairOrphanedWaitingRuns();
        assertReport("origin");
    }

    @Test void activeRunDefersExpiryAndLostWaitAcknowledgementCannotUndoItsCommittedFailure() {
        var faulty = new JdbcChatRunStore(new ChatRunRepository(jdbc), json, manager) {
            @Override public void save(ChatRunRecord record) {
                super.save(record);
                if (record.finished()) throw new TransactionSystemException("Lost acknowledgement");
            }
        };
        var runs = new AiChatRuns(faulty) {
            @Override void scheduleSubscription(Runnable task) { task.run(); }
        };
        var events = new java.util.concurrent.CopyOnWriteArrayList<Object>();
        runs.setEventPublisher(events::add);
        try {
            var settled = new CompletableFuture<Void>();
            var execution = new OrchestrationRun();
            String id = runs.start("child", Flux.empty(), settled, () -> execution).runId();
            String child = ask(id);
            deadline();
            assertThat(waits.expireDue()).isZero();
            assertThat(waits.find(child).state()).isEqualTo("WAITING");
            assertThat(status(id)).isEqualTo("RUNNING");
            assertThat(reports.findByChildRunId(id)).isEmpty();
            execution.markWaitingInput();
            settled.complete(null);
            assertThat(runs.snapshot(id).finalized()).isFalse();
            assertThat(status(id)).isEqualTo("WAITING_INPUT");
            assertThat(waits.expireDue()).isOne();
            runs.flushPending();
            assertThat(events).containsExactly(new ChatRunEndedEvent("child", id, "FAILED", false, false));
            assertThat(runs.snapshot(id).finalized()).isTrue();
            assertThat(runs.latest("child").status()).isEqualTo("FAILED");
            assertReport(id);
        } finally {
            runs.shutdownFlushWorkers();
        }
    }

    @Test void manualStopWhileTheQuestionWorkerExpiresAnActiveAskKeepsTheCancellationOutcome() {
        var runs = new AiChatRuns(store) {
            @Override void scheduleSubscription(Runnable task) { task.run(); }
        };
        runs.setContinuations(waits);
        try {
            var settled = new CompletableFuture<Void>();
            var execution = new OrchestrationRun();
            String id = runs.start("child", Flux.never(), settled, () -> execution).runId();
            runs.observeFinalization(id, (terminal, response) -> {
                reports.recordForChildSession("child", id, terminal.status(), response, 7L, null);
                return null;
            });
            String child = ask(id);
            execution.markWaitingInput();
            deadline();
            questions.expirePending();
            assertThat(questionState()).isEqualTo("EXPIRED");
            assertThat(waits.find(child).state()).isEqualTo("WAITING");
            runs.stop(id);
            assertThat(waits.expireDue()).isZero();
            assertThat(reports.findByChildRunId(id)).isEmpty();
            settled.complete(null);
            waits.markExpiredByWaitRef("q");
            waits.repairOrphanedWaitingRuns();
            assertThat(status(id)).isEqualTo("CANCELLED");
            assertThat(waits.find(child).state()).isEqualTo("CANCELLED");
            assertThat(reports.findByChildRunId(id).orElseThrow().terminalStatus()).isEqualTo("CANCELLED");
        } finally {
            runs.shutdownFlushWorkers();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "INTERRUPTED", "CANCELLED", "FAILED", "COMPLETED"})
    void anotherTerminalFactIsNeverExpiryEvidence(String status) {
        snapshot("origin", status, true);
        ask("origin");
        deadline();
        questions.expirePending();
        waits.expireDue();
        waits.repairOrphanedWaitingRuns();
        assertThat(status("origin")).isEqualTo(status);
        assertThat(reports.findByChildRunId("origin")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"unlinked", "actor", "owner", "session", "run", "deadline", "cancelled", "answered"})
    void staleExpiryCannotBorrowAuthorityOrOvertakeAnotherDecision(String scenario) {
        snapshot("origin", "WAITING_INPUT", true);
        String child = ask("origin");
        deadline();
        switch (scenario) {
            case "unlinked" -> jdbc.update("UPDATE ai_chat_continuation SET parent_link_required=TRUE WHERE id=?", child);
            case "actor" -> jdbc.update("UPDATE ai_chat_question SET requested_by=8 WHERE id='q'");
            case "owner" -> jdbc.update("UPDATE ai_chat_session SET user_id=8 WHERE id='child'");
            case "session" -> jdbc.update("UPDATE ai_chat_question SET session_id='parent' WHERE id='q'");
            case "run" -> jdbc.update("UPDATE ai_chat_question SET run_id='different' WHERE id='q'");
            case "deadline" -> jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id='q'", future);
            case "cancelled" -> jdbc.update("UPDATE ai_chat_question SET state='CANCELLED',resolved_at=NOW(6) WHERE id='q'");
            case "answered" -> waits.markReady("q", "{}");
        }
        var prior = waits.find(child);
        waits.markExpiredByWaitRef("q");
        waits.expireDue();
        waits.repairOrphanedWaitingRuns();
        assertThat(waits.find(child)).isEqualTo(prior);
        assertThat(status("origin")).isEqualTo("WAITING_INPUT");
        assertThat(reports.findByChildRunId("origin")).isEmpty();
    }
}
