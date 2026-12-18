package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.DispatchProvenanceService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScriptExecuteToolScopeChangedTest {
    @Test
    void staleResourceScopeProducesAStopAndRestartMessageInsteadOfAnUnknownFailure() {
        AiExecutionService execution = mock(AiExecutionService.class);
        AgentRepository agents = mock(AgentRepository.class);
        when(agents.findActiveAgentIds(List.of("h"))).thenReturn(List.of("h"));
        when(execution.execute(any()))
                .thenThrow(new BusinessException(409, DispatchProvenanceService.SCOPE_CHANGED, "Dispatch source retired"))
                .thenThrow(new BusinessException(409, "Dispatch source or resource scope changed or unavailable"));
        var tool = new ScriptExecuteTool(execution, agents).forUser(1L, "127.0.0.1");

        String result = tool.executeScript("df -h", List.of("h"), "disk check", null);

        assertThat(result).contains("资源成员已变化", "新建会话").doesNotContain("Dispatch source");
        assertThat(tool.executeScript("df -h", List.of("h"), "disk check", null)).doesNotContain("新建会话");
    }
}
