package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.service.ChatModelFactory;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DelegateTaskCancellationTest {
    @Test
    void acceptedBackgroundTaskRunsWithoutParentScopeAfterParentCancellation() throws Exception {
        var config = mock(com.easyshell.server.ai.config.AgenticConfigService.class);
        when(config.getInt(anyString(), anyInt())).thenReturn(1);
        var background = new BackgroundTaskManager(config);
        var users = mock(com.easyshell.server.security.LiteUserAccess.class);
        org.springframework.test.util.ReflectionTestUtils.setField(background, "users", users);
        var agents = mock(AgentDefinitionRepository.class);
        var engine = mock(OrchestratorEngine.class);
        var models = mock(ChatModelFactory.class);
        var agent = new AgentDefinition();
        agent.setName("execute");
        when(agents.findByEnabledTrue()).thenReturn(List.of(agent));
        when(agents.findByNameAndEnabledTrue("execute")).thenReturn(Optional.of(agent));
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var exited = new java.util.concurrent.CompletableFuture<Void>();
        when(engine.executeAsSubAgent(agent, "prompt", models, 1L, "ip")).thenAnswer(call -> {
            assertThat(OrchestrationRun.current()).isNull();
            entered.countDown();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            exited.complete(null);
            return "independent result";
        });
        try {
            var parent = new OrchestrationRun();
            var tool = new DelegateTaskTool(agents, background, engine, models).forUser(1L, "ip");
            assertThat(parent.call(() -> tool.delegateTask("execute", "task", "prompt", true))).contains("task_");
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            parent.cancel();
            release.countDown();
            exited.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            release.countDown();
            ((java.util.concurrent.ExecutorService) org.springframework.test.util.ReflectionTestUtils.getField(background, "executor")).shutdownNow();
            ((java.util.concurrent.ExecutorService) org.springframework.test.util.ReflectionTestUtils.getField(background, "scheduler")).shutdownNow();
        }
    }
    @Test
    void acceptedAsyncHandoffIsIndependentAndSyncInheritsScope() {
        var agents = mock(AgentDefinitionRepository.class);
        var background = mock(BackgroundTaskManager.class);
        var engine = mock(OrchestratorEngine.class);
        var models = mock(ChatModelFactory.class);
        var agent = new AgentDefinition();
        agent.setName("execute");
        when(agents.findByEnabledTrue()).thenReturn(List.of(agent));
        when(agents.findByNameAndEnabledTrue("execute")).thenReturn(Optional.of(agent));
        var tool = new DelegateTaskTool(agents, background, engine, models).forUser(1L, "ip");
        var async = new OrchestrationRun();
        when(background.submit(agent, "prompt", engine, models, 1L, "ip")).thenAnswer(call -> {
            assertThat(OrchestrationRun.current()).isSameAs(async);
            return "accepted";
        });
        assertThat(async.call(() -> tool.delegateTask("execute", "task", "prompt", true))).contains("accepted");
        async.cancel();
        verify(background).submit(agent, "prompt", engine, models, 1L, "ip");
        verifyNoMoreInteractions(background);
        var sync = new OrchestrationRun();
        when(engine.executeAsSubAgent(agent, "prompt", models, 1L, "ip")).thenAnswer(call -> {
            assertThat(OrchestrationRun.current()).isSameAs(sync);
            sync.cancel();
            return "result";
        });
        sync.call(() -> tool.delegateTask("execute", "task", "prompt", false));
        assertThat(sync.isCancelled()).isTrue();
        assertThat(OrchestrationRun.current()).isNull();
    }
}
