package com.easyshell.server.service.impl;

import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.service.*;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.websocket.*;
import org.junit.jupiter.api.*;
import java.time.LocalDateTime;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class TaskServiceSendProtocolTest {
    TaskServiceImpl service;
    JobRepository jobs;
    TaskRepository tasks;
    TaskCounterService counters;
    JobSendLedger ledger;
    @BeforeEach void setup() {
        jobs=mock(JobRepository.class); tasks=mock(TaskRepository.class); counters=mock(TaskCounterService.class); ledger=mock(JobSendLedger.class);
        service=new TaskServiceImpl(tasks,jobs,mock(ScriptAccess.class),mock(AgentRepository.class),counters,
                mock(TaskLogWebSocketHandler.class),mock(AgentWebSocketHandler.class),mock(ClusterService.class),mock(TagService.class),
                mock(CommandRiskEngine.class),mock(AuditLogService.class),List.of(),mock(HostAclService.class),mock(HostIdentityService.class),mock(TaskTargetSnapshotRepository.class));
        service.setSendLedger(ledger);
    }
    @Test void dispatchFailureOutputKeepsLegacyBoundAndOfflineReasonsDistinct() {
        var legacy = AgentWebSocketHandler.DispatchResult.notSent(
                AgentWebSocketHandler.DispatchFailure.LEGACY_BOUND_UNSUPPORTED, 3L, 3L, "LEGACY");
        assertThat(TaskServiceImpl.dispatchFailureOutput("ag_legacy", legacy))
                .startsWith("DISPATCH_LEGACY_BOUND_UNSUPPORTED:")
                .contains("bound Agent")
                .doesNotContain("not connected");

        var offline = AgentWebSocketHandler.DispatchResult.notSent(
                AgentWebSocketHandler.DispatchFailure.NOT_CONNECTED, 3L, 3L, null);
        assertThat(TaskServiceImpl.dispatchFailureOutput("ag_offline", offline))
                .startsWith("DISPATCH_NOT_CONNECTED:");

        var changed = AgentWebSocketHandler.DispatchResult.notSent(
                AgentWebSocketHandler.DispatchFailure.GENERATION_CHANGED, 4L, 3L, null);
        assertThat(TaskServiceImpl.dispatchFailureOutput("ag_changed", changed))
                .startsWith("DISPATCH_GENERATION_CHANGED:")
                .contains("expected 4")
                .contains("current 3");
    }

    @Test void httpResultsEnterAuthenticatedLedgerBeforeAnyJobLookupAndNeverFallback() {
        var result=new JobResultRequest(); result.setJobId("job"); result.setStatus(2);
        when(ledger.resultHttp(result,"host")).thenReturn(false);
        service.reportJobResult(result,"host");
        verify(ledger).resultHttp(result,"host"); verifyNoInteractions(jobs,counters,tasks);
    }
    @Test void generationBoundTimeoutAndDisconnectBecomeUnknownWithoutFailedCountersOrEntitySave() {
        var job=job(7L); when(jobs.findTimedOutJobIds()).thenReturn(List.of("job"));
        service.timeoutStaleJobs(); verify(ledger).unknown("job");
        when(jobs.findByAgentIdAndStatus("host",1)).thenReturn(List.of(job));
        when(jobs.findByAgentIdAndStatus("host",0)).thenReturn(List.of());
        service.failRunningJobsForAgent("host","synthetic disconnect"); verify(ledger,times(2)).unknown("job");
        verifyNoInteractions(counters); verify(jobs,never()).save(any()); verify(jobs,never()).finalizeJobAtomically(any(),anyInt(),any(),any(),any());
    }
    @Test void historicalTimeoutAndDisconnectBecomeUnknownWithoutChangingHistoryOrCounters() {
        var running=job(null); running.setOutput("historical-output"); running.setExitCode(17);
        var pending=job(null); pending.setId("pending"); pending.setStatus(0);
        when(jobs.findTimedOutJobIds()).thenReturn(List.of("job"));
        service.timeoutStaleJobs(); verify(ledger).unknown("job");
        when(jobs.findByAgentIdAndStatus("host",1)).thenReturn(List.of(running));
        when(jobs.findByAgentIdAndStatus("host",0)).thenReturn(List.of(pending));
        service.failRunningJobsForAgent("host","disconnect");
        verify(ledger,times(2)).unknown("job"); verify(ledger).unknown("pending");
        org.junit.jupiter.api.Assertions.assertEquals("historical-output",running.getOutput());
        org.junit.jupiter.api.Assertions.assertEquals(17,running.getExitCode());
        org.junit.jupiter.api.Assertions.assertNull(running.getFinishedAt());
        verifyNoInteractions(counters); verify(jobs,never()).save(any());
        verify(jobs,never()).finalizeJobAtomically(any(),anyInt(),any(),any(),any());
    }
    private Job job(Long generation) { var j=new Job(); j.setId("job");j.setTaskId("task");j.setAgentId("host");
        j.setTargetGeneration(generation);j.setStatus(1);j.setStartedAt(LocalDateTime.now().minusHours(1));return j; }
}
