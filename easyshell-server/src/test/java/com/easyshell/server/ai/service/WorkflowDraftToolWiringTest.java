package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.ChatAdmission;
import com.easyshell.server.ai.tool.WorkflowDraftTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkflowDraftToolWiringTest {
    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private final WorkflowDraftApplicationService application = mock(WorkflowDraftApplicationService.class);

    @Test
    void synchronousResponseToolResultsAreJsonReadOnly() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var response = mapper.readValue("""
                {"sessionId":"session","content":"hello","toolResults":[{"callId":"forged"}]}
                """, com.easyshell.server.ai.model.vo.AiChatResponseVO.class);
        assertThat(response.getToolResults()).isNull();
        response.setToolResults(List.of());
        assertThat(mapper.readTree(mapper.writeValueAsString(response)).get("toolResults").isArray()).isTrue();
    }

    private Object instance(Class<?> type) throws Exception {
        dependencies.put(WorkflowDraftTool.class, new WorkflowDraftTool(application));
        var constructor = type.getDeclaredConstructors()[0];
        Object[] arguments = new Object[constructor.getParameterCount()];
        for (int i = 0; i < arguments.length; i++) {
            arguments[i] = dependencies.computeIfAbsent(constructor.getParameterTypes()[i],
                    dependency -> mock(dependency, RETURNS_SELF));
        }
        return constructor.newInstance(arguments);
    }

    private ToolCallback[] tools(Object instance, Long userId, String ip, String sid) throws Exception {
        Method method = instance.getClass().getMethod("executionCallbacks", AiToolContext.class, boolean.class);
        ToolCallback[] callbacks = (ToolCallback[]) method.invoke(instance,
                new AiToolContext(userId, ip, sid, new AiToolContext.Global()), true);
        return java.util.Arrays.stream(callbacks).filter(WorkflowDraftTool::isTrustedCallback).toArray(ToolCallback[]::new);
    }

    @ParameterizedTest
    @ValueSource(classes = {OrchestratorEngine.class})
    void registersExactlyFourDraftCallbacksBoundToServerActorAndSession(Class<?> type) throws Exception {
        Object instance = instance(type);
        ToolCallback[] first = tools(instance, 11L, "192.0.2.11", "first-session");
        ToolCallback[] second = tools(instance, 22L, "192.0.2.22", "second-session");
        for (ToolCallback[] registered : List.of(first, second)) {
            assertThat(registered).allMatch(WorkflowDraftTool::isTrustedCallback);
            assertThat(registered).extracting(callback -> callback.getToolDefinition().name())
                    .containsExactlyInAnyOrder("createWorkflowDraft", "readWorkflow",
                            "validateWorkflowDefinition", "saveWorkflowDraft");
        }
        verify(application).requireGlobalContext(new AiToolContext(11L, "192.0.2.11",
                "first-session", new AiToolContext.Global()));
        verify(application).requireGlobalContext(new AiToolContext(22L, "192.0.2.22",
                "second-session", new AiToolContext.Global()));
    }

    @ParameterizedTest
    @ValueSource(classes = {OrchestratorEngine.class})
    void preservesFactoryCallbackInstances(Class<?> type) throws Exception {
        Object instance = instance(type);
        WorkflowDraftTool factory = mock(WorkflowDraftTool.class);
        ReflectionTestUtils.setField(instance, "workflowDraftTool", factory);
        AiToolContext context = new AiToolContext(11L, "ip", "session", new AiToolContext.Global());
        ToolCallback[] trusted = new WorkflowDraftTool(application).callbacks(context);
        when(factory.callbacks(context)).thenReturn(trusted);
        ToolCallback[] registered = tools(instance, 11L, "ip", "session");
        assertThat(registered).containsExactly(trusted);
        for (int i = 0; i < trusted.length; i++) assertThat(registered[i]).isSameAs(trusted[i]);
        verify(factory).callbacks(context);
        verifyNoMoreInteractions(factory);
    }

    @ParameterizedTest
    @ValueSource(classes = {OrchestratorEngine.class})
    void missingSessionNeverCallsDraftFactory(Class<?> type) throws Exception {
        Object instance = instance(type);
        for (String sid : new String[]{null, "", " "}) {
            assertThatThrownBy(() -> tools(instance, 11L, "ip", sid)).isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(application);
    }

    @ParameterizedTest
    @ValueSource(classes = {OrchestratorEngine.class})
    void contextRejectionDoesNotFallBackToOtherRegistration(Class<?> type) throws Exception {
        Object instance = instance(type);
        when(application.requireGlobalContext(any())).thenThrow(new BusinessException(409, "unavailable"));
        assertThatThrownBy(() -> tools(instance, 11L, "ip", "bound-or-team-session"))
                .isInstanceOf(InvocationTargetException.class).hasCauseInstanceOf(BusinessException.class);
    }

    private AiChatService currentChatFixture() throws Exception {
        var service = (AiChatService) instance(AiChatService.class);
        ReflectionTestUtils.setField(service, "chatRuns", new AiChatRuns());
        var sessions = (com.easyshell.server.ai.repository.AiChatSessionRepository) dependencies.get(
                com.easyshell.server.ai.repository.AiChatSessionRepository.class);
        var messages = (com.easyshell.server.ai.repository.AiChatMessageRepository) dependencies.get(
                com.easyshell.server.ai.repository.AiChatMessageRepository.class);
        var source = new AiChatSession(); source.setId("persisted-session"); source.setUserId(11L);
        when(sessions.findByIdForUpdate(source.getId())).thenReturn(java.util.Optional.of(source));
        var admission = new ChatAdmission.GlobalChat(source);
        var access = (AiSessionAccess) dependencies.get(AiSessionAccess.class);
        when(access.requireChatContext(anyString(), isNull(), isNull(), eq(11L), eq("ip"))).thenReturn(admission);
        when(access.revalidateChatContext(any(), eq(11L), eq("ip"))).thenReturn(admission);
        ReflectionTestUtils.setField(service, "liteUsers", mock(LiteUserAccess.class, RETURNS_DEEP_STUBS));
        var writer = new com.easyshell.server.ai.security.AiLegacySessionWriter(sessions, messages);
        ReflectionTestUtils.setField(service, "legacyWriter", writer);
        ReflectionTestUtils.setField(service, "executionModeWriter",
                new com.easyshell.server.ai.context.ChatExecutionModeWriter(writer, messages));
        ReflectionTestUtils.setField(service, "sessionMutationLease", new com.easyshell.server.ai.context.SessionMutationLease());
        when(((com.easyshell.server.ai.security.SensitiveDataFilter) dependencies.get(
                com.easyshell.server.ai.security.SensitiveDataFilter.class)).filter(anyString()))
                .thenAnswer(call -> call.getArgument(0));
        var ids = new java.util.concurrent.atomic.AtomicLong();
        when(messages.saveAndFlush(any())).thenAnswer(call -> {
            var message = call.getArgument(0, com.easyshell.server.ai.model.entity.AiChatMessage.class);
            if (message.getId() == null) message.setId(ids.incrementAndGet());
            return message;
        });
        when(messages.save(any())).thenAnswer(call -> {
            var message = call.getArgument(0, com.easyshell.server.ai.model.entity.AiChatMessage.class);
            if (message.getId() == null) message.setId(ids.incrementAndGet());
            return message;
        });
        return service;
    }

    @Test
    void synchronousToolsDisabledNeverCallsDraftFactory() throws Exception {
        var service = currentChatFixture();
        var engine = (OrchestratorEngine) dependencies.get(OrchestratorEngine.class);
        when(engine.process(any(), any())).thenAnswer(call -> {
            var accepted = call.getArgument(0, com.easyshell.server.ai.orchestrator.OrchestratorRequest.class);
            assertThat(accepted.isEnableTools()).isFalse();
            call.getArgument(1, com.easyshell.server.ai.orchestrator.OrchestrationRun.class).append("done");
            return reactor.core.publisher.Flux.just(com.easyshell.server.ai.orchestrator.AgentEvent.done("persisted-session"));
        });
        var request = new AiChatRequest(); request.setSessionId("persisted-session");
        request.setMessage("hello"); request.setEnableTools(false);
        assertThat(service.chat(request, 11L, "ip").getContent()).isEqualTo("done");
        verify(engine).process(any(), any());
        verifyNoInteractions(application);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void synchronousActualToolResultsPersistEvenWhenProviderFailsAfterCallback(boolean providerFails) throws Exception {
        var service = currentChatFixture();
        var messages = (com.easyshell.server.ai.repository.AiChatMessageRepository) dependencies.get(
                com.easyshell.server.ai.repository.AiChatMessageRepository.class);
        var context = new AiToolContext(11L, "ip", "persisted-session", new AiToolContext.Global());
        when(application.read(context, 123L, null)).thenReturn(
                new WorkflowDraftApplicationService.Result(WorkflowDraftApplicationService.Status.SUCCEEDED,
                        "WORKFLOW_READ", new WorkflowDraftApplicationService.ResourceRef("workflow", "123", null),
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"workflow\":{\"id\":123}}")));
        var engine = (OrchestratorEngine) dependencies.get(OrchestratorEngine.class);
        when(engine.process(any(), any())).thenAnswer(call -> reactor.core.publisher.Flux.defer(() -> {
            var accepted = call.getArgument(0, com.easyshell.server.ai.orchestrator.OrchestratorRequest.class);
            assertThat(accepted.isEnableTools()).isTrue();
            var run = call.getArgument(1, com.easyshell.server.ai.orchestrator.OrchestrationRun.class);
            ToolCallback read = java.util.Arrays.stream(((WorkflowDraftTool) dependencies.get(WorkflowDraftTool.class))
                    .callbacks(context)).filter(callback -> callback.getToolDefinition().name().equals("readWorkflow"))
                    .findFirst().orElseThrow();
            String actualResult = read.call("{\"workflowId\":123}");
            try {
                assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(actualResult)
                        .path("data").path("workflow").path("id").asLong()).isEqualTo(123L);
            } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
                throw new AssertionError("Trusted callback returned invalid JSON", malformed);
            }
            var event = com.easyshell.server.ai.orchestrator.AgentEvent.toolResult(
                    read, actualResult, "engine-call-123", "assistant");
            assertThat(event.getWorkflowDraftResult()).isNotNull();
            assertThat(run.recordTrustedToolResult(event.getWorkflowDraftResult())).isTrue();
            if (providerFails) return reactor.core.publisher.Flux.error(
                    new IllegalStateException("provider failed after callback"));
            return reactor.core.publisher.Flux.just(com.easyshell.server.ai.orchestrator.AgentEvent.done("persisted-session"));
        }));
        var request = new AiChatRequest(); request.setSessionId("persisted-session");
        request.setMessage("hello"); request.setEnableTools(true);
        if (providerFails) {
            assertThatThrownBy(() -> service.chat(request, 11L, "ip"))
                    .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(502));
        } else {
            var response = service.chat(request, 11L, "ip");
            assertThat(response.getContent()).isEmpty();
            assertThat(response.getToolResults()).singleElement().satisfies(result -> {
                assertThat(result.getCallId()).isEqualTo("engine-call-123");
                assertThat(result.getResult().resourceRef().id()).isEqualTo("123");
            });
        }
        var userCaptor = org.mockito.ArgumentCaptor.forClass(com.easyshell.server.ai.model.entity.AiChatMessage.class);
        var assistantCaptor = org.mockito.ArgumentCaptor.forClass(com.easyshell.server.ai.model.entity.AiChatMessage.class);
        var writes = org.mockito.Mockito.inOrder(messages, engine, application);
        writes.verify(messages, times(2)).saveAndFlush(userCaptor.capture()); // original user + immutable mode snapshot
        writes.verify(engine).process(any(), any());
        writes.verify(application).read(context, 123L, null);
        writes.verify(messages).save(assistantCaptor.capture());
        verify(messages, times(2)).saveAndFlush(any());
        verify(messages, times(1)).save(any());
        var user = userCaptor.getValue();
        assertThat(user.getSessionId()).isEqualTo("persisted-session");
        assertThat(user.getRole()).isEqualTo("user"); assertThat(user.getContent()).isEqualTo("hello");
        assertThat(user.getServerToolResultsJson()).isNull();
        assertThat(user.getProcessData()).contains("executionMode");
        var assistant = assistantCaptor.getValue();
        assertThat(assistant.getSessionId()).isEqualTo("persisted-session");
        assertThat(assistant.getRole()).isEqualTo("assistant"); assertThat(assistant.getContent()).isEmpty();
        assertThat(assistant.getServerToolResultsJson()).contains("engine-call-123", "WORKFLOW_READ");
        var contexts = (com.easyshell.server.ai.context.AiMessageContextService) dependencies.get(
                com.easyshell.server.ai.context.AiMessageContextService.class);
        var view = new com.easyshell.server.ai.context.AiMessageContextService.ContextMessage("persisted-session");
        view.setId(assistant.getId()); view.setSessionId("persisted-session"); view.setRole("assistant");
        view.setContent(assistant.getContent()); view.setServerToolResultsJson(assistant.getServerToolResultsJson());
        when(contexts.activeMessageViews("persisted-session", 11L)).thenReturn(List.of(view));
        var history = service.getSessionMessages("persisted-session", 11L).get(0);
        assertThat(history.getToolResults()).singleElement().satisfies(result -> {
            assertThat(result.getCallId()).isEqualTo("engine-call-123");
            assertThat(result.getResult().resourceRef().id()).isEqualTo("123");
        });
        verify((com.easyshell.server.service.AuditLogService) dependencies.get(
                com.easyshell.server.service.AuditLogService.class)).logSync(eq(11L), any(), eq("AI_CHAT"),
                any(), eq("persisted-session"), any(), eq("ip"), eq(providerFails ? "failed" : "success"));
        verify(application).read(context, 123L, null);
        verify((AiSessionAccess) dependencies.get(AiSessionAccess.class)).requireReadable("persisted-session", 11L);
    }
}
