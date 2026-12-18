package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-3 scheduler branches SECURITY_SCAN away from the SCRIPT occurrence path")
class AiSchedulerSecurityBranchTest {
    private final AiScheduledTaskRepository tasks = mock(AiScheduledTaskRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final TaskScheduler taskScheduler = mock(TaskScheduler.class);
    private final InspectExecutionService inspect = mock(InspectExecutionService.class);
    private final AiSecurityScanScheduleService securitySchedules = mock(AiSecurityScanScheduleService.class);
    private final AiScheduleOccurrenceService occurrences = mock(AiScheduleOccurrenceService.class);
    private final ScheduledScriptClaims claims = mock(ScheduledScriptClaims.class);
    private final AiSchedulerService scheduler = new AiSchedulerService(tasks, audit, taskScheduler,
            inspect, securitySchedules, mock(LiteUserAccess.class), occurrences, claims);

    @Test
    void securityPlanUsesTheTypedBranchAndNeverClaimsAScriptSlot() {
        AiScheduledTask task = task(AiScheduledTask.SECURITY_SCAN);
        when(tasks.findByEnabledTrueAndTaskTypeIgnoreCase(AiScheduledTask.SECURITY_SCAN)).thenReturn(List.of(task));
        when(tasks.activeSecurityVersion(5L)).thenReturn(1);
        when(tasks.findById(5L)).thenReturn(Optional.of(task));

        scheduler.init();
        var callback = ArgumentCaptor.forClass(Runnable.class);
        var trigger = ArgumentCaptor.forClass(Trigger.class);
        verify(taskScheduler).schedule(callback.capture(), trigger.capture());
        var planned = trigger.getValue().nextExecution(new org.springframework.scheduling.support.SimpleTriggerContext(
                java.time.Clock.fixed(Instant.parse("2027-11-07T01:00:00Z"), java.time.ZoneOffset.UTC)));
        callback.getValue().run();
        task.setDefinitionVersion(2);
        callback.getValue().run();
        task.setTaskType("inspect");
        callback.getValue().run();

        verify(securitySchedules).execute(task, planned, null);
        verifyNoInteractions(occurrences, claims, inspect);
    }

    @Test
    void scriptsHaveNoCronCallbacksAndTheStartupPassTerminates() {
        AiScheduledTask task = task("inspect");
        scheduler.scheduleTask(task);
        var legacy = new ScheduledScriptClaims.Candidate(5, 1, null);
        when(claims.uninitialized(0)).thenReturn(List.of(legacy));

        scheduler.scanScripts();
        scheduler.scanScripts();

        verify(claims).uninitialized(anyLong());
        verify(claims).claim(legacy);
        verify(claims, times(2)).due();
        verifyNoInteractions(taskScheduler, securitySchedules, inspect);
    }

    @Test
    void pausedManualSecurityScansUseTypedKeysAndRecheckCreator() {
        var task = task(AiScheduledTask.SECURITY_SCAN);
        task.setEnabled(false);
        when(tasks.findById(5L)).thenReturn(Optional.of(task));
        var manual = new AiSecurityScanScheduleService.ManualRun(7L, "security-manual:opaque");
        when(securitySchedules.prepareManual(5, 1, 7L, "same-key")).thenReturn(manual);
        Instant before = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        scheduler.executeScheduledTaskAsync(task, 7L, "same-key");
        var callback = ArgumentCaptor.forClass(Runnable.class);
        var requested = ArgumentCaptor.forClass(Instant.class);
        verify(taskScheduler).schedule(callback.capture(), requested.capture());
        assertThat(requested.getValue()).isBetween(before, Instant.now());
        callback.getValue().run();
        task.setDefinitionVersion(2);
        callback.getValue().run();
        task.setDefinitionVersion(1);
        task.setCreatedBy(8L);
        callback.getValue().run();
        verify(securitySchedules).execute(task, requested.getValue(), manual);
        verifyNoInteractions(claims, inspect, occurrences);
    }

    @Test void racingSecurityEditFailsTheRequestBeforeQueueing() {
        var task = task(AiScheduledTask.SECURITY_SCAN);
        when(securitySchedules.prepareManual(5, 1, 7L, "intent"))
                .thenThrow(new BusinessException(409, "SCHEDULE_DEFINITION_CHANGED"));
        assertThatThrownBy(() -> scheduler.executeScheduledTaskAsync(task, 7L, "intent"))
                .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_DEFINITION_CHANGED");
        verifyNoInteractions(taskScheduler, claims, inspect, occurrences);
    }

    @Test void corruptedZoneNeverRegistersAShanghaiFallback() {
        var task = task(AiScheduledTask.SECURITY_SCAN);
        task.setTimeZone("Not/ARegion");
        scheduler.scheduleTask(task);
        verifyNoInteractions(taskScheduler, securitySchedules);
    }

    @Test
    void legacyExecutorCannotStartScheduledWorkBeforeOwnerReview() {
        var task = task(AiScheduledTask.SECURITY_SCAN);
        task.setExecutionUserId(8L);
        scheduler.scheduleTask(task);
        assertThatThrownBy(() -> scheduler.executeScheduledTaskAsync(task, 7L, "test"))
                .isInstanceOf(BusinessException.class);

        verifyNoInteractions(taskScheduler, securitySchedules, occurrences, inspect, claims);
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
