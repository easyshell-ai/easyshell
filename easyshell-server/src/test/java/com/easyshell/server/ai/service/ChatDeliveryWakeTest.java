package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.TaskScheduler;

import java.time.Instant;
import java.util.concurrent.ScheduledFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Chat queue run-end wake")
class ChatDeliveryWakeTest {
    @Mock private AiChatQueueRepository queue;
    @Mock private AiChatSessionRepository sessions;
    @Mock private LiteUserAccess users;
    @Mock private AiChatSubmissionService submissions;
    @Mock private SessionDeliveryGate gate;
    @Mock private TaskScheduler scheduler;
    @Mock private ScheduledFuture<?> first;
    @Mock private ScheduledFuture<?> second;

    private AiChatQueueService service() {
        return new AiChatQueueService(queue, sessions, users, new ObjectMapper(), submissions, gate, scheduler);
    }

    @Test
    void completedRunSchedulesOneMergedSendAfter300ms() {
        when(scheduler.schedule(any(Runnable.class), any(Instant.class))).thenAnswer(invocation -> first);
        var service = service();

        long before = System.currentTimeMillis();
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "COMPLETED", false, false));

        ArgumentCaptor<Instant> at = ArgumentCaptor.forClass(Instant.class);
        verify(scheduler).schedule(any(Runnable.class), at.capture());
        long delay = at.getValue().toEpochMilli() - before;
        assertThat(delay).isBetween(250L, 600L);
    }

    @Test
    void userStopSchedulesAfterTwoSeconds() {
        when(scheduler.schedule(any(Runnable.class), any(Instant.class))).thenAnswer(invocation -> first);
        var service = service();

        long before = System.currentTimeMillis();
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "CANCELLED", true, false));

        ArgumentCaptor<Instant> at = ArgumentCaptor.forClass(Instant.class);
        verify(scheduler).schedule(any(Runnable.class), at.capture());
        long delay = at.getValue().toEpochMilli() - before;
        assertThat(delay).isBetween(1_800L, 2_400L);
    }

    @Test
    void waitingInputDoesNotWakeTheQueue() {
        var service = service();

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));

        verify(scheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }

    @Test
    void newerWakeReplacesTheOlderOneAndShutdownCancelsTheLast() {
        java.util.concurrent.atomic.AtomicInteger scheduled = new java.util.concurrent.atomic.AtomicInteger();
        when(scheduler.schedule(any(Runnable.class), any(Instant.class)))
                .thenAnswer(invocation -> scheduled.getAndIncrement() == 0 ? first : second);
        var service = service();

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "COMPLETED", false, false));
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-2", "COMPLETED", false, false));
        service.destroy();

        verify(first).cancel(false);
        verify(second).cancel(false);
    }
}
