package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.adaptive.ToolSetSelector;
import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentExecutionResolver;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.agent.ReviewerAgent;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.MessageSource;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlanDelegationResumeTest {
    @Test
    void resumeSkipsCompletedStepsAndExecutesTheWaitingStepWithTheChildResult() {
        var config = mock(AgenticConfigService.class);
        when(config.get("ai.plan.failure-strategy", "ask_user")).thenReturn("ask_user");
        when(config.getInt(eq("ai.plan.max-step-retries"), anyInt())).thenReturn(0);
        when(config.getInt(eq("ai.plan.max-parallel-tasks"), anyInt())).thenReturn(2);
        when(config.getBoolean(eq("ai.plan.summary-enabled"), eq(true))).thenReturn(false);
        when(config.getBoolean(eq("ai.review.enabled"), eq(true))).thenReturn(false);
        var engine = mock(OrchestratorEngine.class);
        var resolver = mock(AgentExecutionResolver.class);
        var agent = new AgentDefinition();
        agent.setName("operations");
        when(resolver.delegation(eq("operations"), isNull())).thenReturn(agent);
        when(engine.delegateSubAgent(any(), anyString(), anyString(), any(OrchestratorRequest.class), eq(true))).thenReturn("next");
        var executor = new PlanExecutor(engine, mock(ChatModelFactory.class),
                mock(AgentDefinitionRepository.class), config, mock(MessageSource.class),
                mock(ReviewerAgent.class), mock(DagExecutor.class));
        executor.setAgentExecutionResolver(resolver);
        var request = new OrchestratorRequest();
        request.setSessionId("parent"); request.setUserId(7L); request.setSourceIp("ip");
        request.setToolContext(new AiToolContext(7L, "ip", "parent", new AiToolContext.Global()));
        request.setRun(new OrchestrationRun());
        var plan = ExecutionPlan.builder().summary("plan").steps(List.of(
                ExecutionPlan.PlanStep.builder().index(0).description("first").agent("operations").build(),
                ExecutionPlan.PlanStep.builder().index(1).description("waiting").agent("operations").build(),
                ExecutionPlan.PlanStep.builder().index(2).description("last").agent("operations").build())).build();
        var events = new ArrayList<AgentEvent>();

        Flux.<AgentEvent>create(sink -> {
            executor.executePlanFromStep(plan, request, sink,
                    new java.util.concurrent.atomic.AtomicBoolean(false), 1,
                    "{\"status\":\"COMPLETED\",\"content\":\"child answer\"}");
            sink.complete();
        }).doOnNext(events::add).blockLast();

        assertThat(plan.getSteps().get(0).getStatus()).isEqualTo("pending");
        assertThat(plan.getSteps().get(1).getStatus()).isEqualTo("completed");
        assertThat(plan.getSteps().get(1).getResult()).isEqualTo("child answer");
        assertThat(plan.getSteps().get(2).getStatus()).isEqualTo("completed");
        assertThat(plan.getSteps().get(2).getResult()).isEqualTo("next");
        verify(engine, times(1)).delegateSubAgent(any(), anyString(), anyString(), any(OrchestratorRequest.class), eq(true));
        assertThat(events).anyMatch(event -> event.getType() == AgentEvent.Type.STEP_COMPLETE);
    }
}
