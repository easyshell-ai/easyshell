package com.easyshell.server.websocket;

import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AgentDispatchSaturationTest {
    private AgentWebSocketHandler handler(JobSendLedger ledger) {
        var handler = new AgentWebSocketHandler(mock(TaskService.class), mock(JobRepository.class),
                mock(JdbcTemplate.class));
        handler.setSendProtocol(mock(AgentConnectionFence.class), ledger);
        handler.stopSocketWriters();
        return handler;
    }

    private static Job job() {
        var job = new Job();
        job.setId("job");
        job.setTaskId("task");
        job.setAgentId("host");
        job.setTargetGeneration(1L);
        return job;
    }

    @Test
    void rejectedBeforeAnyAttemptIsNotSentAndRetryable() {
        var ledger = mock(JobSendLedger.class);
        when(ledger.hasAttempt("job")).thenReturn(false);
        assertThat(handler(ledger).dispatchJob("host", job(), "echo hi", 30, 1L, false))
                .isEqualTo(AgentWebSocketHandler.DispatchOutcome.NOT_SENT);
    }

    @Test
    void rejectedAfterAnAttemptStaysUnknown() {
        var ledger = mock(JobSendLedger.class);
        when(ledger.hasAttempt("job")).thenReturn(true);
        assertThat(handler(ledger).dispatchJob("host", job(), "echo hi", 30, 1L, false))
                .isEqualTo(AgentWebSocketHandler.DispatchOutcome.UNKNOWN);
    }
}
