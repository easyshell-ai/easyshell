package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiChatServiceCancellationTest {
    @Test
    void cancelledRunPersistsCommittedToolResultWithExactCallIdAndEmptyAssistantText() throws Exception {
        Map<Class<?>, Object> dependencies = new HashMap<>();
        Constructor<?> constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) args[i] = dependencies.computeIfAbsent(
                constructor.getParameterTypes()[i], type -> mock(type));
        AiChatService service = (AiChatService) constructor.newInstance(args);
        installWriter(service, dependencies);
        var application = mock(com.easyshell.server.workflow.service.WorkflowDraftApplicationService.class);
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(1L, "ip", "session",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Global());
        var callback = java.util.Arrays.stream(new com.easyshell.server.ai.tool.WorkflowDraftTool(application)
                .callbacks(context)).filter(cb -> cb.getToolDefinition().name().equals("createWorkflowDraft"))
                .findFirst().orElseThrow();
        String fullResult = """
                {"status":"SUCCEEDED","code":"WORKFLOW_DRAFT_CREATED",
                 "resourceRef":{"type":"workflow","id":"123","versionId":"456"},
                 "data":{"id":456,"draftId":456,"baseVersion":0,"definitionSha256":"%s"}}
                """.formatted("a".repeat(64));
        Method leased = AiChatService.class.getDeclaredMethod("withSessionActor", String.class,
                OrchestratorRequest.class, String.class, Supplier.class, CompletableFuture.class);
        leased.setAccessible(true);
        OrchestratorRequest request = new OrchestratorRequest();
        request.setUserId(1L);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        var workerCompletion = new java.util.concurrent.atomic.AtomicReference<CompletableFuture<Void>>();
        CompletableFuture<Void> finalized = new CompletableFuture<>();
        try {
            Supplier<Flux<String>> work = () -> Flux.create(sink -> {
                workerCompletion.set(request.getRun().submit(worker, () -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("callback release timeout");
                } catch (InterruptedException error) { throw new AssertionError(error); }
                var call = com.easyshell.server.ai.orchestrator.AgentEvent.toolCall(
                        "createWorkflowDraft", "{}", "assistant", "provider-call-123");
                var result = com.easyshell.server.ai.orchestrator.AgentEvent.toolResult(
                        callback, fullResult, "provider-call-123", "assistant");
                assertThat(result.getCallId()).isEqualTo(call.getCallId());
                assertThat(request.getRun().recordTrustedToolResult(result.getWorkflowDraftResult())).isTrue();
                }));
                request.getRun().finishScheduling();
            });
            var stream = (Flux<?>) leased.invoke(service, "session", request, "actor", work, finalized);
            var subscription = stream.subscribe();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            assertThat(request.getRun().isCancelled()).isTrue();
            release.countDown();
            workerCompletion.get().get(5, TimeUnit.SECONDS);
            finalized.get(5, TimeUnit.SECONDS);
            var captor = org.mockito.ArgumentCaptor.forClass(AiChatMessage.class);
            verify((AiChatMessageRepository) dependencies.get(AiChatMessageRepository.class)).save(captor.capture());
            AiChatMessage stored = captor.getValue();
            assertThat(stored.getContent()).isEmpty();
            assertThat(stored.getServerToolResultsJson()).contains("provider-call-123", "WORKFLOW_DRAFT_CREATED");
            var history = (com.easyshell.server.ai.model.vo.AiChatMessageVO)
                    org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "toMessageVO", stored, 1L);
            assertThat(history.getToolResults()).hasSize(1);
            assertThat(leases(service)).isEmpty();
        } finally { release.countDown(); worker.shutdownNow(); }
    }

    @Test
    void finalizerFailureLogsDoNotLeakExceptionMessagesOrCauses() throws Exception {
        Map<Class<?>, Object> dependencies = new HashMap<>();
        Constructor<?> constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) args[i] = dependencies.computeIfAbsent(
                constructor.getParameterTypes()[i], type -> mock(type));
        AiChatService service = (AiChatService) constructor.newInstance(args);
        installWriter(service, dependencies);
        String canary = "SYNTHETIC_SECRET_SQL_CANARY_7d92";
        var failure = new IllegalStateException(canary, new RuntimeException("cause-" + canary));
        doThrow(failure).when((AiChatMessageRepository) dependencies.get(AiChatMessageRepository.class))
                .save(any(AiChatMessage.class));
        doThrow(failure).when((AuditLogService) dependencies.get(AuditLogService.class))
                .logSync(any(), any(), any(), any(), any(), any(), any(), any());
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiChatService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            Method leased = AiChatService.class.getDeclaredMethod("withSessionActor", String.class,
                    OrchestratorRequest.class, String.class, Supplier.class);
            leased.setAccessible(true);
            OrchestratorRequest request = new OrchestratorRequest();
            Supplier<Flux<String>> work = () -> {
                request.getRun().append("partial");
                return Flux.empty();
            };
            ((Flux<?>) leased.invoke(service, "safe-session", request, "actor", work)).blockLast();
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
            assertThat(leases(service)).isEmpty();
        } finally { logger.detachAppender(appender); appender.stop(); }
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void actualChatStreamFinalizesErrorOrCancellationBeforeReleasingLease(boolean cancel) throws Exception {
        Map<Class<?>, Object> dependencies = new HashMap<>();
        Constructor<?> constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) args[i] = dependencies.computeIfAbsent(
                constructor.getParameterTypes()[i], type -> mock(type));
        AiChatService service = (AiChatService) constructor.newInstance(args);
        installWriter(service, dependencies);
        var users = mock(com.easyshell.server.security.LiteUserAccess.class);
        var user = new com.easyshell.server.model.entity.User();
        user.setUsername("actor");
        when(users.requireActive(1L)).thenReturn(user);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "liteUsers", users);
        var session = new com.easyshell.server.ai.model.entity.AiChatSession();
        session.setId("session");
        when(((AiChatSessionRepository) dependencies.get(AiChatSessionRepository.class)).findById("session"))
                .thenReturn(Optional.of(session));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "sessionAccess",
                new com.easyshell.server.ai.security.AiSessionAccess(
                        (AiChatSessionRepository) dependencies.get(AiChatSessionRepository.class), users));
        when(((com.easyshell.server.ai.security.SensitiveDataFilter) dependencies.get(com.easyshell.server.ai.security.SensitiveDataFilter.class))
                .filter("hello")).thenReturn("hello");
        var engine = (com.easyshell.server.ai.orchestrator.OrchestratorEngine) dependencies.get(com.easyshell.server.ai.orchestrator.OrchestratorEngine.class);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CompletableFuture<Void> audited = new CompletableFuture<>();
        when(engine.process(any(), any())).thenAnswer(invocation -> {
            var run = invocation.getArgument(1, com.easyshell.server.ai.orchestrator.OrchestrationRun.class);
            if (cancel) return Flux.create(sink -> {
                sink.onCancel(run::cancel);
                run.start(worker, () -> {
                    run.append("partial");
                    sink.next(com.easyshell.server.ai.orchestrator.AgentEvent.content("partial"));
                    entered.countDown();
                    try { release.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException error) { throw new AssertionError(error); }
                });
            });
            return Flux.error(new IllegalStateException("provider failed"));
        });
        var audit = (AuditLogService) dependencies.get(AuditLogService.class);
        doAnswer(invocation -> {
            assertLeaseHeld(service);
            assertThat(invocation.getArgument(7, String.class)).isEqualTo(cancel ? "cancelled" : "failed");
            audited.complete(null);
            return null;
        }).when(audit).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        var request = new com.easyshell.server.ai.model.dto.AiChatRequest();
        request.setSessionId("session");
        request.setMessage("hello");
        try {
            var stream = service.chatStream(request, 1L, "ip");
            if (cancel) {
                var subscription = stream.subscribe();
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                subscription.dispose();
                // A disconnected observer leaves the server-owned execution running.
                var runs = (AiChatRuns) org.springframework.test.util.ReflectionTestUtils.getField(service, "chatRuns");
                assertThat(runs.latest("session").status()).isEqualTo("RUNNING");
                service.stopRun(runs.latest("session").runId(), 1L);
                assertLeaseHeld(service);
                release.countDown();
                worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
                verify((AiChatMessageRepository) dependencies.get(AiChatMessageRepository.class))
                        .save(argThat(message -> "assistant".equals(message.getRole()) && "partial".equals(message.getContent())));
            } else {
                assertThat(stream.collectList().block()).hasSize(1);
            }
            audited.get(5, TimeUnit.SECONDS);
            verify(audit).logSync(eq(1L), eq("actor"), eq("AI_CHAT"), any(), eq("session"), any(), eq("ip"), eq(cancel ? "cancelled" : "failed"));
            verifyNoMoreInteractions(audit);
            assertThat(leases(service)).isEmpty();
        } finally { release.countDown(); worker.shutdownNow(); }
    }
    @Test
    void leaseSurvivesDisconnectWorkerExitAndPersistenceAndAuditFailure() throws Exception {
        Map<Class<?>, Object> dependencies = new HashMap<>();
        Constructor<?> constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) args[i] = dependencies.computeIfAbsent(
                constructor.getParameterTypes()[i], type -> mock(type));
        AiChatService service = (AiChatService) constructor.newInstance(args);
        installWriter(service, dependencies);
        Method leased = AiChatService.class.getDeclaredMethod("withSessionActor", String.class,
                OrchestratorRequest.class, String.class, Supplier.class);
        leased.setAccessible(true);
        AiChatMessageRepository messages = (AiChatMessageRepository) dependencies.get(AiChatMessageRepository.class);
        when(((AiChatSessionRepository) dependencies.get(AiChatSessionRepository.class)).findById(anyString()))
                .thenReturn(Optional.empty());
        CountDownLatch workerEntered = new CountDownLatch(1), workerRelease = new CountDownLatch(1);
        CountDownLatch persistEntered = new CountDownLatch(1), persistRelease = new CountDownLatch(1);
        doAnswer(invocation -> {
            persistEntered.countDown();
            if (!persistRelease.await(5, TimeUnit.SECONDS)) throw new AssertionError("persistence release timeout");
            return invocation.getArgument(0);
        }).when(messages).save(any(AiChatMessage.class));
        doThrow(new IllegalStateException("audit unavailable")).when((AuditLogService) dependencies.get(AuditLogService.class))
                .logSync(any(), any(), any(), any(), any(), any(), any(), any());
        OrchestratorRequest request = new OrchestratorRequest();
        request.setUserId(1L);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CompletableFuture<Void> workerExited = new CompletableFuture<>();
        try {
            Supplier<Flux<String>> work = () -> Flux.create(sink -> request.getRun().start(worker, () -> {
                request.getRun().append("partial");
                workerEntered.countDown();
                try { workerRelease.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException error) { throw new AssertionError(error); }
            }));
            @SuppressWarnings("unchecked") Flux<String> stream = (Flux<String>) leased.invoke(service, "session", request, "actor", work);
            var subscription = stream.subscribe();
            assertThat(workerEntered.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            assertLeaseHeld(service);
            workerRelease.countDown();
            assertThat(persistEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertLeaseHeld(service);
            persistRelease.countDown();
            worker.submit(() -> workerExited.complete(null));
            workerExited.get(5, TimeUnit.SECONDS);
            assertThat(leases(service)).isEmpty();
            verify(messages, times(1)).save(argThat(message -> "partial".equals(message.getContent())));
        } finally { workerRelease.countDown(); persistRelease.countDown(); worker.shutdownNow(); }
    }

    private static void assertLeaseHeld(AiChatService service) { assertThat(leases(service)).containsKey("session"); }
    private static void installWriter(AiChatService service, Map<Class<?>, Object> dependencies) {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "chatRuns", new AiChatRuns());
        var messageIds = new java.util.concurrent.atomic.AtomicLong();
        when(((AiChatMessageRepository) dependencies.get(AiChatMessageRepository.class)).save(any(AiChatMessage.class)))
                .thenAnswer(call -> {
                    AiChatMessage message = call.getArgument(0);
                    message.setId(messageIds.incrementAndGet());
                    return message;
                });
        var sessions = (AiChatSessionRepository) dependencies.get(AiChatSessionRepository.class);
        var session = new com.easyshell.server.ai.model.entity.AiChatSession();
        when(sessions.findByIdForUpdate(anyString())).thenReturn(Optional.of(session));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "legacyWriter",
                new com.easyshell.server.ai.security.AiLegacySessionWriter(sessions,
                        (AiChatMessageRepository) dependencies.get(AiChatMessageRepository.class)));
        // Keep user admission and its mode snapshot real in these manually constructed fixtures.
        var messages = (AiChatMessageRepository) dependencies.get(AiChatMessageRepository.class);
        when(messages.saveAndFlush(any(AiChatMessage.class))).thenAnswer(call -> {
            AiChatMessage message = call.getArgument(0);
            if (message.getId() == null) message.setId(messageIds.incrementAndGet());
            return message;
        });
        org.springframework.test.util.ReflectionTestUtils.setField(service, "executionModeWriter",
                new com.easyshell.server.ai.context.ChatExecutionModeWriter(
                        (com.easyshell.server.ai.security.AiLegacySessionWriter)
                                org.springframework.test.util.ReflectionTestUtils.getField(service, "legacyWriter"), messages));
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> leases(AiChatService service) {
        return (Map<String, Object>) org.springframework.test.util.ReflectionTestUtils.getField(service, "activeSessionActors");
    }
}
