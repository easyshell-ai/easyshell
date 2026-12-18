package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DelegateTaskCancellationTest {
    @Test
    void missingPersistentServicePreventsToolConstruction() {
        var resolver = mock(AgentExecutionResolver.class);
        assertThatNullPointerException().isThrownBy(() -> new DelegateTaskTool(resolver, null));
        verifyNoInteractions(resolver);
    }

    @Test
    void handoffRetainsParentRunAndTrustedContext() {
        var settings = mock(AgentDefinitionSettingsService.class);
        when(settings.resolve("operations")).thenReturn(AgentDefinitionCatalog.defaults("operations"));
        var service = mock(AiDelegatedSessionService.class);
        var parent = new OrchestrationRun();
        var context = new AiToolContext(1L, "ip", "parent", new AiToolContext.Global());
        var tool = new DelegateTaskTool(new AgentExecutionResolver(settings), service);
        when(service.delegate(same(context), any(), eq("task"), eq("prompt"))).thenAnswer(call -> {
            assertThat(OrchestrationRun.current()).isSameAs(parent);
            parent.cancel();
            return new AiDelegatedSessionService.Result("child", "accepted", "RUNNING", "");
        });
        assertThat(parent.call(() -> tool.forContext(context).delegateTask("operations", "task", "prompt")))
                .contains("accepted");
        assertThat(parent.isCancelled()).isTrue();
        assertThat(OrchestrationRun.current()).isNull();
        verify(service).delegate(same(context), any(), eq("task"), eq("prompt"));
        verifyNoMoreInteractions(service);
    }
}
