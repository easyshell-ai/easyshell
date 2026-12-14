package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.*;
import com.easyshell.server.service.TaskService;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ScheduledConfirmationTrackerTest {
    @Test void confirmedDoesNotMeanSuccessAndTrackerNeverDispatchesOrResubmits() {
        var reports=mock(AiInspectReportRepository.class);var tasks=mock(TaskService.class);
        var executions=mock(TaskRepository.class);var jobs=mock(JobRepository.class);
        var tracker=new ScheduledConfirmationTracker(reports,tasks,executions,jobs,new SensitiveDataFilter(),mock(org.springframework.jdbc.core.JdbcTemplate.class));
        org.springframework.test.util.ReflectionTestUtils.setField(tracker,"users",mock(com.easyshell.server.security.LiteUserAccess.class));
        var report=report();when(reports.findByStatusInAndIdGreaterThanOrderByIdAsc(anySet(),anyLong(),any())).thenReturn(List.of(report));
        when(tasks.confirmationSummary("pending")).thenReturn(new TaskDetailVO.Confirmation("c","confirmed","real",null,false));
        var task=new Task();task.setTotalCount(1);when(executions.findById("real")).thenReturn(Optional.of(task));
        var job=new Job();job.setStatus(1);when(jobs.findByTaskId("real")).thenReturn(List.of(job));
        tracker.refresh();assertEquals("running",report.getStatus());assertEquals("real",report.getExecutionTaskId());assertEquals("pending",report.getPendingTaskId());
        job.setStatus(2);job.setExitCode(0);job.setOutput("password=never-show");tracker.refresh();
        assertEquals("success",report.getStatus());assertFalse(report.getScriptOutput().contains("never-show"));
        verify(tasks).confirmationSummary("pending");verifyNoMoreInteractions(tasks);
    }

    @Test void rejectionExpiryInvalidAndMissingConfirmationTerminateWithoutRetry() {
        for(String status:new String[]{"rejected","expired","invalid","blocked",null}) {
            var reports=mock(AiInspectReportRepository.class);var tasks=mock(TaskService.class);
            var executions=mock(TaskRepository.class);var jobs=mock(JobRepository.class);var report=report();
            when(reports.findByStatusInAndIdGreaterThanOrderByIdAsc(anySet(),anyLong(),any())).thenReturn(List.of(report));
            when(tasks.confirmationSummary("pending")).thenReturn(status==null ? null : new TaskDetailVO.Confirmation("c",status,null,null,false));
            var tracker=new ScheduledConfirmationTracker(reports,tasks,executions,jobs,new SensitiveDataFilter(),mock(org.springframework.jdbc.core.JdbcTemplate.class));
            org.springframework.test.util.ReflectionTestUtils.setField(tracker,"users",mock(com.easyshell.server.security.LiteUserAccess.class));
            tracker.refresh();
            assertEquals(status==null ? "invalid" : status,report.getStatus());
            verifyNoInteractions(executions,jobs);verify(tasks).confirmationSummary("pending");verifyNoMoreInteractions(tasks);
        }
    }
    private AiInspectReport report(){var report=new AiInspectReport();report.setId(7L);report.setPendingTaskId("pending");report.setStatus("pending_confirmation");return report;}

    @Test void delayedLowTaskRemainsRunningAndConvergesAfterCompleteJobResults() {
        var reports=mock(AiInspectReportRepository.class);var tasks=mock(TaskService.class);var executions=mock(TaskRepository.class);var jobs=mock(JobRepository.class);
        var report=report();report.setPendingTaskId(null);report.setExecutionTaskId("low");report.setStatus("running");
        when(reports.findByStatusInAndIdGreaterThanOrderByIdAsc(anySet(),anyLong(),any())).thenReturn(List.of(report));
        var task=new Task();task.setTotalCount(1);task.setCreatedAt(java.time.LocalDateTime.now());when(executions.findById("low")).thenReturn(Optional.of(task));
        when(jobs.findByTaskId("low")).thenReturn(List.of());
        var tracker=new ScheduledConfirmationTracker(reports,tasks,executions,jobs,new SensitiveDataFilter(),mock(org.springframework.jdbc.core.JdbcTemplate.class));
        tracker.refresh();assertEquals("running",report.getStatus());assertNull(report.getPostprocessState());
        var job = new Job();
        job.setStatus(2);
        job.setExitCode(0);
        job.setOutput("scheduled script finished");
        when(jobs.findByTaskId("low")).thenReturn(List.of(job));
        tracker.refresh();
        assertEquals("success", report.getStatus());
        assertEquals("scheduled script finished", report.getScriptOutput());
        assertNull(report.getAiAnalysis());
        assertEquals("pending", report.getPostprocessState());
        verifyNoInteractions(tasks);
    }
}
