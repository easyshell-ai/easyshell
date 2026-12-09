package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiDelegatedSessionServiceTest {
    private final AiDelegatedSessionWriter writer = mock(AiDelegatedSessionWriter.class);
    private final AiChatRuns runs = new AiChatRuns();
    private final OrchestratorEngine engine = mock(OrchestratorEngine.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final AiDelegatedSessionService service = new AiDelegatedSessionService(writer, runs, engine, models);
    private final AiToolContext parent = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
    private final AiToolContext child = new AiToolContext(7L, "ip", "child", parent.scope());

    @Test void syncWritesAssistantAndCorrelatesRecoverableEvents() {
        when(writer.create(eq(parent), any(), eq("task"), eq("prompt"))).thenReturn(child);
        when(writer.complete(child, "answer", "success")).thenReturn(42L);
        when(engine.executeAsSubAgent(any(), eq("prompt"), eq(models), eq(child), any())).thenAnswer(call -> {
            Consumer<AgentEvent> events = call.getArgument(4);
            events.accept(AgentEvent.content("answer"));
            return "answer";
        });

        var result = service.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "prompt", false);

        assertThat(result.childSessionId()).isEqualTo("child");
        assertThat(result.status()).isEqualTo("COMPLETED");
        assertThat(result.content()).isEqualTo("answer");
        assertThat(runs.snapshot(result.runId()).assistantMessageId()).isEqualTo(42L);
        assertThat(runs.snapshot(result.runId()).events()).isNotEmpty();
        verify(writer).requireExecution(child);
        verify(writer).complete(child, "answer", "success");
    }

    @Test void asyncFreezesDefinitionBeforeWorkerStarts() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        var requiresParent = new AtomicReference<Boolean>();
        when(writer.create(eq(parent), any(), anyString(), anyString())).thenReturn(child);
        when(writer.complete(eq(child), anyString(), anyString())).thenAnswer(call -> { completed.countDown(); return 42L; });
        when(engine.executeAsSubAgent(any(), anyString(), eq(models), eq(child), any(), eq(true))).thenAnswer(call -> {
            requiresParent.set(OrchestrationRun.current().requiresParentLink());
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            AgentDefinition frozen = call.getArgument(0);
            assertThat(frozen.getSystemPrompt()).isEqualTo("frozen prompt");
            return "answer";
        });
        var definition = AiDelegatedSessionWriterTest.definition();
        var result = service.delegate(parent, definition, "task", "prompt", true);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(requiresParent).hasValue(false);
            definition.setSystemPrompt("edited after submission");
            assertThat(result.childSessionId()).isEqualTo("child");
            assertThat(result.runId()).isNotBlank();
        } finally { release.countDown(); }
        assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void synchronousSuspensionRequiresParentLinkOnlyWhenTheCallerOptsIn(boolean parentLinkRequired) {
        var requiresParent = new AtomicReference<Boolean>();
        when(writer.create(eq(parent), any(), eq("task"), eq("prompt"))).thenReturn(child);
        when(writer.complete(child, "", "success")).thenReturn(42L);
        when(engine.executeAsSubAgent(any(), eq("prompt"), eq(models), eq(child), any(), eq(true))).thenAnswer(call -> {
            var run = OrchestrationRun.current();
            requiresParent.set(run.requiresParentLink());
            run.markWaitingInput();
            return "";
        });
        var definition = AiDelegatedSessionWriterTest.definition();
        if (parentLinkRequired) service.delegate(parent, definition, "task", "prompt", false, true, true);
        else service.delegate(parent, definition, "task", "prompt", false, true);

        assertThat(requiresParent).hasValue(parentLinkRequired);
    }

    @Test void failureIsRecordedWithoutLeakingProviderError() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiDelegatedSessionService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            when(writer.create(eq(parent), any(), anyString(), anyString())).thenReturn(child);
            when(writer.complete(eq(child), anyString(), anyString())).thenReturn(42L);
            when(engine.executeAsSubAgent(any(), anyString(), eq(models), eq(child), any()))
                    .thenAnswer(call -> {
                        OrchestrationRun current = OrchestrationRun.current();
                        if (current != null) current.stage("model_resolve");
                        throw new IllegalStateException("private provider diagnostic https://secret.invalid token=sk-123");
                    });
            var result = service.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "secret prompt body", false);
            assertThat(result.status()).isEqualTo("FAILED");
            assertThat(runs.snapshot(result.runId()).events().toString()).doesNotContain("private provider diagnostic");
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

    @Test void executionQualificationFailureLogsRequireExecutionStageRedacted() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiDelegatedSessionService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            when(writer.create(eq(parent), any(), anyString(), anyString())).thenReturn(child);
            when(writer.complete(eq(child), anyString(), anyString())).thenReturn(42L);
            doThrow(new com.easyshell.server.common.exception.BusinessException(409, "sensitive scope detail"))
                    .when(writer).requireExecution(child);
            var result = service.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "prompt", false);
            assertThat(result.status()).isEqualTo("FAILED");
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

    @Test void persistedChildCanBeReadByFreshRecoveryRegistryWithoutExecutingAgain() {
        var store = mock(com.easyshell.server.ai.service.stream.ChatRunStore.class);
        var persisted = new java.util.concurrent.atomic.AtomicReference<com.easyshell.server.ai.service.stream.ChatRunRecord>();
        doAnswer(call -> { persisted.set(call.getArgument(0)); return null; }).when(store).save(any());
        when(store.find(anyString())).thenAnswer(call -> java.util.Optional.ofNullable(persisted.get()));
        var durableRuns = new AiChatRuns(store);
        var durableService = new AiDelegatedSessionService(writer, durableRuns, engine, models);
        when(writer.create(eq(parent), any(), anyString(), anyString())).thenReturn(child);
        when(writer.complete(eq(child), anyString(), anyString())).thenReturn(42L);
        when(engine.executeAsSubAgent(any(), anyString(), eq(models), eq(child), any())).thenAnswer(call -> {
            Consumer<AgentEvent> events = call.getArgument(4);
            events.accept(AgentEvent.content("persisted answer"));
            return "persisted answer";
        });
        var result = durableService.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "prompt", false);
        var fresh = new AiChatRuns(store);
        var recovered = fresh.snapshot(result.runId());
        assertThat(recovered.sessionId()).isEqualTo("child");
        assertThat(recovered.content()).isEqualTo("persisted answer");
        assertThat(recovered.assistantMessageId()).isEqualTo(42L);
        assertThat(recovered.events()).isNotEmpty();
        verify(engine, times(1)).executeAsSubAgent(any(), anyString(), eq(models), eq(child), any());
    }

    @Test void parentCancellationCancelsChildLifetime() throws Exception {
        var entered = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        when(writer.create(eq(parent), any(), anyString(), anyString())).thenReturn(child);
        when(writer.complete(eq(child), anyString(), anyString())).thenAnswer(call -> { exited.countDown(); return 42L; });
        when(engine.executeAsSubAgent(any(), anyString(), eq(models), eq(child), any(), eq(true))).thenAnswer(call -> {
            OrchestrationRun current = OrchestrationRun.current();
            entered.countDown();
            current.bind(() -> reactor.core.publisher.Flux.never()).blockLast();
            return "";
        });
        var lifetime = new OrchestrationRun();
        var result = lifetime.call(() -> service.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "prompt", true));
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        } finally { lifetime.cancel(); lifetime.finishScheduling(); }
        assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(result.childSessionId()).isEqualTo("child");
    }

    @Test void stopBeforeSourceSubscriptionStillFinalizesChildAndDoesNotExecute() {
        var queuedRuns = new AiChatRuns() {
            @Override public Snapshot start(String sessionId, reactor.core.publisher.Flux<AgentEvent> source,
                    java.util.concurrent.CompletableFuture<Void> finalized,
                    java.util.function.Supplier<OrchestrationRun> lifetime, Consumer<String> registered) {
                return super.start(sessionId, source, finalized, lifetime, id -> {
                    registered.accept(id);
                    stop(id); // Deterministic: source scheduling has not happened yet.
                    assertThat(finalized).isCompleted();
                    assertThat(lifetime.get().quiescence()).isCompleted();
                });
            }
        };
        when(writer.create(eq(parent), any(), anyString(), anyString())).thenReturn(child);
        when(writer.complete(child, "", "cancelled")).thenReturn(42L);
        var queuedService = new AiDelegatedSessionService(writer, queuedRuns, engine, models);

        var result = queuedService.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "prompt", false);

        assertThat(result.status()).isEqualTo("CANCELLED");
        assertThat(queuedRuns.snapshot(result.runId()).status()).isEqualTo("CANCELLED");
        assertThat(queuedRuns.snapshot(result.runId()).assistantMessageId()).isEqualTo(42L);
        verify(writer).complete(child, "", "cancelled");
        verifyNoInteractions(engine);
    }

    @Test void terminalWriteOrAuditFailureMakesRunFailed() {
        when(writer.create(eq(parent), any(), anyString(), anyString())).thenReturn(child);
        when(engine.executeAsSubAgent(any(), anyString(), eq(models), eq(child), any())).thenReturn("answer");
        when(writer.complete(child, "answer", "success")).thenThrow(new IllegalStateException("audit unavailable"));
        assertThatThrownBy(() -> service.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "prompt", false))
                .hasCauseInstanceOf(IllegalStateException.class);
        // Failure is signalled through finalized, rather than returning successful delegation.
        verify(writer).complete(child, "answer", "success");
    }

    @Test void recoveryAdmissionFailureLeavesFailedChildTranscriptWithoutExecuting() {
        var rejectingRuns = new AiChatRuns() {
            @Override public Snapshot start(String sessionId, reactor.core.publisher.Flux<AgentEvent> source,
                    java.util.concurrent.CompletableFuture<Void> finalized,
                    java.util.function.Supplier<OrchestrationRun> lifetime, Consumer<String> registered) {
                throw new IllegalStateException("recovery unavailable");
            }
        };
        when(writer.create(eq(parent), any(), anyString(), anyString())).thenReturn(child);
        var rejectedService = new AiDelegatedSessionService(writer, rejectingRuns, engine, models);
        assertThatThrownBy(() -> rejectedService.delegate(parent, AiDelegatedSessionWriterTest.definition(), "task", "prompt", true))
                .hasMessage("recovery unavailable");
        verify(writer).complete(child, "", "failed");
        verifyNoInteractions(engine);
    }
}
