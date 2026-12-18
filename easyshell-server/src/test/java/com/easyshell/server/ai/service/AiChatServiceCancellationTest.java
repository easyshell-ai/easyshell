package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.tool.WorkflowDraftTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiChatServiceCancellationTest {
    @Test
    void cancelledRunPersistsCommittedToolResultWithExactCallIdAndEmptyAssistantText() throws Exception {
        var f = new RegisteredChatFixture("session");
        var application = mock(WorkflowDraftApplicationService.class);
        var context = new AiToolContext(1L, "ip", "session", new AiToolContext.Global());
        var callback = java.util.Arrays.stream(new WorkflowDraftTool(application).callbacks(context))
                .filter(cb -> cb.getToolDefinition().name().equals("createWorkflowDraft"))
                .findFirst().orElseThrow();
        String fullResult = """
                {"status":"SUCCEEDED","code":"WORKFLOW_DRAFT_CREATED",
                 "resourceRef":{"type":"workflow","id":"123","versionId":"456"},
                 "data":{"id":456,"draftId":456,"baseVersion":0,"definitionSha256":"%s"}}
                """.formatted("a".repeat(64));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        var execution = new AtomicReference<OrchestrationRun>();
        var workerCompletion = new CompletableFuture<CompletableFuture<Void>>();
        when(f.engine.process(any(), any())).thenAnswer(invocation -> {
            var run = invocation.getArgument(1, OrchestrationRun.class);
            execution.set(run);
            return Flux.<AgentEvent>create(sink -> {
                workerCompletion.complete(run.submit(worker, () -> {
                    entered.countDown();
                    awaitRelease(release);
                    var call = AgentEvent.toolCall("createWorkflowDraft", "{}", "assistant", "provider-call-123");
                    var result = AgentEvent.toolResult(callback, fullResult, "provider-call-123", "assistant");
                    assertThat(result.getCallId()).isEqualTo(call.getCallId());
                    assertThat(run.recordTrustedToolResult(result.getWorkflowDraftResult())).isTrue();
                }));
                run.finishScheduling();
            });
        });
        try {
            String id = f.service.startRun(f.input("hello"), 1L, "ip").runId();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(execution.get().runId()).isEqualTo(id);
            f.service.stopRun(id, 1L);
            assertThat(execution.get().isCancelled()).isTrue();
            assertThat(f.leases.isHeld("session")).isTrue();
            release.countDown();
            workerCompletion.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS);
            var terminal = f.await(id);
            assertThat(terminal.status()).isEqualTo("CANCELLED");
            var captor = ArgumentCaptor.forClass(AiChatMessage.class);
            verify(f.messages).save(captor.capture());
            var stored = captor.getValue();
            assertThat(terminal.assistantMessageId()).isEqualTo(stored.getId()).isNotNull();
            assertThat(stored.getContent()).isEmpty();
            assertThat(stored.getServerToolResultsJson()).contains("provider-call-123", "WORKFLOW_DRAFT_CREATED");
            var history = f.service.getSessionMessages("session", 1L);
            assertThat(history).hasSize(2);
            assertThat(history.get(1).getToolResults()).singleElement()
                    .satisfies(result -> assertThat(result.getCallId()).isEqualTo("provider-call-123"));
            assertThat(f.leases.isHeld("session")).isFalse();
        } finally { release.countDown(); worker.shutdownNow(); }
    }

    @Test
    void finalizerFailureLogsDoNotLeakExceptionMessagesOrCauses() throws Exception {
        var f = new RegisteredChatFixture("safe-session");
        String canary = "SYNTHETIC_SECRET_SQL_CANARY_7d92";
        var failure = new IllegalStateException(canary, new RuntimeException("cause-" + canary));
        doThrow(failure).when(f.messages).save(any(AiChatMessage.class));
        doThrow(failure).when(f.audit).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        when(f.engine.process(any(), any())).thenAnswer(call -> {
            call.getArgument(1, OrchestrationRun.class).append("partial");
            return Flux.empty();
        });
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiChatService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThatThrownBy(() -> f.service.chat(f.input("hello"), 1L, "ip"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(502));
            assertThat(f.runs.latest("safe-session").status()).isEqualTo("FAILED");
            assertThat(appender.list).hasSize(2);
            assertThat(appender.list).extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .containsExactly(
                            "AI_RESPONSE_PERSIST_FAILED session=safe-session exceptionClass=java.lang.IllegalStateException",
                            "AI_RESPONSE_AUDIT_FAILED session=safe-session exceptionClass=java.lang.IllegalStateException");
            for (var event : appender.list) {
                assertThat(event.getFormattedMessage()).doesNotContain(canary);
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(java.util.Arrays.toString(event.getArgumentArray())).doesNotContain(canary);
            }
            assertThat(f.leases.isHeld("safe-session")).isFalse();
        } finally { logger.detachAppender(appender); appender.stop(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualChatStreamFinalizesErrorOrCancellationBeforeReleasingLease(boolean cancel) throws Exception {
        var f = new RegisteredChatFixture("session");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CompletableFuture<Void> audited = new CompletableFuture<>();
        when(f.engine.process(any(), any())).thenAnswer(invocation -> {
            var run = invocation.getArgument(1, OrchestrationRun.class);
            if (!cancel) return Flux.error(new IllegalStateException("provider failed"));
            return run.events(worker, sink -> {
                run.append("partial");
                sink.next(AgentEvent.content("partial"));
                entered.countDown();
                awaitRelease(release);
            });
        });
        doAnswer(invocation -> {
            assertThat(f.leases.isHeld("session")).isTrue();
            assertThat(invocation.getArgument(7, String.class)).isEqualTo(cancel ? "cancelled" : "failed");
            audited.complete(null);
            return null;
        }).when(f.audit).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        try {
            var stream = f.service.chatStream(f.input("hello"), 1L, "ip");
            if (cancel) {
                var subscription = stream.subscribe();
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                subscription.dispose();
                var running = f.runs.latest("session");
                assertThat(running.status()).isEqualTo("RUNNING");
                f.service.stopRun(running.runId(), 1L);
                assertThat(f.leases.isHeld("session")).isTrue();
                release.countDown();
                assertThat(f.await(running.runId()).status()).isEqualTo("CANCELLED");
                verify(f.messages).save(argThat(m -> "assistant".equals(m.getRole()) && "partial".equals(m.getContent())));
            } else {
                assertThat(stream.collectList().block(Duration.ofSeconds(5))).hasSize(1);
                assertThat(f.runs.latest("session").status()).isEqualTo("FAILED");
            }
            audited.get(5, TimeUnit.SECONDS);
            verify(f.audit).logSync(eq(1L), eq("actor"), eq("AI_CHAT"), any(), eq("session"), any(), eq("ip"),
                    eq(cancel ? "cancelled" : "failed"));
            verifyNoMoreInteractions(f.audit);
            assertThat(f.leases.isHeld("session")).isFalse();
        } finally { release.countDown(); worker.shutdownNow(); }
    }

    @Test
    void leaseSurvivesDisconnectWorkerExitAndPersistenceAndAuditFailure() throws Exception {
        var f = new RegisteredChatFixture("session");
        CountDownLatch workerEntered = new CountDownLatch(1), workerRelease = new CountDownLatch(1);
        CountDownLatch persistEntered = new CountDownLatch(1), persistRelease = new CountDownLatch(1);
        doAnswer(invocation -> {
            persistEntered.countDown();
            if (!persistRelease.await(5, TimeUnit.SECONDS)) throw new AssertionError("persistence release timeout");
            var message = invocation.getArgument(0, AiChatMessage.class);
            message.setId(42L);
            return message;
        }).when(f.messages).save(any(AiChatMessage.class));
        doThrow(new IllegalStateException("audit unavailable")).when(f.audit)
                .logSync(any(), any(), any(), any(), any(), any(), any(), any());
        ExecutorService worker = Executors.newSingleThreadExecutor();
        when(f.engine.process(any(), any())).thenAnswer(call ->
                call.getArgument(1, OrchestrationRun.class).events(worker, sink -> {
                    call.getArgument(1, OrchestrationRun.class).append("partial");
                    workerEntered.countDown();
                    awaitRelease(workerRelease);
                }));
        try {
            var subscription = f.service.chatStream(f.input("hello"), 1L, "ip").subscribe();
            assertThat(workerEntered.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            assertThat(f.leases.isHeld("session")).isTrue();
            String id = f.runs.latest("session").runId();
            workerRelease.countDown();
            assertThat(persistEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(f.leases.isHeld("session")).isTrue();
            assertThat(f.runs.snapshot(id).finalized()).isFalse();
            persistRelease.countDown();
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            var terminal = f.await(id);
            assertThat(terminal.status()).isEqualTo("FAILED");
            assertThat(terminal.assistantMessageId()).isEqualTo(42L);
            assertThat(f.leases.isHeld("session")).isFalse();
            verify(f.messages).save(argThat(message -> "partial".equals(message.getContent())));
            verify(f.audit).logSync(any(), any(), any(), any(), any(), any(), any(), eq("success"));
        } finally { workerRelease.countDown(); persistRelease.countDown(); worker.shutdownNow(); }
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("worker release timeout");
        } catch (InterruptedException failure) {
            throw new AssertionError(failure);
        }
    }
}
