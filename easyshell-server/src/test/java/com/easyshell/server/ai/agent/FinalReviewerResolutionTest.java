package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.orchestrator.ExecutionPlan;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FinalReviewerResolutionTest {
    @Test void finalReviewUsesSecuritySlotWithoutLegacyRowsAndPreservesParentContext() {
        var engine = mock(OrchestratorEngine.class);
        var definitions = mock(AgentDefinitionRepository.class);
        var config = mock(AgenticConfigService.class);
        when(config.getBoolean("ai.review.enabled", true)).thenReturn(true);
        var settings = mock(AgentDefinitionSettingsService.class);
        when(settings.resolve("security")).thenReturn(AgentDefinitionCatalog.defaults("security"));
        var reviewer = new ReviewerAgent(engine, definitions, mock(ChatModelFactory.class), config, null);
        reviewer.setAgentExecutionResolver(new AgentExecutionResolver(settings));
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
        when(engine.delegateSubAgent(any(), anyString(), eq("Plan review"), same(context))).thenReturn("PASS");
        assertThat(reviewer.review(ExecutionPlan.builder().steps(List.of()).build(), "review", context)).isEqualTo("PASS");
        var captured = org.mockito.ArgumentCaptor.forClass(AgentDefinition.class);
        verify(engine).delegateSubAgent(captured.capture(), anyString(), eq("Plan review"), same(context));
        assertThat(captured.getValue().getName()).isEqualTo("security");
        assertThat(captured.getValue().getSystemPrompt()).isEqualTo(AgentDefinitionCatalog.defaults("security").systemPrompt());
        verifyNoInteractions(definitions);
        verify(settings).resolve("security");
    }
}
