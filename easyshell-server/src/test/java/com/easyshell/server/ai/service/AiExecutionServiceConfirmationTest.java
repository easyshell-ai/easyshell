package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiExecutionRequest;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiExecutionServiceConfirmationTest {
    private static void injectUsers(AiExecutionService service) {
        var users = mock(com.easyshell.server.security.LiteUserAccess.class);
        var user = new com.easyshell.server.model.entity.User(); user.setId(42L); user.setUsername("alice");
        when(users.requireActive(42L)).thenReturn(user); service.setLiteUsers(users);
    }
    @Test void missingParametersFailBeforeAssessmentOrDispatch() {
        var risks = mock(CommandRiskEngine.class); var tasks = mock(TaskService.class);
        var service = new AiExecutionService(risks, tasks, mock(TaskRepository.class), mock(AuditLogService.class), new ObjectMapper());
        injectUsers(service);
        var request = new AiExecutionRequest(); request.setUserId(42L);
        request.setScriptContent("echo {{A}} {{B}}"); request.setParameters(Map.of("A", "one"));
        assertThatThrownBy(() -> service.execute(request)).isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        verifyNoInteractions(risks, tasks);
    }
    @Test void lowAndHighRenderParametersOnceAndBannedNeverOffersConfirmation() {
        for (var level : List.of(RiskLevel.LOW, RiskLevel.HIGH, RiskLevel.BANNED)) {
            var risks = mock(CommandRiskEngine.class);
            var tasks = mock(TaskService.class);
            var repository = mock(TaskRepository.class);
            var audit = mock(AuditLogService.class);
            var service = new AiExecutionService(risks, tasks, repository, audit, new ObjectMapper());
            injectUsers(service);
            AiExecutionRequest request = new AiExecutionRequest();
            request.setScriptContent("echo {{A}}"); request.setParameters(Map.of("A", "{{B}}", "B", "twice"));
            request.setUserId(42L); request.setAgentIds(List.of("host"));
            when(risks.assessScript("echo {{B}}")).thenReturn(RiskAssessment.of(level, List.of()));
            Task task = new Task(); task.setId("task-" + level);
            if (level == RiskLevel.LOW) {
                when(tasks.createAndDispatch(any(), eq(42L))).thenAnswer(inv -> {
                    TaskCreateRequest r = inv.getArgument(0);
                    assertThat(r.getScriptContent()).isEqualTo("echo {{B}}"); assertThat(r.getParameters()).isNull();
                    return task;
                });
            } else if (level == RiskLevel.HIGH) {
                when(tasks.submitForConfirmation(any(), eq(42L), eq("ai_auto"), isNull())).thenAnswer(inv -> {
                    TaskCreateRequest r = inv.getArgument(0);
                    assertThat(r.getScriptContent()).isEqualTo("echo {{B}}"); assertThat(r.getParameters()).isNull();
                    return task;
                });
            }
            var result = service.execute(request);
            if (level == RiskLevel.BANNED) {
                assertThat(result.getStatus()).isEqualTo("rejected"); verifyNoInteractions(tasks, repository);
            } else assertThat(result.getTaskId()).isEqualTo(task.getId());
        }
    }
}
