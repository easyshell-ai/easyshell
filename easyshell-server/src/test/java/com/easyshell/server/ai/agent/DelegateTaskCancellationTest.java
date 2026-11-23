package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DelegateTaskCancellationTest {
    @Test
    void missingPersistentServiceCannotFallBackToUnparentedBackgroundExecution() {
        var background = mock(BackgroundTaskManager.class);
        var agents = mock(AgentDefinitionRepository.class);
        var engine = mock(OrchestratorEngine.class);
        var models = mock(ChatModelFactory.class);
        var parent = new OrchestrationRun();
        var tool = new DelegateTaskTool(agents, background, engine, models);
        var settings = mock(AgentDefinitionSettingsService.class);
        when(settings.resolve("operations")).thenReturn(AgentDefinitionCatalog.defaults("operations"));
        tool.setAgentExecutionResolver(new AgentExecutionResolver(settings));
        assertThat(parent.call(() -> tool.forUser(1L, "ip").delegateTask("operations", "task", "prompt", true)))
                .contains("持久委派服务不可用");
        verifyNoInteractions(agents, background, engine, models);
        parent.cancel();
    }
    @Test
    void handoffRetainsParentRunAndTrustedContext() {
      for (boolean async : new boolean[]{true, false}) {
        var agents = mock(AgentDefinitionRepository.class);
        var background = mock(BackgroundTaskManager.class);
        var engine = mock(OrchestratorEngine.class);
        var models = mock(ChatModelFactory.class);
        var settings = mock(AgentDefinitionSettingsService.class);
        when(settings.resolve("operations")).thenReturn(AgentDefinitionCatalog.defaults("operations"));
        var service = mock(AiDelegatedSessionService.class);
        var parent = new OrchestrationRun();
        var context = new AiToolContext(1L, "ip", "parent", new AiToolContext.Global());
        var tool = new DelegateTaskTool(agents, background, engine, models);
        tool.setAgentExecutionResolver(new AgentExecutionResolver(settings));
        tool.setDelegatedSessions(service);
        when(service.delegate(same(context), any(), eq("task"), eq("prompt"), eq(false), eq(true))).thenAnswer(call -> {
            assertThat(OrchestrationRun.current()).isSameAs(parent);
            parent.cancel();
            return new AiDelegatedSessionService.Result("child", "accepted", "CANCELLED", "");
        });
        assertThat(parent.call(() -> tool.forContext(context).delegateTask("operations", "task", "prompt", async))).contains("accepted");
        assertThat(parent.isCancelled()).isTrue();
        assertThat(OrchestrationRun.current()).isNull();
        verify(service).delegate(same(context), any(), eq("task"), eq("prompt"), eq(false), eq(true));
        verifyNoInteractions(agents, background, engine);
      }
    }
}
