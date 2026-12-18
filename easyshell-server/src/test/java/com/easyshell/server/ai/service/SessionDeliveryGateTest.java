package com.easyshell.server.ai.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("SessionDeliveryGate")
class SessionDeliveryGateTest {
    @Mock private AiChatQueueRepository queue;

    @Test
    void tryBeginClosingSucceedsExactlyOnce() {
        var runs = new AiChatRuns();
        var finalized = new CompletableFuture<Void>();
        runs.start("chat", Flux.never(), finalized, () -> null);
        try {
            assertThat(runs.acceptsSteer("chat")).isTrue();
            assertThat(runs.tryBeginClosing("chat")).isTrue();
            assertThat(runs.tryBeginClosing("chat")).isFalse();
            assertThat(runs.acceptsSteer("chat")).isFalse();
        } finally {
            finalized.complete(null);
        }
        assertThat(runs.acceptsSteer("chat")).isFalse();
    }

    @Test
    void thousandConcurrentClosersOnlyOneWins() throws Exception {
        var runs = new AiChatRuns();
        var finalized = new CompletableFuture<Void>();
        runs.start("chat", Flux.never(), finalized, () -> null);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> tasks = java.util.stream.IntStream.range(0, 1000)
                    .mapToObj(i -> (Callable<Boolean>) () -> runs.tryBeginClosing("chat"))
                    .toList();
            long winners = 0;
            for (Future<Boolean> result : pool.invokeAll(tasks)) if (result.get()) winners++;
            assertThat(winners).isEqualTo(1);
        } finally {
            pool.shutdownNow();
            finalized.complete(null);
        }
    }

    @Test
    void sessionRowIsLockedBeforeTheQueueIsInspected() {
        var runs = new AiChatRuns();
        var gate = new SessionDeliveryGate(runs, queue);
        when(queue.requireSession("chat")).thenReturn(session());
        when(queue.hasUnfinishedRun("chat")).thenReturn(false);
        when(queue.hasActiveContinuation("chat")).thenReturn(false);

        var decision = gate.evaluateLocked("chat");

        assertThat(decision.canDispatch()).isTrue();
        InOrder order = inOrder(queue);
        order.verify(queue).requireSession("chat");
        order.verify(queue).hasUnfinishedRun("chat");
        order.verify(queue).hasActiveContinuation("chat");
    }

    @Test
    void waitingAnswerAndStopWindowDenyDispatch() {
        var runs = new AiChatRuns();
        var gate = new SessionDeliveryGate(runs, queue);
        ReflectionTestUtils.setField(gate, "stopWaitMs", 10L);
        when(queue.requireSession("chat")).thenReturn(session());
        when(queue.hasUnfinishedRun("chat")).thenReturn(false);
        when(queue.hasActiveContinuation("chat")).thenReturn(true);

        var waiting = gate.evaluateLocked("chat");
        assertThat(waiting.waitingAnswer()).isTrue();
        assertThat(waiting.canDispatch()).isFalse();
        assertThat(waiting.canSteer()).isFalse();

        when(queue.hasActiveContinuation("chat")).thenReturn(false);
        gate.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "CANCELLED", true, false));
        var stopped = gate.evaluateLocked("chat");
        assertThat(stopped.stopWait()).isTrue();
        assertThat(stopped.canDispatch()).isFalse();

        waitMillis(20);
        var expired = gate.evaluateLocked("chat");
        assertThat(expired.stopWait()).isFalse();
        assertThat(expired.canDispatch()).isTrue();
    }

    @Test
    void claimNextQueueReturnsNullWhenDispatchIsNotAllowed() {
        var runs = new AiChatRuns();
        var gate = new SessionDeliveryGate(runs, queue);
        when(queue.requireSession("chat")).thenReturn(session());
        when(queue.hasUnfinishedRun("chat")).thenReturn(true);

        assertThat(gate.claimNextQueue("chat", java.time.Instant.now())).isNull();
    }

    private AiChatQueueRepository.DeliverySession session() {
        return new AiChatQueueRepository.DeliverySession("chat", 9L, null, false, "default", null, null, false);
    }

    private static void waitMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
