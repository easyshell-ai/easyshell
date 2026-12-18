package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiChatServiceRecoveryProjectionTest {
    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private final AiChatService service;
    private final AiChatRuns runs = new AiChatRuns();
    private final AiChatMessageRepository messages;
    private final AtomicReference<AiChatMessage> committed = new AtomicReference<>();

    AiChatServiceRecoveryProjectionTest() throws Exception {
        var constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = Arrays.stream(constructor.getParameterTypes())
                .map(type -> dependencies.computeIfAbsent(type, key -> mock(key))).toArray();
        service = (AiChatService) constructor.newInstance(args);
        when(dependency(ChatBusinessProjection.class).read(anyString())).thenReturn(ChatBusinessProjection.View.NONE);
        var input = new AiChatMessage();
        input.setId(41L);
        input.setSessionId("session");
        input.setRole("user");
        input.setContent("hello");
        when(dependency(com.easyshell.server.ai.context.ChatExecutionModeWriter.class)
                .saveUserMessage(eq("session"), eq("hello"), eq(List.of()), eq(1L), any(), any())).thenReturn(input);
        messages = dependency(AiChatMessageRepository.class);
        var sessions = dependency(AiChatSessionRepository.class);
        var session = new AiChatSession(); session.setId("session");
        when(sessions.findById("session")).thenReturn(Optional.of(session));
        when(sessions.findByIdForUpdate("session")).thenReturn(Optional.of(session));
        var users = mock(LiteUserAccess.class);
        var user = new com.easyshell.server.model.entity.User(); user.setUsername("actor");
        when(users.requireActive(1L)).thenReturn(user);
        ReflectionTestUtils.setField(service, "liteUsers", users);
        ReflectionTestUtils.setField(service, "sessionAccess", new AiSessionAccess(sessions, users));
        ReflectionTestUtils.setField(service, "legacyWriter", new AiLegacySessionWriter(sessions, messages));
        ReflectionTestUtils.setField(service, "chatRuns", runs);
        when(dependency(SensitiveDataFilter.class).filter(anyString())).thenAnswer(call -> call.getArgument(0));
        when(messages.save(any())).thenAnswer(call -> {
            AiChatMessage message = call.getArgument(0);
            if ("assistant".equals(message.getRole())) { message.setId(42L); committed.set(message); }
            return message;
        });
        when(messages.findBySessionIdOrderByCreatedAtAsc("session")).thenAnswer(call ->
                committed.get() == null ? List.of() : List.of(committed.get()));
        when(dependency(AiMessageContextService.class)
                .page(anyString(), eq(1L), isNull(), anyInt(), isNull(), any())).thenAnswer(call -> {
                    var saved = committed.get();
                    if (saved == null) return new AiMessageContextService.Page(List.of(), 0, false, null, false, null, null);
                    var view = new com.easyshell.server.ai.context.AiMessageContextService.ContextMessage("session");
                    view.setId(saved.getId()); view.setSessionId("session"); view.setRole(saved.getRole());
                    view.setContent(saved.getContent()); view.setServerToolResultsJson(saved.getServerToolResultsJson());
                    return new AiMessageContextService.Page(List.of(view), 0, false, null, false,
                            saved.getId().equals(call.getArgument(5)) ? AiMessageContextService.AssistantState.ACTIVE : null, null);
                });
    }

    private <T> T dependency(Class<T> type) { return type.cast(dependencies.get(type)); }

    @Test void slowRecoveryDoesNotBlockAnotherSessionWithTheSameHash() throws Exception {
        String slow = "chat_Aa";
        String other = "chat_BB";
        assertThat(slow.hashCode()).isEqualTo(other.hashCode());
        var sessions = dependency(AiChatSessionRepository.class);
        for (var id : List.of(slow, other)) {
            var session = new AiChatSession();
            session.setId(id);
            when(sessions.findById(id)).thenReturn(Optional.of(session));
        }
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var contexts = dependency(com.easyshell.server.ai.context.AiMessageContextService.class);
        when(contexts.page(slow, 1L, null, 100, null, null)).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("history release timeout");
            return new AiMessageContextService.Page(List.of(), 0, false, null, false, null, null);
        });
        var readers = Executors.newFixedThreadPool(2);
        try {
            var blocked = readers.submit(() -> service.recoverySnapshot(slow, 1L));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var independent = readers.submit(() -> service.recoverySnapshot(other, 1L));
            assertThat(independent.get(2, TimeUnit.SECONDS).sessionId()).isEqualTo(other);
            assertThat(blocked.isDone()).isFalse();
            release.countDown();
            assertThat(blocked.get(2, TimeUnit.SECONDS).sessionId()).isEqualTo(slow);
        } finally {
            release.countDown();
            readers.shutdownNow();
        }
    }

    @Test void unSubscribedLegacyFluxDoesNotReserveSessionOrPrepareAnything() {
        clearInvocations(dependency(com.easyshell.server.ai.context.SessionMutationLease.class));
        var flux = service.chatStream(request(), 1L, "ip");
        assertThat(flux).isNotNull();
        verifyNoInteractions(dependency(com.easyshell.server.ai.context.SessionMutationLease.class));
        verify(dependency(com.easyshell.server.ai.context.ChatExecutionModeWriter.class), never())
                .saveUserMessage(any(), any(), any(), any(), any(), any());
    }

    @Test void revertedTerminalRunCannotResurrectOldBodyInRecovery() {
        var terminal = new AiChatRuns.Snapshot("old-run", "session", "COMPLETED", 1, 0,
                "excluded old answer", false, List.of(), "PERSISTENT", 42L);
        var mockedRuns = mock(AiChatRuns.class);
        when(mockedRuns.latest("session")).thenReturn(terminal);
        ReflectionTestUtils.setField(service, "chatRuns", mockedRuns);
        when(dependency(AiMessageContextService.class).page("session", 1L, null, 100, null, 42L))
                .thenReturn(new AiMessageContextService.Page(List.of(), 2, false, null, true,
                        AiMessageContextService.AssistantState.REVERTED, 2L));
        var recovery = service.recoverySnapshot("session", 1L);
        assertThat(recovery.run()).isNull();
        assertThat(recovery.responseSource()).isEqualTo("NONE");
        assertThat(recovery.assistantMessageId()).isNull();
    }
    private AiChatRequest request() {
        var request = new AiChatRequest(); request.setSessionId("session"); request.setMessage("hello");
        return request;
    }

    @Test void committedAssistantIsAuthoritativeWhileFinalizerAuditIsBlocked() throws Exception {
        var auditEntered = new CountDownLatch(1);
        var releaseAudit = new CountDownLatch(1);
        doAnswer(call -> {
            auditEntered.countDown();
            if (!releaseAudit.await(5, TimeUnit.SECONDS)) throw new AssertionError("audit release timeout");
            return null;
        }).when(dependency(AuditLogService.class)).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            call.getArgument(1, OrchestrationRun.class).append("answer");
            return Flux.just(AgentEvent.content("answer"));
        });
        var run = service.startRun(request(), 1L, "ip");
        try {
            assertThat(auditEntered.await(3, TimeUnit.SECONDS)).isTrue();
            var recovery = service.recoverySnapshot("session", 1L);
            assertThat(recovery.runtimeStatus()).isEqualTo("RUNNING");
            assertThat(recovery.run().runId()).isEqualTo(run.runId());
            assertThat(recovery.assistantMessageId()).isEqualTo(42L);
            assertThat(recovery.run().assistantMessageId()).isEqualTo(42L);
            assertThat(recovery.responseSource()).isEqualTo("MESSAGE");
            assertThat(recovery.messages()).singleElement().satisfies(message -> {
                assertThat(message.getId()).isEqualTo(42L);
                assertThat(message.getContent()).isEqualTo("answer");
            });
            verify(dependency(OrchestratorEngine.class), times(1)).process(any(), any());
        } finally { releaseAudit.countDown(); }
        service.runEvents(run.runId(), 1L, 0).blockLast(Duration.ofSeconds(3));
    }

    @Test void externalErrorUsesFilteredStableTextWithoutProviderSecrets() {
        String canary = "password=PRIVATE_PROVIDER_CANARY";
        when(dependency(OrchestratorEngine.class).process(any(), any()))
                .thenReturn(Flux.error(new IllegalStateException(canary)));
        when(dependency(SensitiveDataFilter.class).filter("AI chat failed")).thenReturn("safe failure");
        var events = service.chatStream(request(), 1L, "ip").collectList().block(Duration.ofSeconds(3));
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.getType()).isEqualTo(AgentEvent.Type.ERROR);
            assertThat(event.getContent()).isEqualTo("safe failure").doesNotContain(canary);
        });
        verify(dependency(SensitiveDataFilter.class)).filter("AI chat failed");
        verify(dependency(SensitiveDataFilter.class), never()).filter(canary);
    }

    @Test void requestAgentKeyAndProviderReachResolverWithoutLegacyModelFallback() {
        assertThat(dependencies).doesNotContainKey(com.easyshell.server.ai.agent.AgentDefinitionRepository.class);
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var actual = call.getArgument(0, com.easyshell.server.ai.orchestrator.OrchestratorRequest.class);
            assertThat(actual.getAgentKey()).isEqualTo("expert");
            assertThat(actual.getProvider()).isEqualTo("default");
            assertThat(actual.getModel()).isNull();
            return Flux.just(AgentEvent.done("session"));
        });
        var request = request(); request.setAgentKey("expert"); request.setProvider("default");
        service.chatStream(request, 1L, "ip").blockLast(Duration.ofSeconds(3));
        verify(dependency(OrchestratorEngine.class)).process(any(), any());
    }
}
