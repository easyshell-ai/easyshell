package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-3 scheduler branches SECURITY_SCAN away from the SCRIPT occurrence path")
class AiSchedulerSecurityBranchTest {
    private final AiScheduledTaskRepository tasks = mock(AiScheduledTaskRepository.class);
    private final AiInspectReportRepository reports = mock(AiInspectReportRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final TaskScheduler taskScheduler = mock(TaskScheduler.class);
    private final SensitiveDataFilter filter = mock(SensitiveDataFilter.class);
    private final ScheduledTaskNotifier notifier = mock(ScheduledTaskNotifier.class);
    private final InspectExecutionService inspect = mock(InspectExecutionService.class);
    private final ScheduledTargetResolver targetResolver = mock(ScheduledTargetResolver.class);
    private final AiSecurityScanScheduleService securitySchedules = mock(AiSecurityScanScheduleService.class);
    private final AiScheduleOccurrenceService occurrences = mock(AiScheduleOccurrenceService.class);
    private final AiSchedulerService scheduler = new AiSchedulerService(tasks, reports, audit,
            taskScheduler, filter, notifier, inspect, targetResolver, securitySchedules);

    @BeforeEach
    void setup() {
        org.springframework.test.util.ReflectionTestUtils.setField(scheduler, "occurrences", occurrences);
    }

    @Test
    void securityPlanUsesTheTypedBranchAndNeverClaimsAScriptSlot() {
        AiScheduledTask task = task(AiScheduledTask.SECURITY_SCAN);
        when(tasks.findById(5L)).thenReturn(Optional.of(task));

        scheduler.executeScheduledTask(5L);

        verify(securitySchedules).execute(task, false, null);
        verifyNoInteractions(occurrences, targetResolver, inspect);
    }

    @Test
    void legacyScriptPlanStillUsesTheExistingOccurrenceClaim() {
        AiScheduledTask task = task("inspect");
        when(tasks.findById(5L)).thenReturn(Optional.of(task));
        when(occurrences.claim(5L, "UTC", false)).thenReturn(null);

        scheduler.executeScheduledTask(5L);

        verify(occurrences).claim(5L, "UTC", false);
        verifyNoInteractions(securitySchedules, inspect);
    }

    @Test
    void legacyExecutorCannotStartScheduledWorkBeforeOwnerReview() {
        var task = task(AiScheduledTask.SECURITY_SCAN);
        task.setExecutionUserId(8L);
        when(tasks.findById(5L)).thenReturn(Optional.of(task));

        scheduler.scheduleTask(task);
        scheduler.executeScheduledTask(5L);

        verifyNoInteractions(taskScheduler, securitySchedules, occurrences, inspect);
    }

    private static AiScheduledTask task(String type) {
        AiScheduledTask task = new AiScheduledTask();
        task.setId(5L);
        task.setName("plan");
        task.setTaskType(type);
        task.setCronExpression("0 0 3 * * *");
        task.setTimeZone("UTC");
        task.setTargetType("agent");
        task.setTargetIds("host-1");
        task.setEnabled(true);
        task.setCreatedBy(7L);
        return task;
    }
}
