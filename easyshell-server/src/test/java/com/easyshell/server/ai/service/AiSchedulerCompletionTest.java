package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.scheduling.TaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AiSchedulerCompletionTest {
    private final AiScheduledTaskRepository schedules = mock(AiScheduledTaskRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiScheduleOccurrenceService occurrences = mock(AiScheduleOccurrenceService.class);
    private final ScheduledScriptClaims claims = mock(ScheduledScriptClaims.class);
    private final InspectExecutionService inspect = mock(InspectExecutionService.class);
    private final AiSchedulerService scheduler = new AiSchedulerService(schedules, audit, mock(TaskScheduler.class),
            inspect, mock(AiSecurityScanScheduleService.class), mock(LiteUserAccess.class), occurrences, claims);
    private final AiScheduledTask task = new AiScheduledTask();

    @BeforeEach void prepare() {
        task.setId(7L);
        task.setCreatedBy(12L);
        task.setTaskType("custom");
        task.setScriptTemplate("echo ok");
        task.setEnabled(false);
        var intent = ScheduledScriptIntent.of(task, true, "echo ok");
        when(claims.manual(7, 1, 12L, "one")).thenReturn("occ");
        when(claims.pending("occ")).thenReturn(new ScheduledScriptClaims.Pending(7, intent));
    }

    @AfterEach void shutdown() {
        scheduler.destroy();
    }

    @ParameterizedTest
    @ValueSource(strings = {"running", "pending_confirmation"})
    void bookkeepingFailureCannotTurnCommittedExecutionOrConfirmationIntoFailed(String status) {
        var report = new AiInspectReport();
        report.setStatus(status);
        var execution = new Task();
        execution.setId("task_1");
        Thread caller = Thread.currentThread();
        when(inspect.create("occ")).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isNotSameAs(caller);
            return new InspectExecutionService.Execution(execution, report);
        });
        doThrow(new IllegalStateException("audit unavailable")).when(audit)
                .log(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(), isNull(), anyString());
        scheduler.executeScheduledTaskAsync(task, 12L, "one");
        verify(audit, timeout(5000)).log(eq(12L), anyString(), anyString(),
                eq("ai_scheduled_task"), eq("7"), contains("occurrence=occ"), isNull(), anyString());
        verifyNoInteractions(occurrences, schedules);
        assertThat(report.getStatus()).isEqualTo(status);
    }

    @Test void failedSigningSurfacesTheSafeReasonWithoutTheDiagnostic() {
        when(inspect.create("occ")).thenThrow(new BusinessException(503, "DISPATCH_CONFIRMATION_UNAVAILABLE", "SCHEDULE_TARGET_BUSY"));
        scheduler.executeScheduledTaskAsync(task, 12L, "one");
        verify(occurrences, timeout(5000)).failUnbound("occ", "DISPATCH_CONFIRMATION_UNAVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SCHEDULE_TARGET_BUSY", "DISPATCH_CONFIRMATION_UNAVAILABLE: private detail"})
    void diagnosticTextCannotSelectAnOccurrenceReason(String diagnostic) {
        when(inspect.create("occ")).thenThrow(new BusinessException(503, diagnostic));
        scheduler.executeScheduledTaskAsync(task, 12L, "one");
        verify(occurrences, timeout(5000)).failUnbound("occ", "SUBMISSION_FAILED");
    }

    @Test void exceptionAfterBindingCanOnlyAttemptAnUnboundCompareAndSet() {
        when(inspect.create("occ")).thenThrow(new IllegalStateException("post-commit callback"));
        when(occurrences.failUnbound("occ", "SUBMISSION_FAILED")).thenReturn(false);
        scheduler.executeScheduledTaskAsync(task, 12L, "one");
        verify(audit, timeout(5000)).log(eq(12L), anyString(), eq("SCHEDULED_TASK_BOOKKEEPING"),
                anyString(), eq("7"), anyString(), isNull(), eq("failure"));
        verify(inspect).create("occ");
        verifyNoInteractions(schedules);
    }

    @Test void rejectedLocalHandoffFailsOnlyUnboundWorkAndNeverRunsOnTheCaller() {
        scheduler.destroy();
        scheduler.executeScheduledTaskAsync(task, 12L, "one");
        verify(occurrences).failUnbound("occ", "WORKER_QUEUE_FULL");
        verifyNoInteractions(inspect);
    }
}
