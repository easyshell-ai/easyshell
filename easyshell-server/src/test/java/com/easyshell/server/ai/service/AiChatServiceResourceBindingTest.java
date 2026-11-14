package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.resourcechat.BoundResourceChatRunner;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.service.AuditLogService;
import reactor.core.publisher.Flux;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiQuotaService;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiChatServiceResourceBindingTest {
    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private AiChatService service;
    private AiChatSessionRepository sessions;
    private final ResourceAgentService resources = mock(ResourceAgentService.class);

    @BeforeEach void setUp() throws Exception {
        Constructor<?> constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] arguments = new Object[constructor.getParameterCount()];
        for (int i = 0; i < arguments.length; i++) {
            arguments[i] = dependencies.computeIfAbsent(constructor.getParameterTypes()[i], type -> mock(type));
        }
        service = (AiChatService) constructor.newInstance(arguments);
        sessions = dependency(AiChatSessionRepository.class);
        when(sessions.findByIdForUpdate(anyString())).thenAnswer(call -> sessions.findById(call.getArgument(0)));
        ReflectionTestUtils.setField(service, "legacyWriter", new com.easyshell.server.ai.security.AiLegacySessionWriter(
                sessions, dependency(AiChatMessageRepository.class)));
        ReflectionTestUtils.setField(service, "liteUsers", users);
        ReflectionTestUtils.setField(service, "sessionAccess", new AiSessionAccess(sessions, users, resources));
    }

    private <T> T dependency(Class<T> type) { return type.cast(dependencies.get(type)); }

    @Test void singleChatListExcludesGroupsAndBothTeamMarkersWithoutRestrictingHistory() {
        AiChatSession direct = new AiChatSession(); direct.setId("direct"); direct.setUserId(1L);
        AiChatSession bound = new AiChatSession(); bound.setId("bound"); bound.setUserId(1L);
        bound.setResourceAgentId("ra"); bound.setArchivedAt(java.time.LocalDateTime.now());
        AiChatSession group = new AiChatSession(); group.setId("group");
        group.setMode(com.easyshell.server.ai.team.entity.TeamTypes.SessionMode.GROUP);
        AiChatSession schema = new AiChatSession(); schema.setId("schema"); schema.setTeamSchemaVersion(1);
        AiChatSession enabled = new AiChatSession(); enabled.setId("enabled");
        enabled.setTeamEnabledAt(java.time.LocalDateTime.now());
        when(sessions.findAll(any(org.springframework.data.domain.Sort.class)))
                .thenReturn(List.of(group, direct, schema, bound, enabled));
        assertThat(service.listSessions(2L)).extracting(view -> view.getId()).containsExactly("direct", "bound");
        verify(users).requireActive(2L);
        for (AiChatSession session : List.of(group, direct, schema, bound, enabled)) {
            session.setUserId(1L);
            when(sessions.findById(session.getId())).thenReturn(Optional.of(session));
            assertThat(service.requireSessionOwner(session.getId(), 2L)).isSameAs(session);
        }
    }

    private AiChatSession stored(String binding) {
        AiChatSession session = new AiChatSession();
        session.setId("s");
        session.setUserId(1L);
        session.setResourceAgentId(binding);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        return session;
    }

    private AiChatRequest request(String binding) {
        AiChatRequest request = new AiChatRequest();
        request.setSessionId("s");
        request.setMessage("hello");
        request.setResourceAgentId(binding);
        request.setEnableTools(false);
        request.setSkipPlanning(true);
        return request;
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"resource-1", "resource-2"})
    void bothChatPathsDenyBoundBeforeAnySideEffects(String requestedBinding) {
        stored("resource-1");
        when(resources.readForUserId(anyString(), anyLong(), any())).thenReturn(resolution(false));
        AiChatRequest request = request(requestedBinding);
        assertThatThrownBy(() -> service.chat(request, 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.chatStream(request, 2L, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiQuotaService.class), dependency(AiChatMessageRepository.class),
                dependency(ChatModelFactory.class), dependency(OrchestratorEngine.class));
        verify(sessions, never()).save(any());
    }

    @Test void ordinarySessionCannotAcquireBindingThroughChat() {
        stored(null);
        assertThatThrownBy(() -> service.chat(request("resource-1"), 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.chatStream(request("resource-1"), 2L, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiQuotaService.class), dependency(AiChatMessageRepository.class));
        verify(sessions, never()).save(any());
    }

    @Test void subscriptionRechecksDatabaseBeforeMessagesOrEngine() {
        AiChatSession session = stored(null);
        User actor = new User();
        actor.setUsername("other-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        var stream = service.chatStream(request(null), 2L, "ip");
        session.setResourceAgentId("resource-1");
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verify(sessions, times(2)).findById("s");
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
    }

    @Test void subscriptionRechecksActiveAccount() {
        stored(null);
        User actor = new User();
        actor.setUsername("other-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        var stream = service.chatStream(request(null), 2L, "ip");
        doThrow(new BusinessException(401, "Inactive account")).when(users).requireActive(2L);
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(OrchestratorEngine.class));
    }

    @Test void listReturnsStoredBindingWithoutLiveResourceChecks() {
        AiChatSession bound = new AiChatSession();
        bound.setId("s");
        bound.setUserId(1L);
        bound.setResourceAgentId("retired-resource");
        when(sessions.findAll(any(org.springframework.data.domain.Sort.class))).thenReturn(List.of(bound));
        assertThat(service.listSessions(2L)).singleElement()
                .satisfies(session -> assertThat(session.getResourceAgentId()).isEqualTo("retired-resource"));
    }

    @Test void boundHistoryRemainsReadableAcrossUsersButWritesAreClosed() {
        stored("retired-resource");
        when(dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc("s")).thenReturn(List.of());
        assertThat(service.getSessionMessages("s", 2L)).isEmpty();
        assertThat(service.requireSessionOwner("s", 2L).getUserId()).isEqualTo(1L);
        assertThatThrownBy(() -> service.saveProcessData("s", 2L, "data")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.deleteSession("s", 2L)).isInstanceOf(BusinessException.class);
        verify(dependency(AiChatMessageRepository.class), never()).save(any());
        verify(sessions, never()).delete(any());
    }

    private ResourceScope frozen() {
        return new ResourceScope("resource-1", ResourceType.CLUSTER, "7", 0, 2L, "ip", List.of(), 1L);
    }

    private ResourceAgentResolution resolution(boolean ready) {
        return new ResourceAgentResolution("resource-1", ResourceType.CLUSTER, "7", 0, "cluster", "resource-cluster",
                new ResourceQualification(true, ResourceQualification.ResourceState.ACTIVE, ready, false,
                        ResourceQualification.Reason.P1_SCOPE_NOT_ENABLED), Optional.of(frozen()));
    }

    private void readyBound() {
        stored("resource-1");
        User actor = new User(); actor.setUsername("other-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(resources.readForUserId("resource-1", 2L, "ip")).thenReturn(resolution(true));
        when(resources.revalidateReadScope(frozen())).thenReturn(frozen());
        when(dependency(SensitiveDataFilter.class).filter(anyString())).thenAnswer(call -> call.getArgument(0));
    }

    private void forbidGlobalInteractions() {
        verifyNoInteractions(dependency(OrchestratorEngine.class), dependency(ChatModelFactory.class),
                dependency(com.easyshell.server.ai.agent.AgentDefinitionRepository.class),
                dependency(com.easyshell.server.ai.tool.ScriptExecuteTool.class),
                dependency(com.easyshell.server.ai.tool.SubAgentTool.class),
                dependency(com.easyshell.server.ai.agent.DelegateTaskTool.class),
                dependency(com.easyshell.server.ai.memory.SessionSummarizer.class));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void boundSyncAndStreamUseRunnerAndOneFinalizerWithOnlyTextHistory(boolean sync) {
        readyBound();
        AiChatMessage system = new AiChatMessage(); system.setRole("system"); system.setContent("global system");
        AiChatMessage tool = new AiChatMessage(); tool.setRole("tool"); tool.setContent("tool data");
        AiChatMessage user = new AiChatMessage(); user.setRole("user"); user.setContent("hello");
        AiChatMessage assistant = new AiChatMessage(); assistant.setRole("assistant"); assistant.setContent("old answer");
        when(dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc("s"))
                .thenReturn(List.of(system, tool, user, assistant));
        when(dependency(BoundResourceChatRunner.class).stream(any(), any())).thenAnswer(call -> {
            var request = call.getArgument(0, BoundResourceChatRunner.Request.class);
            assertThat(request.history()).hasSize(2).allSatisfy(message ->
                    assertThat(message).isInstanceOfAny(org.springframework.ai.chat.messages.UserMessage.class,
                            org.springframework.ai.chat.messages.AssistantMessage.class));
            assertThat(request.context().userId()).isEqualTo(2L);
            assertThat(request.enableTools()).isFalse();
            var run = call.getArgument(1, OrchestrationRun.class);
            return Flux.defer(() -> { run.append("answer"); return Flux.just(AgentEvent.content("answer"), AgentEvent.done("s")); });
        });
        if (sync) assertThat(service.chat(request(null), 2L, "ip").getContent()).isEqualTo("answer");
        else assertThat(service.chatStream(request(null), 2L, "ip").collectList().block()).hasSize(2);
        verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message -> "user".equals(message.getRole())));
        verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message -> "assistant".equals(message.getRole())));
        verify(dependency(AuditLogService.class), times(1)).logSync(eq(2L), eq("other-user"), eq("AI_CHAT"),
                any(), eq("s"), any(), eq("ip"), eq("success"));
        verify(resources, times(3)).readForUserId("resource-1", 2L, "ip");
        verify(dependency(AiQuotaService.class), times(1)).checkAndIncrement(2L, "chat");
        forbidGlobalInteractions();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void errorEventFailsRunAndSyncDoesNotReturnSuccess(boolean sync) {
        readyBound();
        when(dependency(BoundResourceChatRunner.class).stream(any(), any())).thenReturn(Flux.just(AgentEvent.error("failure")));
        if (sync) assertThatThrownBy(() -> service.chat(request(null), 2L, "ip")).isInstanceOf(BusinessException.class);
        else assertThat(service.chatStream(request(null), 2L, "ip").blockLast().getType()).isEqualTo(AgentEvent.Type.ERROR);
        verify(dependency(AuditLogService.class)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("failed"));
        verify(dependency(AiChatMessageRepository.class), never()).save(argThat(message -> "assistant".equals(message.getRole())));
        forbidGlobalInteractions();
    }

    @Test void targetsAreRejectedBeforeQuotaEvenWhenTheyNameScopedHosts() {
        readyBound();
        var request = request(null); request.setTargetAgentIds(List.of("h"));
        assertThatThrownBy(() -> service.chat(request, 2L, "ip")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.chatStream(request, 2L, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiQuotaService.class), dependency(AiChatMessageRepository.class),
                dependency(BoundResourceChatRunner.class), resources);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void staleScopeAtSubscriptionOrInsideLeaseCannotWriteMessages(boolean insideLease) {
        readyBound();
        if (insideLease) when(resources.revalidateReadScope(frozen())).thenReturn(frozen())
                .thenThrow(new BusinessException(409, "Stale"));
        else when(resources.revalidateReadScope(frozen())).thenThrow(new BusinessException(409, "Stale"));
        var stream = service.chatStream(request(null), 2L, "ip");
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiQuotaService.class), dependency(AiChatMessageRepository.class), dependency(BoundResourceChatRunner.class));
        forbidGlobalInteractions();
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
    }

    @Test void subscriptionChecksLatestDomainQualificationWithoutClaimingPropertyHotReload() {
        readyBound();
        var stream = service.chatStream(request(null), 2L, "ip");
        when(resources.readForUserId("resource-1", 2L, "ip")).thenReturn(resolution(false));
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiQuotaService.class), dependency(AiChatMessageRepository.class), dependency(BoundResourceChatRunner.class));
    }

    @Test void leaseChecksQualificationAgainBeforeSavingUserMessage() {
        readyBound();
        when(resources.readForUserId("resource-1", 2L, "ip"))
                .thenReturn(resolution(true), resolution(true), resolution(false));
        var stream = service.chatStream(request(null), 2L, "ip");
        assertThatThrownBy(stream::blockLast).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dependency(AiQuotaService.class), dependency(AiChatMessageRepository.class), dependency(BoundResourceChatRunner.class));
        verify(dependency(AuditLogService.class)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("failed"));
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
    }

    @Test void eachSubscriptionGetsIndependentRunAndFinalizer() {
        readyBound();
        var runs = new java.util.HashSet<OrchestrationRun>();
        when(dependency(BoundResourceChatRunner.class).stream(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class); assertThat(runs.add(run)).isTrue();
            return Flux.defer(() -> { run.append("answer"); return Flux.just(AgentEvent.done("s")); });
        });
        var stream = service.chatStream(request(null), 2L, "ip");
        stream.blockLast(); stream.blockLast();
        assertThat(runs).hasSize(2);
        verify(dependency(AiQuotaService.class), times(2)).checkAndIncrement(2L, "chat");
        verify(dependency(AuditLogService.class), times(2)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("success"));
        forbidGlobalInteractions();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void globalChatKeepsExistingModelOrOrchestratorPath(boolean sync) {
        stored(null);
        User actor = new User(); actor.setUsername("global-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        if (sync) {
            var model = mock(org.springframework.ai.chat.model.ChatModel.class);
            when(dependency(ChatModelFactory.class).getChatModel(null, null)).thenReturn(model);
            var response = mock(org.springframework.ai.chat.model.ChatResponse.class, RETURNS_DEEP_STUBS);
            when(response.getResult().getOutput().getText()).thenReturn("global answer");
            when(model.call(any(org.springframework.ai.chat.prompt.Prompt.class))).thenReturn(response);
            assertThat(service.chat(request(null), 2L, "ip").getContent()).isEqualTo("global answer");
            verify(model).call(any(org.springframework.ai.chat.prompt.Prompt.class));
            verifyNoInteractions(dependency(OrchestratorEngine.class));
        } else {
            when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
                call.getArgument(1, OrchestrationRun.class).append("global answer");
                return Flux.just(AgentEvent.done("s"));
            });
            service.chatStream(request(null), 2L, "ip").blockLast();
            verify(dependency(OrchestratorEngine.class)).process(any(), any());
        }
        verifyNoInteractions(resources, dependency(BoundResourceChatRunner.class));
    }

    @Test void assemblingBoundStreamWithoutSubscriptionDoesNotChargeQuota() {
        readyBound();
        service.chatStream(request(null), 2L, "ip");
        verifyNoInteractions(dependency(AiQuotaService.class), dependency(AiChatMessageRepository.class),
                dependency(BoundResourceChatRunner.class), dependency(AuditLogService.class));
    }

    @Test void existingSessionLeaseRejectsBothBoundTransportsWithoutChargingQuota() {
        readyBound();
        @SuppressWarnings("unchecked")
        var leases = (Map<String, Object>) ReflectionTestUtils.getField(service, "activeSessionActors");
        Object existing = new Object();
        leases.put("s", existing);
        try {
            assertThatThrownBy(() -> service.chatStream(request(null), 2L, "ip").blockLast())
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.chat(request(null), 2L, "ip")).isInstanceOf(BusinessException.class);
            verifyNoInteractions(dependency(AiQuotaService.class), dependency(AiChatMessageRepository.class),
                    dependency(BoundResourceChatRunner.class), dependency(AuditLogService.class));
            assertThat(leases.get("s")).isSameAs(existing);
        } finally { leases.remove("s", existing); }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void quotaDenialDoesNotPersistOrRunAndLeaseCanBeReused(boolean sync) {
        readyBound();
        var quota = dependency(AiQuotaService.class);
        doThrow(new BusinessException(429, "Quota exceeded")).when(quota).checkAndIncrement(2L, "chat");
        if (sync) assertThatThrownBy(() -> service.chat(request(null), 2L, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(429));
        else assertThatThrownBy(() -> service.chatStream(request(null), 2L, "ip").blockLast())
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(429));
        verifyNoInteractions(dependency(AiChatMessageRepository.class), dependency(BoundResourceChatRunner.class));
        verify(dependency(AuditLogService.class), times(1)).logSync(eq(2L), eq("other-user"), eq("AI_CHAT"),
                any(), eq("s"), any(), eq("ip"), eq("failed"));
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();

        doNothing().when(quota).checkAndIncrement(2L, "chat");
        when(dependency(BoundResourceChatRunner.class).stream(any(), any())).thenAnswer(call -> {
            call.getArgument(1, OrchestrationRun.class).append("accepted");
            return Flux.just(AgentEvent.done("s"));
        });
        assertThat(service.chat(request(null), 2L, "ip").getContent()).isEqualTo("accepted");
        verify(quota, times(2)).checkAndIncrement(2L, "chat");
        verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message -> "user".equals(message.getRole())));
        verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message -> "assistant".equals(message.getRole())));
        verify(dependency(AuditLogService.class), times(1)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("success"));
        verify(dependency(AuditLogService.class), times(2)).logSync(any(), any(), any(), any(), any(), any(), any(), any());
        forbidGlobalInteractions();
    }

    @Test void boundCancellationKeepsSharedLeaseUntilWorkerExitAndFinalizer() throws Exception {
        readyBound();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        when(dependency(BoundResourceChatRunner.class).stream(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class);
            return Flux.<AgentEvent>create(sink -> run.start(worker, () -> {
                run.append("partial");
                entered.countDown();
                try {
                    if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("worker timeout");
                } catch (InterruptedException failure) { throw new AssertionError(failure); }
            }));
        });
        var subscription = service.chatStream(request(null), 2L, "ip").subscribe();
        try {
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            assertThat(((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).containsKey("s")).isTrue();
            assertThatThrownBy(() -> service.chat(request(null), 2L, "ip")).isInstanceOf(BusinessException.class);
            verify(dependency(AiChatMessageRepository.class), never()).save(argThat(message -> "assistant".equals(message.getRole())));
            release.countDown();
            worker.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
            verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message ->
                    "assistant".equals(message.getRole()) && "partial".equals(message.getContent())));
            verify(dependency(AuditLogService.class), times(1)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("cancelled"));
            forbidGlobalInteractions();
        } finally {
            subscription.dispose(); release.countDown(); worker.shutdownNow();
        }
    }

    @Test void boundSyncWaitsForWorkerAndFinalizerAndDoesNotAcceptAuditFailure() throws Exception {
        readyBound();
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        var caller = java.util.concurrent.Executors.newSingleThreadExecutor();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(dependency(BoundResourceChatRunner.class).stream(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class);
            return Flux.<AgentEvent>create(sink -> {
                run.start(worker, () -> {
                    run.append("answer"); entered.countDown();
                    try {
                        if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("worker timeout");
                    } catch (InterruptedException failure) { throw new AssertionError(failure); }
                });
                sink.next(AgentEvent.done("s")); sink.complete();
            });
        });
        doThrow(new IllegalStateException("synthetic audit failure")).when(dependency(AuditLogService.class))
                .logSync(any(), any(), any(), any(), any(), any(), any(), any());
        var result = caller.submit(() -> service.chat(request(null), 2L, "ip"));
        try {
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(result.isDone()).isFalse();
            release.countDown();
            assertThatThrownBy(() -> result.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class).hasCauseInstanceOf(BusinessException.class);
            verify(dependency(AiChatMessageRepository.class), times(1)).save(argThat(message -> "assistant".equals(message.getRole())));
            assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
        } finally { release.countDown(); worker.shutdownNow(); caller.shutdownNow(); }
    }

    @Test void acceptedGlobalStreamCannotPersistLateAssistantIntoTeamSession() {
        var session = stored(null);
        User actor = new User(); actor.setUsername("global-user");
        when(users.requireActive(2L)).thenReturn(actor);
        when(dependency(SensitiveDataFilter.class).filter("hello")).thenReturn("hello");
        when(dependency(OrchestratorEngine.class).process(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class);
            run.append("late answer");
            session.setTeamSchemaVersion(1);
            return Flux.just(AgentEvent.done("s"));
        });
        service.chatStream(request(null), 2L, "ip").blockLast();
        verify(dependency(AiChatMessageRepository.class)).save(argThat(message -> "user".equals(message.getRole())));
        verify(dependency(AiChatMessageRepository.class), never()).save(argThat(message -> "assistant".equals(message.getRole())));
        verify(dependency(AuditLogService.class)).logSync(any(), any(), any(), any(), any(), any(), any(), eq("failed"));
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(service, "activeSessionActors")).isEmpty();
    }

    @Test void processDataRechecksLockedSessionAfterInitialGuardAndMessageLookup() {
        var session = stored(null);
        AiChatMessage assistant = new AiChatMessage();
        assistant.setId(7L); assistant.setSessionId("s"); assistant.setRole("assistant");
        when(dependency(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc("s"))
                .thenAnswer(call -> {
                    session.setArchivedAt(java.time.LocalDateTime.now());
                    return List.of(assistant);
                });
        assertThatThrownBy(() -> service.saveProcessData("s", 2L, "late process"))
                .isInstanceOf(BusinessException.class);
        verify(sessions).findByIdForUpdate("s");
        verify(dependency(AiChatMessageRepository.class), never()).findById(anyLong());
        verify(dependency(AiChatMessageRepository.class), never()).save(any());
    }
}
