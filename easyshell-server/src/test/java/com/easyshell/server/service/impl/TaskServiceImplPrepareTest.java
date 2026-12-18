package com.easyshell.server.service.impl;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Script;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TagService;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.TaskLogWebSocketHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class TaskServiceImplPrepareTest {
    private final TaskRepository tasks = mock(TaskRepository.class);
    private final JobRepository jobs = mock(JobRepository.class);
    private final ScriptAccess scripts = mock(ScriptAccess.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private final CommandRiskEngine risk = mock(CommandRiskEngine.class);
    private final TaskServiceImpl service = new TaskServiceImpl(
            tasks, jobs, scripts, agents, mock(TaskCounterService.class),
            mock(TaskLogWebSocketHandler.class), mock(AgentWebSocketHandler.class),
            mock(ClusterService.class), mock(TagService.class), risk, mock(AuditLogService.class),
            List.of(), mock(HostAclService.class), mock(HostIdentityService.class),
            mock(TaskTargetSnapshotRepository.class));

    @BeforeEach
    void onlyDisplayPreparation() {
        verifyNoInteractions(tasks, jobs);
    }

    @Test
    void batchSummariesUseOneReadBoundaryWithoutPreparingOrDispatchingTasks() {
        var confirmations = mock(DispatchConfirmationService.class);
        service.setConfirmationDependencies(confirmations, mock(LiteUserAccess.class));
        var ids = List.of("pending-a", "pending-b");
        var result = Map.of("pending-b", new TaskDetailVO.Confirmation("id", "invalid", null, null, false));
        when(confirmations.summaries(ids)).thenReturn(result);
        assertThat(service.confirmationSummaries(ids)).isEqualTo(result);
        verify(confirmations).summaries(ids);
        verifyNoMoreInteractions(confirmations);
        verifyNoInteractions(tasks, jobs, scripts, agents, risk);
    }

    @Test
    void resolvesLibraryContentSubstitutesParametersAndAssessesTheResult() {
        Script script = new Script();
        script.setContent("echo {{TOKEN}}");
        script.setScriptType("shell");
        when(scripts.requireRead(42L, 7L)).thenReturn(script);
        RiskAssessment assessment = RiskAssessment.of(RiskLevel.LOW, List.of());
        when(risk.assessScript("echo secret")).thenReturn(assessment);

        TaskCreateRequest request = new TaskCreateRequest();
        request.setScriptId(7L);
        request.setParameters(Map.of("TOKEN", "secret"));

        var prepared = service.prepare(request, 42L);

        assertThat(prepared.request().getScriptContent()).isEqualTo("echo secret");
        assertThat(prepared.request().getScriptId()).isNull();
        assertThat(prepared.request().getParameters()).isNull();
        assertThat(prepared.riskAssessment()).isSameAs(assessment);
        verify(scripts).requireRead(42L, 7L);
        verify(risk).assessScript("echo secret");
        verifyNoInteractions(tasks, jobs);
    }

    @Test
    void ambiguousLibraryAndInlineContentIsRejectedBeforeAssessment() {
        Script script = new Script();
        script.setContent("echo library");
        when(scripts.requireRead(42L, 7L)).thenReturn(script);
        TaskCreateRequest request = new TaskCreateRequest();
        request.setScriptId(7L);
        request.setScriptContent("echo forged");

        assertThatThrownBy(() -> service.prepare(request, 42L))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(400));
        verifyNoInteractions(risk, tasks, jobs);
    }

    @Test
    void missingParametersAreRejectedBeforeAssessment() {
        TaskCreateRequest request = new TaskCreateRequest();
        request.setScriptContent("echo {{A}} {{B}}");
        request.setParameters(Map.of("A", "one"));

        assertThatThrownBy(() -> service.prepare(request, 42L))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(400));
        verifyNoInteractions(risk, tasks, jobs);
    }

    @Test
    void blankContentReturnsNoAssessmentWithoutCreatingADispatchDecision() {
        TaskCreateRequest request = new TaskCreateRequest();

        var prepared = service.prepare(request, 42L);

        assertThat(prepared.riskAssessment()).isNull();
        verifyNoInteractions(risk, scripts, tasks, jobs);
    }
}
