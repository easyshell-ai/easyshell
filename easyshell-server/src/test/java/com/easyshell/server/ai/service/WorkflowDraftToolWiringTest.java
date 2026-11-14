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
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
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
        Method method = instance.getClass().getDeclaredMethod("getWorkflowDraftCallbacks", Long.class, String.class, String.class);
        method.setAccessible(true);
        return (ToolCallback[]) method.invoke(instance, userId, ip, sid);
    }

    @ParameterizedTest
    @ValueSource(classes = {AiChatService.class, OrchestratorEngine.class})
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
    @ValueSource(classes = {AiChatService.class, OrchestratorEngine.class})
    void preservesFactoryCallbackInstances(Class<?> type) throws Exception {
        Object instance = instance(type);
        WorkflowDraftTool factory = mock(WorkflowDraftTool.class);
        ReflectionTestUtils.setField(instance, "workflowDraftTool", factory);
        AiToolContext context = new AiToolContext(11L, "ip", "session", new AiToolContext.Global());
        ToolCallback[] trusted = new WorkflowDraftTool(application).callbacks(context);
        when(factory.callbacks(context)).thenReturn(trusted);
        ToolCallback[] registered = tools(instance, 11L, "ip", "session");
        assertThat(registered).isSameAs(trusted);
        for (int i = 0; i < trusted.length; i++) assertThat(registered[i]).isSameAs(trusted[i]);
        verify(factory).callbacks(context);
        verifyNoMoreInteractions(factory);
    }

    @ParameterizedTest
    @ValueSource(classes = {AiChatService.class, OrchestratorEngine.class})
    void missingSessionNeverCallsDraftFactory(Class<?> type) throws Exception {
        Object instance = instance(type);
        for (String sid : new String[]{null, "", " "}) {
            assertThat(tools(instance, 11L, "ip", sid)).isEmpty();
        }
        verifyNoInteractions(application);
    }

    @ParameterizedTest
    @ValueSource(classes = {AiChatService.class, OrchestratorEngine.class})
    void contextRejectionDoesNotFallBackToOtherRegistration(Class<?> type) throws Exception {
        Object instance = instance(type);
        when(application.requireGlobalContext(any())).thenThrow(new BusinessException(409, "unavailable"));
        assertThatThrownBy(() -> tools(instance, 11L, "ip", "bound-or-team-session"))
                .isInstanceOf(InvocationTargetException.class).hasCauseInstanceOf(BusinessException.class);
    }

    @Test
    void synchronousToolsDisabledNeverCallsDraftFactory() throws Exception {
        AiChatService service = (AiChatService) instance(AiChatService.class);
        AiChatSession session = new AiChatSession();
        session.setId("persisted-session");
        when(((AiSessionAccess) dependencies.get(AiSessionAccess.class))
                .requireChatContext(anyString(), isNull(), isNull(), eq(11L), eq("ip")))
                .thenReturn(new ChatAdmission.GlobalChat(session));
        var users = mock(LiteUserAccess.class, RETURNS_DEEP_STUBS);
        ReflectionTestUtils.setField(service, "liteUsers", users);
        when(((com.easyshell.server.ai.security.SensitiveDataFilter) dependencies.get(
                com.easyshell.server.ai.security.SensitiveDataFilter.class)).filter("hello")).thenReturn("hello");
        ChatModel model = mock(ChatModel.class);
        when(((ChatModelFactory) dependencies.get(ChatModelFactory.class)).getChatModel(any(), any())).thenReturn(model);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("done")))));
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(session.getId());
        request.setMessage("hello");
        request.setEnableTools(false);
        assertThat(service.chat(request, 11L, "ip").getContent()).isEqualTo("done");
        verifyNoInteractions(application);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void synchronousActualToolResultsPersistEvenWhenProviderFailsAfterCallback(boolean providerFails) throws Exception {
        AiChatService service = (AiChatService) instance(AiChatService.class);
        var sessions = (com.easyshell.server.ai.repository.AiChatSessionRepository) dependencies.get(
                com.easyshell.server.ai.repository.AiChatSessionRepository.class);
        var messages = (com.easyshell.server.ai.repository.AiChatMessageRepository) dependencies.get(
                com.easyshell.server.ai.repository.AiChatMessageRepository.class);
        AiChatSession session = new AiChatSession();
        session.setId("persisted-session");
        when(sessions.findByIdForUpdate(session.getId())).thenReturn(java.util.Optional.of(session));
        ReflectionTestUtils.setField(service, "legacyWriter",
                new com.easyshell.server.ai.security.AiLegacySessionWriter(sessions, messages));
        when(((AiSessionAccess) dependencies.get(AiSessionAccess.class))
                .requireChatContext(anyString(), isNull(), isNull(), eq(11L), eq("ip")))
                .thenReturn(new ChatAdmission.GlobalChat(session));
        ReflectionTestUtils.setField(service, "liteUsers", mock(LiteUserAccess.class, RETURNS_DEEP_STUBS));
        when(((com.easyshell.server.ai.security.SensitiveDataFilter) dependencies.get(
                com.easyshell.server.ai.security.SensitiveDataFilter.class)).filter("hello")).thenReturn("hello");
        var context = new AiToolContext(11L, "ip", session.getId(), new AiToolContext.Global());
        when(application.read(context, 123L, null)).thenReturn(
                new WorkflowDraftApplicationService.Result(WorkflowDraftApplicationService.Status.SUCCEEDED,
                        "WORKFLOW_READ", new WorkflowDraftApplicationService.ResourceRef("workflow", "123", null),
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"workflow\":{\"id\":123}}")));
        ChatModel model = mock(ChatModel.class);
        when(((ChatModelFactory) dependencies.get(ChatModelFactory.class)).getChatModel(any(), any())).thenReturn(model);
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            var options = (org.springframework.ai.model.tool.ToolCallingChatOptions) prompt.getOptions();
            ToolCallback read = options.getToolCallbacks().stream()
                    .filter(callback -> callback.getToolDefinition().name().equals("readWorkflow"))
                    .findFirst().orElseThrow();
            String actualResult = read.call("{\"workflowId\":123}");
            assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(actualResult)
                    .path("data").path("workflow").path("id").asLong()).isEqualTo(123L);
            if (providerFails) throw new IllegalStateException("provider failed after commit");
            return new ChatResponse(List.of(new Generation(new AssistantMessage(""))));
        });
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(session.getId());
        request.setMessage("hello");
        request.setEnableTools(true);
        if (providerFails) assertThatThrownBy(() -> service.chat(request, 11L, "ip")).isInstanceOf(IllegalStateException.class);
        else {
            var response = service.chat(request, 11L, "ip");
            assertThat(response.getContent()).isEmpty();
            assertThat(response.getToolResults()).singleElement().satisfies(result -> {
                assertThat(result.getCallId()).startsWith("sync-");
                assertThat(result.getResult().resourceRef().id()).isEqualTo("123");
            });
        }
        var captor = org.mockito.ArgumentCaptor.forClass(com.easyshell.server.ai.model.entity.AiChatMessage.class);
        verify(messages, times(2)).save(captor.capture());
        var assistant = captor.getAllValues().get(1);
        assertThat(assistant.getRole()).isEqualTo("assistant");
        assertThat(assistant.getContent()).isEmpty();
        assertThat(assistant.getServerToolResultsJson()).contains("sync-", "WORKFLOW_READ");
        var history = (com.easyshell.server.ai.model.vo.AiChatMessageVO)
                ReflectionTestUtils.invokeMethod(service, "toMessageVO", assistant);
        assertThat(history.getToolResults()).hasSize(1);
        verify(application).read(context, 123L, null);
    }
}
