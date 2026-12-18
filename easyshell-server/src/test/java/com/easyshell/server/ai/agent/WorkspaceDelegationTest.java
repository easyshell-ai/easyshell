package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkspaceDelegationTest {
    @ParameterizedTest
    @ValueSource(strings = {"expert", "operations", "security"})
    void persistentSubmissionFreezesSlotAndAlwaysReturnsImmediately(String key) {
        var settings = mock(AgentDefinitionSettingsService.class);
        var resolver = new AgentExecutionResolver(settings);
        when(settings.resolve(key)).thenReturn(new AgentDefinitionCatalog.Slot(
                key, "custom name", "custom prompt", "openai", "custom model", true, true));
        var service = mock(AiDelegatedSessionService.class);
        var context = new AiToolContext(1L, "ip", "parent", new AiToolContext.Global());
        when(service.delegate(eq(context), any(), eq("description"), eq("task prompt")))
                .thenReturn(new AiDelegatedSessionService.Result("child", "task-test", "RUNNING", ""));
        var tool = new DelegateTaskTool(resolver, service);

        assertThat(tool.forContext(context).delegateTask(key, "description", "task prompt"))
                .contains("task-test", "\"status\":\"RUNNING\"", "background-result");
        var captured = ArgumentCaptor.forClass(AgentDefinition.class);
        verify(service).delegate(same(context), captured.capture(), eq("description"), eq("task prompt"));
        AgentDefinition frozen = captured.getValue();
        when(settings.resolve(key)).thenReturn(AgentDefinitionCatalog.defaults(key));
        assertThat(frozen.getName()).isEqualTo(key);
        assertThat(frozen.getDisplayName()).isEqualTo("custom name");
        assertThat(frozen.getMode()).isEqualTo("subagent");
        assertThat(frozen.getSystemPrompt()).isEqualTo("custom prompt");
        assertThat(frozen.getModelProvider()).isEqualTo("openai");
        assertThat(frozen.getModelName()).isEqualTo("custom model");
        assertThat(frozen.getPermissions()).contains("*");
        verify(settings).resolve(key);
        verifyNoMoreInteractions(service);
    }
}
