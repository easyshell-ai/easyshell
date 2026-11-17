package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackgroundContextDelegationTest {
    @Test void backgroundCarriesExactParentContextAndLifetimeAndRejectsOldEntry() throws Exception {
        var config = mock(AgenticConfigService.class);
        when(config.getInt(anyString(), anyInt())).thenReturn(1);
        var manager = new BackgroundTaskManager(config);
        org.springframework.test.util.ReflectionTestUtils.setField(manager, "users",
                mock(com.easyshell.server.security.LiteUserAccess.class));
        var engine = mock(OrchestratorEngine.class);
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
        var parent = new OrchestrationRun();
        var entered = new CountDownLatch(1);
        var definition = new AgentDefinition();
        definition.setName("expert");
        when(engine.delegateSubAgent(definition, "prompt", "expert", context)).thenAnswer(call -> {
            assertThat(OrchestrationRun.current()).isSameAs(parent);
            entered.countDown();
            return "answer";
        });
        try {
            parent.call(() -> manager.submit(definition, "prompt", engine, context));
            parent.finishScheduling();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            parent.quiescence().get(5, TimeUnit.SECONDS);
            verify(engine).delegateSubAgent(same(definition), eq("prompt"), eq("expert"), same(context));
            assertThatThrownBy(() -> manager.submit(definition, "prompt", engine, null, 7L, "ip"))
                    .hasMessageContaining("Trusted parent");
        } finally {
            parent.cancel();
            manager.shutdown();
        }
    }
}
