package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.agent.ReviewerAgent;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.service.ChatModelFactory;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.FluxSink;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlanExecutorCancellationTest {
    @Test
    void finalPlanStepExecutesOperationsSlotWithoutLegacyRows() throws Exception {
        var engine = mock(OrchestratorEngine.class);
        var definitions = mock(AgentDefinitionRepository.class);
        var config = mock(AgenticConfigService.class);
        when(config.getInt(anyString(), anyInt())).thenAnswer(call -> call.getArgument(1));
        var settings = mock(com.easyshell.server.ai.agent.AgentDefinitionSettingsService.class);
        when(settings.resolve("operations")).thenReturn(com.easyshell.server.ai.agent.AgentDefinitionCatalog.defaults("operations"));
        var executor = new PlanExecutor(engine, mock(ChatModelFactory.class), definitions, config, null,
                mock(ReviewerAgent.class), mock(DagExecutor.class));
        executor.setAgentExecutionResolver(new com.easyshell.server.ai.agent.AgentExecutionResolver(settings));
        var request = new OrchestratorRequest();
        request.setRun(new OrchestrationRun());
        when(engine.delegateSubAgent(any(), anyString(), eq("inspect"), same(request), eq(true))).thenReturn("done");
        var step = ExecutionPlan.PlanStep.builder().index(1).agent("execute").description("inspect").build();
        try {
            executor.executePlan(ExecutionPlan.builder().steps(List.of(step)).build(), request,
                    mock(FluxSink.class), new AtomicBoolean());
            assertThat(step.getStatus()).isEqualTo("completed");
            assertThat(step.getResult()).isEqualTo("done");
            var captured = org.mockito.ArgumentCaptor.forClass(AgentDefinition.class);
            verify(engine).delegateSubAgent(captured.capture(), anyString(), eq("inspect"), same(request), eq(true));
            assertThat(captured.getValue().getName()).isEqualTo("operations");
            verifyNoInteractions(definitions);
        } finally {
            ((ExecutorService) org.springframework.test.util.ReflectionTestUtils.getField(executor, "parallelExecutor")).shutdownNow();
        }
    }

    @Test
    void cancellationDuringStepPreventsRetryNextStepReviewAndLateResult() throws Exception {
        OrchestratorEngine engine = mock(OrchestratorEngine.class);
        AgentDefinitionRepository agents = mock(AgentDefinitionRepository.class);
        AgenticConfigService config = mock(AgenticConfigService.class);
        ReviewerAgent reviewer = mock(ReviewerAgent.class);
        when(config.getInt(anyString(), anyInt())).thenAnswer(invocation -> invocation.getArgument(1));
        when(config.getBoolean(anyString(), anyBoolean())).thenReturn(true);
        when(agents.findByNameAndEnabledTrue(anyString())).thenReturn(Optional.of(new AgentDefinition()));
        OrchestrationRun run = new OrchestrationRun();
        AtomicBoolean cancelled = new AtomicBoolean();
        run.onCancel(() -> cancelled.set(true));
        OrchestratorRequest request = new OrchestratorRequest();
        request.setRun(run);
        request.setUserId(1L);
        when(engine.delegateSubAgent(any(), anyString(), anyString(), eq(request), anyBoolean())).thenAnswer(invocation -> {
            run.cancel();
            return "late";
        });
        PlanExecutor executor = new PlanExecutor(engine, mock(ChatModelFactory.class), agents, config,
                null, reviewer, mock(DagExecutor.class));
        var settings = mock(com.easyshell.server.ai.agent.AgentDefinitionSettingsService.class);
        when(settings.resolve("operations")).thenReturn(com.easyshell.server.ai.agent.AgentDefinitionCatalog.defaults("operations"));
        executor.setAgentExecutionResolver(new com.easyshell.server.ai.agent.AgentExecutionResolver(settings));
        var first = ExecutionPlan.PlanStep.builder().index(0).agent("execute").description("first").build();
        var next = ExecutionPlan.PlanStep.builder().index(1).agent("execute").description("next").build();
        try {
            run.start(Runnable::run, () -> executor.executePlan(ExecutionPlan.builder().steps(List.of(first, next)).build(),
                    request, mock(FluxSink.class), cancelled));
            run.quiescence().get(1, TimeUnit.SECONDS);
            assertThat(first.getResult()).isNull();
            assertThat(next.getResult()).isNull();
            verify(engine, times(1)).delegateSubAgent(any(), anyString(), anyString(), eq(request), anyBoolean());
            verifyNoInteractions(reviewer);
        } finally {
            ((ExecutorService) org.springframework.test.util.ReflectionTestUtils.getField(executor, "parallelExecutor")).shutdownNow();
        }
    }
}
