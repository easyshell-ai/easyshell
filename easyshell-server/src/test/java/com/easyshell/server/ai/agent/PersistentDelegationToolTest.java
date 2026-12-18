package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PersistentDelegationToolTest {
    private final AgentDefinitionSettingsService settings = mock(AgentDefinitionSettingsService.class);
    private final AiDelegatedSessionService service = mock(AiDelegatedSessionService.class);
    private final DelegateTaskTool tool = new DelegateTaskTool(new AgentExecutionResolver(settings), service);
    private final AiToolContext context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());

    @Test void delegatesFormalSlotAsAChildAndReturnsOnlyTheReceipt() {
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        when(service.delegate(same(context), any(), eq("task"), eq("prompt")))
                .thenReturn(new AiDelegatedSessionService.Result("child", "run", "RUNNING", ""));
        assertThat(tool.forContext(context).delegateTask("expert", "task", "prompt"))
                .contains("\"childSessionId\":\"child\"", "\"runId\":\"run\"", "\"status\":\"RUNNING\"", "background-result")
                .doesNotContain("\"content\"");
        verify(service).delegate(same(context), argThat(agent -> "expert".equals(agent.getName())
                && "subagent".equals(agent.getMode())), eq("task"), eq("prompt"));
        verifyNoMoreInteractions(service);
    }

    @Test void missingParentContextCannotStartDelegation() {
        assertThat(tool.delegateTask("expert", "task", "prompt"))
                .contains("\"status\":\"PARENT_REQUIRED\"", "\"executed\":false");
        assertThat(tool.forContext(context).delegateTask("expert", "task", " "))
                .contains("\"status\":\"PROMPT_REQUIRED\"", "\"executed\":false");
        verifyNoInteractions(service, settings);
    }

    @Test void schemaOnlyAcceptsTheDelegationInputs() {
        var callbacks = ToolCallbacks.from(tool.forContext(context));
        assertThat(callbacks).hasSize(1);
        assertThat(callbacks[0].getToolDefinition().inputSchema())
                .contains("\"agentType\"", "\"description\"", "\"prompt\"")
                .doesNotContain("\"async\"", "\"userId\"", "\"sessionId\"", "\"sourceIp\"");
    }

    @Test void admissionFailureDoesNotLeakDiagnosticsOrRetry() {
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        when(service.delegate(same(context), any(), eq("task"), eq("prompt")))
                .thenThrow(new IllegalStateException("private diagnostic"));
        assertThat(tool.forContext(context).delegateTask("expert", "task", "prompt"))
                .contains("\"status\":\"OUTCOME_UNKNOWN\"", "\"retryable\":false")
                .doesNotContain("private diagnostic", "RUNNING", "\"executed\":false");
        verify(service).delegate(same(context), any(), eq("task"), eq("prompt"));
        verifyNoMoreInteractions(service);
    }
}
