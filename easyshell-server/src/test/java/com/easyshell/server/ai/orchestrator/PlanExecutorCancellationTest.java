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
        when(engine.executeAsSubAgent(any(), anyString(), any(), anyLong(), any())).thenAnswer(invocation -> {
            run.cancel();
            return "late";
        });
        PlanExecutor executor = new PlanExecutor(engine, mock(ChatModelFactory.class), agents, config,
                null, reviewer, mock(DagExecutor.class));
        var first = ExecutionPlan.PlanStep.builder().index(0).agent("execute").description("first").build();
        var next = ExecutionPlan.PlanStep.builder().index(1).agent("execute").description("next").build();
        try {
            run.start(Runnable::run, () -> executor.executePlan(ExecutionPlan.builder().steps(List.of(first, next)).build(),
                    request, mock(FluxSink.class), cancelled));
            run.quiescence().get(1, TimeUnit.SECONDS);
            assertThat(first.getResult()).isNull();
            assertThat(next.getResult()).isNull();
            verify(engine, times(1)).executeAsSubAgent(any(), anyString(), any(), anyLong(), any());
            verifyNoInteractions(reviewer);
        } finally {
            ((ExecutorService) org.springframework.test.util.ReflectionTestUtils.getField(executor, "parallelExecutor")).shutdownNow();
        }
    }
}
