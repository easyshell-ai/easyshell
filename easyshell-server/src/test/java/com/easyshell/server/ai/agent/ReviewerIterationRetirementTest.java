package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.orchestrator.ExecutionPlan;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.MessageSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReviewerIterationRetirementTest {
    @Test void reviewDelegatesWithTrustedContextWithoutReadingOrRewritingIterationLimits() {
        var engine = mock(OrchestratorEngine.class);
        var repository = mock(AgentDefinitionRepository.class);
        var config = mock(AgenticConfigService.class);
        var definition = new AgentDefinition();
        definition.setName("security");
        definition.setMaxIterations(1);
        var context = mock(AiToolContext.class);
        when(config.getBoolean("ai.review.enabled", true)).thenReturn(true);
        when(engine.delegateSubAgent(same(definition), anyString(), eq("Plan review"), same(context)))
                .thenReturn("PASS");
        var reviewer = new ReviewerAgent(engine, repository, mock(ChatModelFactory.class), config, mock(MessageSource.class));
        var resolver = mock(AgentExecutionResolver.class);
        when(resolver.delegation("reviewer", null)).thenReturn(definition);
        reviewer.setAgentExecutionResolver(resolver);

        assertEquals("PASS", reviewer.review(new ExecutionPlan(), "检查计划", context));

        verify(engine).delegateSubAgent(same(definition), contains("检查计划"), eq("Plan review"), same(context));
        verify(config).getBoolean("ai.review.enabled", true);
        verifyNoMoreInteractions(config);
        assertEquals(1, definition.getMaxIterations());
        verifyNoInteractions(repository);
    }
}
