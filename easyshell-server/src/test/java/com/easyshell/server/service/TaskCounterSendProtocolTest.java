package com.easyshell.server.service;

import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.impl.TaskCounterService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TaskCounterSendProtocolTest {
    @Test void staleAfterCommitFailureCannotOverwriteOrDoubleCountTerminalResult() {
        var jobs = mock(JobRepository.class);
        var tasks = mock(TaskRepository.class);
        var counters = new TaskCounterService(tasks, jobs);
        Job stale = new Job(); stale.setId("j"); stale.setTaskId("t"); stale.setStatus(3);
        when(jobs.finalizeJobAtomically(eq("j"), eq(3), any(), any(), any())).thenReturn(0);
        counters.applyJobResultInNewTransaction(stale, 3);
        verify(jobs, never()).save(any());
        verifyNoInteractions(tasks);
    }

    @Test void duplicateLateUnknownResultOnlyIncrementsAfterSuccessfulCompareAndSet() {
        var jobs = mock(JobRepository.class);
        var tasks = mock(TaskRepository.class);
        var counters = new TaskCounterService(tasks, jobs);
        when(jobs.resolveSentJobAtomically(eq("j"), eq(2), any(), any(), any(), any())).thenReturn(1, 0);
        assertThat(counters.resolveSentJob("j", "t", 2, 0, "done", null)).isTrue();
        assertThat(counters.resolveSentJob("j", "t", 2, 0, "done", null)).isFalse();
        assertThat(counters.resolveSentJob("j", "t", 1, 0, "running is not terminal", null)).isFalse();
        verify(tasks, times(1)).incrementCountersAtomically("t", 2);
        verify(jobs, never()).save(any());
    }

    @Test void nonFinalResultDoesNotReloadCountsWhileHoldingTaskRow() {
        var jobs = mock(JobRepository.class);
        var tasks = mock(TaskRepository.class);
        var counters = new TaskCounterService(tasks, jobs);
        when(tasks.incrementCountersWhileRunning("t", 2)).thenReturn(1);

        counters.applyJobResult("t", 2);

        verify(tasks).incrementCountersWhileRunning("t", 2);
        verifyNoMoreInteractions(tasks);
    }
}
