package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.model.dto.AiExecutionRequest;
import com.easyshell.server.ai.model.vo.AiExecutionResult;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScriptExecuteToolTimeoutTest {

    @Test
    void defaultsToSixHundredSecondsWhenNoConfigExists() {
        AiExecutionService execution = mock(AiExecutionService.class);
        AgentRepository agents = mock(AgentRepository.class);
        when(agents.findActiveAgentIds(List.of("ag_1"))).thenReturn(List.of("ag_1"));
        when(execution.execute(any())).thenReturn(AiExecutionResult.executed("task_1"));

        var tool = new ScriptExecuteTool(execution, agents).forUser(1L, "127.0.0.1");
        tool.executeScript("du -sh /var", List.of("ag_1"), "scan disk", null);

        ArgumentCaptor<AiExecutionRequest> captor = ArgumentCaptor.forClass(AiExecutionRequest.class);
        verify(execution).execute(captor.capture());
        assertThat(captor.getValue().getTimeoutSeconds()).isEqualTo(600);
    }

    @Test
    void respectsConfiguredTaskDefaultTimeoutClampedWithinBounds() {
        AiExecutionService execution = mock(AiExecutionService.class);
        AgentRepository agents = mock(AgentRepository.class);
        SystemConfigRepository configs = mock(SystemConfigRepository.class);
        when(agents.findActiveAgentIds(List.of("ag_1"))).thenReturn(List.of("ag_1"));
        when(execution.execute(any())).thenReturn(AiExecutionResult.executed("task_2"));
        SystemConfig cfg = new SystemConfig();
        cfg.setConfigKey("task.default.timeout");
        cfg.setConfigValue("1200");
        when(configs.findByConfigKey("task.default.timeout")).thenReturn(Optional.of(cfg));

        var base = new ScriptExecuteTool(execution, agents);
        base.setSystemConfigRepositoryForTest(configs);
        base.forUser(1L, "127.0.0.1").executeScript("du -sh /var", List.of("ag_1"), "scan disk", null);

        ArgumentCaptor<AiExecutionRequest> captor = ArgumentCaptor.forClass(AiExecutionRequest.class);
        verify(execution).execute(captor.capture());
        assertThat(captor.getValue().getTimeoutSeconds()).isEqualTo(1200);
    }
}
