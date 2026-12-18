package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.agent.AgentDefinitionCatalog;
import com.easyshell.server.ai.agent.AgentDefinitionSettingsService;
import com.easyshell.server.ai.agent.AgentExecutionResolver;
import com.easyshell.server.ai.service.ChatModelFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkspaceAgentExecutionTest {
    @ParameterizedTest
    @ValueSource(strings = {"expert", "operations", "security", "default", ""})
    void selectedSlotReachesRealModelCallAndIsResolvedOnce(String requested) throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        Object[] dependencies = Arrays.stream(constructor.getParameterTypes())
                .map(type -> mock(type)).toArray();
        OrchestratorEngine engine = (OrchestratorEngine) constructor.newInstance(dependencies);
        var settings = mock(AgentDefinitionSettingsService.class);
        when(settings.defaultAgentKey()).thenReturn("operations");
        String key = requested.isEmpty() || requested.equals("default") ? "operations" : requested;
        when(settings.resolve(key)).thenReturn(new AgentDefinitionCatalog.Slot(
                key, key, "configured identity " + key, "openai", "slot-model", true, true));
        engine.setAgentExecutionResolver(new AgentExecutionResolver(settings));

        var factory = (ChatModelFactory) ReflectionTestUtils.getField(engine, "chatModelFactory");
        var config = (com.easyshell.server.ai.config.AgenticConfigService)
                ReflectionTestUtils.getField(engine, "agenticConfigService");
        when(config.get("ai.prompt.base", null)).thenReturn("base context");
        ChatModel model = mock(ChatModel.class);
        AtomicInteger rounds = new AtomicInteger();
        when(factory.resolveModel("openai", "slot-model")).thenReturn(new com.easyshell.server.ai.service.ChatModelFactory.ResolvedModel(model, "openai", "slot-model"));
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            assertThat(prompt.getInstructions().get(0).getText())
                    .contains("configured identity " + key, "base context");
            // A settings edit during the execution cannot replace its captured identity/model.
            when(settings.resolve(key)).thenReturn(AgentDefinitionCatalog.defaults(key));
            AssistantMessage output = rounds.getAndIncrement() == 0
                    ? AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                            "unknown-call", "function", "unknown-tool", "{}"))).build()
                    : new AssistantMessage("done");
            return Flux.just(new ChatResponse(List.of(new Generation(output))));
        });

        OrchestratorRequest request = new OrchestratorRequest();
        request.setSessionId("workspace-test");
        request.setUserId(1L);
        request.setAgentKey(requested);
        // "default" means inherit: the selected slot owns the model when the request is not explicit.
        request.setProvider("default");
        request.setModel(null);
        request.setEnableTools(false);
        request.setHistory(List.of(new UserMessage("hello")));
        var events = engine.process(request).collectList().block(Duration.ofSeconds(5));

        assertThat(events).anyMatch(event -> event.getType() == AgentEvent.Type.CONTENT);
        assertThat(events).noneMatch(event -> event.getType() == AgentEvent.Type.ERROR);
        assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.TOOL_RESULT)
                .singleElement().satisfies(event -> {
                    assertThat(event.getToolName()).isEqualTo("unknown-tool");
                    assertThat(event.getToolResult()).contains("\"status\":\"NOT_BOUND\"", "\"executed\":false")
                            .doesNotContain("unknown-tool");
                    assertThat(event.getCallId()).startsWith("stream-");
                });
        verify(settings).resolve(key);
        verify(factory).resolveModel("openai", "slot-model");
        verify(model, times(2)).stream(any(Prompt.class));
        assertThat(request.subscriptionCopy().getAgentKey()).isEqualTo(requested);
    }
}
