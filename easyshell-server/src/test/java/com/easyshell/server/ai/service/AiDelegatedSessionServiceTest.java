package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiDelegatedSessionServiceTest {
    static final class ChildDatabase {
        final JdbcTemplate jdbc;
        final JdbcChatRunStore store;
        final ChatTurnService turns;

        ChildDatabase() {
            var dataSource = new DriverManagerDataSource(
                    TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
            jdbc = new JdbcTemplate(dataSource);
            jdbc.update("""
                    INSERT INTO ai_chat_session(id,user_id,parent_session_id,title,message_count)
                    VALUES('parent',7,NULL,'parent',0)
                    """);
            var transactions = new DataSourceTransactionManager(dataSource);
            store = new JdbcChatRunStore(new ChatRunRepository(jdbc), new ObjectMapper(), transactions);
            turns = new ChatTurnService(jdbc, transactions, ignored -> {});
        }

        void stageChild(AiDelegatedSessionWriter writer, AiToolContext parent, AiToolContext child) {
            when(writer.newChild(parent)).thenReturn(child);
            when(writer.create(eq(parent), eq("child"), any(), eq("task"), anyString())).thenAnswer(call -> {
                jdbc.update("""
                        INSERT INTO ai_chat_session(id,user_id,parent_session_id,title,message_count)
                        VALUES('child',7,'parent','child',1)
                        """);
                var task = new AiChatMessage();
                task.setId(41L);
                task.setSessionId("child");
                task.setRole("user");
                task.setContent(call.getArgument(4));
                jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(41,'child','user',?)",
                        task.getContent());
                return task;
            });
        }

        void assertDelegation(String run) {
            assertThat(jdbc.queryForList("""
                    SELECT i.run_id FROM ai_chat_input i JOIN ai_chat_message m ON m.id=i.message_id
                        AND m.session_id=i.session_id AND m.role='user' AND m.content='prompt'
                    JOIN ai_chat_session s ON s.id=i.session_id AND s.parent_session_id=i.source_ref
                    JOIN ai_chat_run_attempt a ON a.run_id=i.run_id AND a.session_id=i.session_id
                    WHERE i.input_kind='DELEGATION' AND i.requested_by IS NULL AND i.execution_user_id=7
                        AND i.delivery='DIRECT' AND i.source_ref='parent' AND i.session_id='child'
                    """, String.class)).containsExactly(run);
        }

        long append(String content) {
            jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(42,'child','assistant',?)", content);
            return 42L;
        }
    }

    private final ChildDatabase db = new ChildDatabase();
    private final AiDelegatedSessionWriter writer = mock(AiDelegatedSessionWriter.class);
    private final SubagentTerminalNotificationService notices = mock(SubagentTerminalNotificationService.class);
    private final SessionMutationLease leases = new SessionMutationLease();
    private final LinkedBlockingQueue<Runnable> scheduled = new LinkedBlockingQueue<>();
    private final CompletableFuture<ChatRunEndedEvent> ended = new CompletableFuture<>();
    private final AiChatRuns runs = new AiChatRuns(db.store) {
        @Override void scheduleSubscription(Runnable task) { scheduled.add(task); }
    };
    private final OrchestratorEngine engine = mock(OrchestratorEngine.class);
    private final AiDelegatedSessionService service = new AiDelegatedSessionService(writer, runs, engine);
    private final AiToolContext parent = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
    private final AiToolContext child = new AiToolContext(7L, "ip", "child", parent.scope());

    @BeforeEach void setUp() {
        service.setExecutionServices(db.turns, notices, leases, db.jdbc);
        runs.setEventPublisher(event -> {
            if (event instanceof ChatRunEndedEvent terminal) ended.complete(terminal);
        });
        db.stageChild(writer, parent, child);
        when(writer.complete(eq(child), anyString(), anyString())).thenAnswer(call -> db.append(call.getArgument(1)));
    }

    @AfterEach void cleanUp() {
        service.shutdownWorkers();
        runs.shutdownFlushWorkers();
        db.jdbc.execute("SHUTDOWN");
    }

    private AiDelegatedSessionService.Result delegate(String prompt) {
        var receipt = service.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", prompt);
        assertThat(receipt.childSessionId()).isEqualTo("child");
        assertThat(receipt.status()).isEqualTo("RUNNING");
        assertThat(receipt.content()).isEmpty();
        return receipt;
    }

    private AiChatRuns.Snapshot awaitTerminal(String runId) throws Exception {
        var event = ended.get(5, TimeUnit.SECONDS);
        assertThat(event.runId()).isEqualTo(runId);
        assertThat(leases.isHeld("child")).isFalse();
        var snapshot = runs.snapshot(runId);
        assertThat(snapshot.finalized()).isTrue();
        assertThat(snapshot.status()).isEqualTo(event.status());
        return snapshot;
    }

    private void answer(String text) {
        doAnswer(call -> {
            var run = call.getArgument(2, OrchestrationRun.class);
            assertThat(run).isSameAs(OrchestrationRun.current());
            run.append(text);
            FluxSink<AgentEvent> events = call.getArgument(4);
            events.next(AgentEvent.content(text));
            events.next(AgentEvent.done(child.sessionId()));
            return null;
        }).when(engine).executeAsSubAgent(any(), eq("prompt"), any(), eq(child), any());
    }

    @Test void writesAssistantAndCorrelatesRecoverableEvents() throws Exception {
        answer("answer");

        var receipt = delegate("prompt");
        scheduled.remove().run();
        var result = awaitTerminal(receipt.runId());
        assertThat(result.status()).isEqualTo("COMPLETED");
        assertThat(result.content()).isEqualTo("answer");
        assertThat(result.assistantMessageId()).isEqualTo(42L);
        assertThat(result.events()).isNotEmpty();
        verify(writer).requireExecution(child);
        verify(writer).complete(child, "answer", "success");
    }

    @Test void stagesNonShellSegmentsEvenWhenThereIsNoAssistantText() throws Exception {
        when(writer.complete(eq(child), eq(""), eq("success"), anyList())).thenAnswer(call -> db.append(""));
        doAnswer(call -> {
            var run = call.getArgument(2, OrchestrationRun.class);
            run.recordToolCall("app", "notebook", "private");
            run.recordToolResult("app", "notebook", "private");
            call.<FluxSink<AgentEvent>>getArgument(4).next(AgentEvent.done(child.sessionId()));
            return null;
        }).when(engine).executeAsSubAgent(any(), eq("prompt"), any(), eq(child), any());
        var receipt = delegate("prompt");
        scheduled.remove().run();
        assertThat(awaitTerminal(receipt.runId()).assistantMessageId()).isEqualTo(42L);
        verify(writer).complete(eq(child), eq(""), eq("success"), argThat(parts -> parts.size() == 1
                && "app".equals(parts.get(0).getToolCallId())));
    }

    @Test void childKeepsFrozenDefinitionAndOwnLifetimeAfterParentFinishes() throws Exception {
        var owner = new OrchestrationRun();
        var worker = new AtomicReference<OrchestrationRun>();
        doAnswer(call -> {
            worker.set(OrchestrationRun.current());
            worker.get().append("answer");
            return null;
        }).when(engine).executeAsSubAgent(any(), eq("prompt"), any(), same(child), any());
        var definition = AiDelegatedSessionWriterTest.definition();
        var receipt = owner.call(() -> service.delegate(parent, definition, "task", "prompt"));
        owner.finishScheduling();
        assertThat(owner.quiescence()).isCompleted();
        assertThat(receipt.status()).isEqualTo("RUNNING");
        assertThat(receipt.runId()).isNotBlank();
        assertThat(receipt.childSessionId()).isEqualTo("child");
        verify(engine).initializeChildTools(eq(child), any(), eq(java.util.List.of()), eq(java.util.List.of()));
        verifyNoMoreInteractions(engine);
        definition.setSystemPrompt("edited after submission");
        scheduled.remove().run();
        assertThat(awaitTerminal(receipt.runId()).status()).isEqualTo("COMPLETED");
        assertThat(worker.get()).isNotSameAs(owner);
        assertThat(worker.get().isDelegated()).isTrue();
        assertThat(owner.isDelegated()).isFalse();
        assertThat(worker.get().runId()).isEqualTo(receipt.runId());
        assertThat(worker.get().sessionId()).isEqualTo(child.sessionId());
        db.assertDelegation(receipt.runId());
        assertThat(worker.get().delegatedInputId()).isEqualTo(41L);
        assertThat(owner.delegatedInputId()).isNull();
        assertThatThrownBy(() -> worker.get().bindDelegatedInput(42L)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> worker.get().bindSession("parent", null)).isInstanceOf(IllegalStateException.class);
        verify(writer, never()).history(any(), any());
        var frozen = ArgumentCaptor.forClass(AgentDefinition.class);
        verify(writer).create(same(parent), eq("child"), frozen.capture(), eq("task"), eq("prompt"));
        assertThat(frozen.getValue().getSystemPrompt()).isEqualTo("frozen prompt");
        verify(engine).executeAsSubAgent(same(frozen.getValue()), eq("prompt"), same(worker.get()), same(child), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "DELETE FROM ai_chat_input",
            "UPDATE ai_chat_input SET execution_user_id=8",
            "UPDATE ai_chat_input SET run_id='different'",
            "UPDATE ai_chat_input SET session_id='parent'",
            "UPDATE ai_chat_input SET source_ref='different'",
            "UPDATE ai_chat_input SET input_kind='CHAT'",
            "UPDATE ai_chat_input SET message_id=43",
            "UPDATE ai_chat_message SET content='changed' WHERE id=41",
            "INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,source_ref,delivery,message_id) "
                    + "SELECT session_id,run_id,execution_user_id,input_kind,source_ref,delivery,43 FROM ai_chat_input"
    })
    void changedOrAmbiguousCommittedInputPreventsDispatch(String mutation) throws Exception {
        var receipt = delegate("prompt");
        db.assertDelegation(receipt.runId());
        db.jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(43,'child','user','prompt')");
        assertThat(db.jdbc.update(mutation)).isOne();
        scheduled.remove().run();
        assertThat(awaitTerminal(receipt.runId()).status()).isEqualTo("FAILED");
        verify(engine).initializeChildTools(eq(child), any(), anyList(), anyList());
        verifyNoMoreInteractions(engine);
    }

    @Test void failureIsRecordedWithoutLeakingProviderError() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiDelegatedSessionService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            doAnswer(call -> {
                call.getArgument(2, OrchestrationRun.class).stage("model_resolve");
                throw new IllegalStateException("private provider diagnostic https://secret.invalid token=sk-123");
            }).when(engine).executeAsSubAgent(any(), anyString(), any(), eq(child), any());
            var receipt = delegate("secret prompt body");
            scheduled.remove().run();
            var result = awaitTerminal(receipt.runId());
            assertThat(result.status()).isEqualTo("FAILED");
            assertThat(result.events().toString()).doesNotContain("private provider diagnostic");
            assertThat(appender.list).anySatisfy(event -> {
                String msg = event.getFormattedMessage();
                assertThat(msg).contains("AI_DELEGATED_EXECUTION_FAILED")
                        .contains("runId=" + result.runId())
                        .contains("stage=model_resolve")
                        .contains("exception=java.lang.IllegalStateException");
                assertThat(msg).doesNotContain("private provider diagnostic")
                        .doesNotContain("secret.invalid")
                        .doesNotContain("sk-123")
                        .doesNotContain("secret prompt body");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test void executionQualificationFailureLogsRequireExecutionStageRedacted() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiDelegatedSessionService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            doThrow(new com.easyshell.server.common.exception.BusinessException(409, "sensitive scope detail"))
                    .when(writer).requireExecution(child);
            var receipt = delegate("prompt");
            scheduled.remove().run();
            var result = awaitTerminal(receipt.runId());
            assertThat(result.status()).isEqualTo("FAILED");
            assertThat(result.events().toString()).doesNotContain("sensitive scope detail");
            verify(engine).initializeChildTools(eq(child), any(), eq(java.util.List.of()), eq(java.util.List.of()));
            verifyNoMoreInteractions(engine);
            assertThat(appender.list).anySatisfy(event -> {
                String msg = event.getFormattedMessage();
                assertThat(msg).contains("AI_DELEGATED_EXECUTION_FAILED")
                        .contains("runId=" + result.runId())
                        .contains("stage=require_execution")
                        .contains("exception=com.easyshell.server.common.exception.BusinessException");
                assertThat(msg).doesNotContain("sensitive scope detail");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test void persistedChildCanBeReadByFreshRecoveryRegistryWithoutExecutingAgain() throws Exception {
        answer("persisted answer");
        var result = delegate("prompt");
        scheduled.remove().run();
        awaitTerminal(result.runId());
        var fresh = new AiChatRuns(db.store);
        try {
            var recovered = fresh.snapshot(result.runId());
            assertThat(recovered.sessionId()).isEqualTo("child");
            assertThat(recovered.status()).isEqualTo("COMPLETED");
            assertThat(recovered.finalized()).isTrue();
            assertThat(recovered.content()).isEqualTo("persisted answer");
            assertThat(recovered.assistantMessageId()).isEqualTo(42L);
            assertThat(db.turns.attempts(db.turns.current("child").id())).singleElement().satisfies(attempt -> {
                assertThat(attempt.runId()).isEqualTo(result.runId());
                assertThat(attempt.assistantMessageId()).isEqualTo(42L);
            });
            assertThat(recovered.events()).isNotEmpty();
            verify(writer).complete(child, "persisted answer", "success");
            verify(engine).executeAsSubAgent(any(), anyString(), any(), eq(child), any());
        } finally {
            fresh.shutdownFlushWorkers();
        }
    }

    @Test void parentCancellationCancelsChildLifetime() throws Exception {
        var entered = new CountDownLatch(1);
        doAnswer(call -> {
            OrchestrationRun current = OrchestrationRun.current();
            current.bind(() -> Flux.never().doOnSubscribe(ignored -> entered.countDown())).blockLast();
            return null;
        }).when(engine).executeAsSubAgent(any(), anyString(), any(), eq(child), any());
        var lifetime = new OrchestrationRun();
        var receipt = lifetime.call(() -> delegate("prompt"));
        scheduled.remove().run();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        } finally { lifetime.cancel(); lifetime.finishScheduling(); }
        assertThat(awaitTerminal(receipt.runId()).status()).isEqualTo("CANCELLED");
        verify(writer).complete(child, "", "cancelled");
    }

    @Test void stopBeforeSourceSubscriptionStillFinalizesChildAndDoesNotExecute() throws Exception {
        var queuedRuns = new AiChatRuns(db.store) {
            @Override public Snapshot startAdmitted(String sessionId, Flux<AgentEvent> source,
                    CompletableFuture<Void> finalized, Supplier<OrchestrationRun> lifetime,
                    Consumer<String> register, DeliverySettings settings, Consumer<String> registered) {
                return super.startAdmitted(sessionId, source, finalized, lifetime, register, settings, id -> {
                    registered.accept(id);
                    stop(id); // Deterministic: source scheduling has not happened yet.
                    assertThat(finalized).isCompleted();
                    assertThat(lifetime.get().quiescence()).isCompleted();
                });
            }
        };
        queuedRuns.setEventPublisher(event -> {
            if (event instanceof ChatRunEndedEvent terminal) ended.complete(terminal);
        });
        var queuedService = new AiDelegatedSessionService(writer, queuedRuns, engine);
        queuedService.setExecutionServices(db.turns, notices, leases, db.jdbc);

        try {
            var receipt = queuedService.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "prompt");
            assertThat(ended.get(5, TimeUnit.SECONDS))
                    .isEqualTo(new ChatRunEndedEvent("child", receipt.runId(), "CANCELLED", true, false));
            assertThat(queuedRuns.snapshot(receipt.runId()).status()).isEqualTo("CANCELLED");
            assertThat(queuedRuns.snapshot(receipt.runId()).assistantMessageId()).isEqualTo(42L);
            assertThat(leases.isHeld("child")).isFalse();
            verify(writer).complete(child, "", "cancelled");
            verify(engine).initializeChildTools(eq(child), any(), eq(java.util.List.of()), eq(java.util.List.of()));
            verifyNoMoreInteractions(engine);
        } finally {
            queuedService.shutdownWorkers();
            queuedRuns.shutdownFlushWorkers();
        }
    }

    @Test void rejectedAuditRollsBackTheMessageAndReportsFailure() throws Exception {
        answer("answer");
        doAnswer(call -> {
            long id = db.append(call.getArgument(1));
            AiChatRuns.auditDelegated(() -> { throw new IllegalStateException("audit unavailable"); });
            return id;
        }).when(writer).complete(child, "answer", "success");
        var receipt = delegate("prompt");
        scheduled.remove().run();
        var failed = awaitTerminal(receipt.runId());
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.assistantMessageId()).isNull();
        assertThat(db.store.find(receipt.runId()).orElseThrow().snapshot().status()).isEqualTo("FAILED");
        db.assertDelegation(receipt.runId());
        assertThat(db.jdbc.queryForList("SELECT id FROM ai_chat_message WHERE session_id='child'", Long.class))
                .containsExactly(41L);
        verify(writer).complete(child, "answer", "success");
        verify(notices).record("parent", "child", receipt.runId(), 7L, "ip", "expert", "task", "FAILED", "answer");
    }

    @Test void failedAdmissionRollsBackTheChildTranscriptAndInputWithoutExecuting() {
        var turns = spy(db.turns);
        doAnswer(call -> {
            call.callRealMethod();
            db.assertDelegation(call.getArgument(2));
            throw new IllegalStateException("recovery unavailable");
        }).when(turns).startDelegation(eq(child), eq("parent"), anyString(), any());
        service.setExecutionServices(turns, notices, leases, db.jdbc);
        assertThatThrownBy(() -> delegate("prompt"))
                .hasMessage("recovery unavailable");
        assertThat(db.store.latest("child")).isEmpty();
        assertThat(db.turns.current("child")).isNull();
        assertThat(leases.isHeld("child")).isFalse();
        assertThat(db.jdbc.queryForList("SELECT id FROM ai_chat_session", String.class)).containsExactly("parent");
        assertThat(db.jdbc.queryForList("SELECT * FROM ai_chat_message")).isEmpty();
        assertThat(db.jdbc.queryForList("SELECT * FROM ai_chat_input")).isEmpty();
        verify(writer, never()).complete(any(), anyString(), anyString());
        verifyNoInteractions(engine, notices);
    }
}
