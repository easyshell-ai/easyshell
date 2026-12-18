package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.model.dto.AiExecutionRequest;
import com.easyshell.server.ai.model.vo.AiExecutionResult;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.TaskService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ToolAgentTargetsTest {
    private final AgentRepository agents = mock(AgentRepository.class);
    private final AiExecutionService execution = mock(AiExecutionService.class);
    private final TaskService tasks = mock(TaskService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final ScriptExecuteTool script = new ScriptExecuteTool(execution, agents).forUser(7L, "local");

    private TaskManageTool taskTool() {
        var tool = new TaskManageTool(tasks, agents, null);
        ReflectionTestUtils.setField(tool, "users", users);
        return tool.forUser(7L, "local");
    }

    @Test
    void bothToolsSubmitExactlyTheValidatedSnapshotInOrderIncludingDuplicates() {
        var input = new ArrayList<>(List.of(" b ", "\ta", "b"));
        when(agents.findActiveAgentIds(List.of("b", "a"))).thenAnswer(call -> {
            input.set(0, "not-validated");
            return List.of("a", "b");
        });
        when(execution.execute(any())).thenReturn(AiExecutionResult.executed("fixture"));
        when(tasks.createAndDispatch(any(), eq(7L))).thenReturn(new Task());

        script.executeScript("fixture", input, "check", null);
        taskTool().createTask("fixture", " b , ,\ta, b,", "check", 60);

        var scriptRequest = ArgumentCaptor.forClass(AiExecutionRequest.class);
        var taskRequest = ArgumentCaptor.forClass(TaskCreateRequest.class);
        verify(execution).execute(scriptRequest.capture());
        verify(tasks).createAndDispatch(taskRequest.capture(), eq(7L));
        assertThat(scriptRequest.getValue().getAgentIds()).containsExactly("b", "a", "b");
        assertThat(taskRequest.getValue().getAgentIds()).containsExactly("b", "a", "b");
        verify(agents, times(2)).findActiveAgentIds(List.of("b", "a"));
        verifyNoMoreInteractions(agents);
    }

    @Test
    void collationAliasesAndMissingIdsPreserveEachToolsInvalidInputFormatting() {
        when(agents.findActiveAgentIds(List.of("host", "Alias", "missing"))).thenReturn(List.of("host", "alias"));
        var ids = List.of("host", " Alias ", " missing", "Alias");
        assertThat(script.executeScript("fixture", ids, "check", null)).contains(":  Alias ,  missing, Alias");
        assertThat(taskTool().createTask("fixture", String.join(",", ids), "check", 60))
                .contains(": Alias, missing, Alias");
        verifyNoInteractions(execution, tasks);
    }

    @Test
    void absentTargetsAndInactiveAccountsNeverReachTargetLookupOrDispatch() {
        var tool = taskTool();
        script.executeScript("fixture", null, "check", null);
        script.executeScript("fixture", Arrays.asList("  ", null), "check", null);
        tool.createTask("fixture", null, "check", 60);
        tool.createTask("fixture", " , ,", "check", 60);
        when(users.requireActive(7L)).thenThrow(new BusinessException(403, "INACTIVE"));
        tool.createTask("fixture", "host", "check", 60);
        verifyNoInteractions(agents, execution, tasks);
    }

    @Test
    void dispatchDenialAfterSuccessfulLookupCannotBeConvertedIntoConfirmation() {
        when(agents.findActiveAgentIds(List.of("host"))).thenReturn(List.of("host"));
        when(tasks.createAndDispatch(any(), eq(7L))).thenThrow(new BusinessException(403, "RETIRED"));
        taskTool().createTask("fixture", " host ", "check", 60);
        verify(tasks).createAndDispatch(any(), eq(7L));
        verifyNoMoreInteractions(tasks);
    }
}
