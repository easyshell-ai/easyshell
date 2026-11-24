package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkspaceDelegationTest {
    @ParameterizedTest
    @ValueSource(strings = {"expert", "operations", "security"})
    void persistentSubmissionFreezesSlotAndAlwaysReturnsImmediately(String key) {
      for (boolean async : new boolean[]{true, false}) {
        var repository = mock(AgentDefinitionRepository.class);
        var background = mock(BackgroundTaskManager.class);
        var engine = mock(OrchestratorEngine.class);
        var factory = mock(ChatModelFactory.class);
        var settings = mock(AgentDefinitionSettingsService.class);
        var resolver = new AgentExecutionResolver(settings);
        when(settings.resolve(key)).thenReturn(new AgentDefinitionCatalog.Slot(
                key, "custom name", "custom prompt", "openai", "custom model", true, true));
        var service = mock(AiDelegatedSessionService.class);
        var context = new AiToolContext(1L, "ip", "parent", new AiToolContext.Global());
        when(service.delegate(eq(context), any(), eq("description"), eq("task prompt"), eq(true), eq(true)))
                .thenReturn(new AiDelegatedSessionService.Result("child", "task-test", "RUNNING", ""));
        var tool = new DelegateTaskTool(repository, background, engine, factory);
        tool.setAgentExecutionResolver(resolver);
        tool.setDelegatedSessions(service);

        assertThat(tool.forContext(context).delegateTask(key, "description", "task prompt", async))
                .contains("task-test", "\"status\":\"RUNNING\"", "background-result");
        var captured = ArgumentCaptor.forClass(AgentDefinition.class);
        verify(service).delegate(same(context), captured.capture(), eq("description"), eq("task prompt"), eq(true), eq(true));
        AgentDefinition frozen = captured.getValue();
        when(settings.resolve(key)).thenReturn(AgentDefinitionCatalog.defaults(key));
        assertThat(resolver.delegation(frozen.getName(), frozen)).isSameAs(frozen);
        assertThat(frozen.getSystemPrompt()).isEqualTo("custom prompt");
        assertThat(frozen.getModelProvider()).isEqualTo("openai");
        assertThat(frozen.getModelName()).isEqualTo("custom model");
        assertThat(frozen.getPermissions()).contains("*");
        verify(settings).resolve(key);
        verifyNoInteractions(repository, background, engine);
      }
    }
}
