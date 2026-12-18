package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.TaskService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class InspectExecutionServiceTest {
    @Test
    void usesTheOrdinaryRiskGateAndKeepsAllFiftyTargetsWhenDisplayFieldsAreTooLong() {
        var tasks = mock(TaskService.class);
        var reports = mock(AiInspectReportRepository.class);
        var confirmations = mock(DispatchConfirmationService.class);
        var binding = mock(ScheduledExecutionBinding.class);
        var transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var scheduled = new AiScheduledTask();
        scheduled.setId(7L);
        scheduled.setCreatedBy(42L);
        scheduled.setName("a".repeat(122) + "\uD83D\uDE80" + "more");
        scheduled.setTaskType("custom");
        scheduled.setScriptTemplate("echo test");
        scheduled.setTargetType("agent");
        var agents = IntStream.range(0, 50).mapToObj(i -> "host-" + "x".repeat(55) + i).toList();
        scheduled.setTargetIds(String.join(",", agents));
        var snapshot = new ScheduledScriptTargets.Snapshot("agent", agents,
                agents.stream().map(id -> new Target(id, 1)).toList(), List.of(), "fixture");
        var scope = new ScheduledExecutionBinding.Scope("slot", 7, "cron:1", 1,
                ScheduledScriptIntent.of(scheduled, false, "echo test"), snapshot);
        when(binding.claim("slot")).thenReturn(new ScheduledExecutionBinding.Locked(scheduled, scope, null));
        when(binding.dispatch(eq(scope), any())).thenAnswer(call -> call.<Supplier<Task>>getArgument(1).get());
        var task = new Task();
        task.setId("task-1");
        when(tasks.createAndDispatch(any(), eq(42L))).thenReturn(task);
        when(reports.saveAndFlush(any(AiInspectReport.class))).thenAnswer(call -> {
            AiInspectReport report = call.getArgument(0);
            report.setId(9L);
            return report;
        });

        var execution = new InspectExecutionService(tasks, reports, confirmations, binding, transactions).create("slot");
        var request = ArgumentCaptor.forClass(TaskCreateRequest.class);
        verify(tasks).createAndDispatch(request.capture(), eq(42L));
        verifyNoMoreInteractions(tasks);
        verifyNoInteractions(confirmations);
        assertThat(request.getValue().getName()).isEqualTo("[定时] " + "a".repeat(122));
        assertThat(request.getValue().getAgentIds()).containsExactlyElementsOf(agents);
        assertThat(execution.report().getTargetSummary()).contains("50").hasSizeLessThanOrEqualTo(512);
        assertThat(execution.report().getTaskName()).isEqualTo(scheduled.getName());
        verify(binding).bind(scope, 9L, "task-1", false);
    }
}
