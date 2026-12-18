package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiSharedSessionLeaseTest {
    @Test
    void rejectedSynchronousRequestCannotPersistUserMessage() throws Exception {
        var f = new RegisteredChatFixture("s");
        try (var ignored = f.leases.acquire("s")) {
            BusinessException error = assertThrows(BusinessException.class,
                    () -> f.service.chat(f.input("must-not-save"), 2L, null));
            assertEquals(409, error.getCode());
            verifyNoInteractions(f.messages, f.engine);
            assertNull(f.runs.latest("s"));
            assertTrue(f.leases.isHeld("s"));
        }
    }

    @Test
    void crossActorCancellationRetainsLeaseUntilActualWorkerExit() throws Exception {
        var f = new RegisteredChatFixture("s");
        var worker = Executors.newSingleThreadExecutor();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var replacement = new CountDownLatch(1);
        var running = new AtomicReference<OrchestrationRun>();
        when(f.engine.process(any(), any())).thenAnswer(call -> {
            var run = call.getArgument(1, OrchestrationRun.class);
            running.set(run);
            return run.events(worker, sink -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("worker release timeout");
                } catch (InterruptedException error) {
                    throw new AssertionError(error);
                }
            });
        }).thenAnswer(call -> Flux.<AgentEvent>never().doOnSubscribe(ignored -> replacement.countDown()))
          .thenAnswer(call -> {
              call.getArgument(1, OrchestrationRun.class).append("accepted");
              return Flux.just(AgentEvent.done("s"));
          });
        var active = f.service.chatStream(f.input("first"), 1L, "ip").subscribe();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var first = running.get();
            assertEquals(f.runs.latest("s").runId(), first.runId());
            assertConflict(f, 2L);
            assertConflict(f, 2L);
            active.dispose();
            assertFalse(first.isCancelled());
            f.service.stopRun(first.runId(), 2L);
            assertTrue(first.isCancelled());
            assertFalse(first.quiescence().isDone());
            assertConflict(f, 2L);
            release.countDown();
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertTrue(first.quiescence().isDone());
            assertEquals("CANCELLED", f.await(first.runId()).status());
            assertFalse(f.leases.isHeld("s"));

            var next = f.service.startRun(f.input("second"), 2L, "ip");
            try {
                assertTrue(replacement.await(5, TimeUnit.SECONDS));
                assertConflict(f, 1L);
                active.dispose();
                f.service.stopRun(first.runId(), 1L);
                assertConflict(f, 1L);
                assertEquals(next.runId(), f.runs.activeRunId("s"));
            } finally {
                f.service.stopRun(next.runId(), 2L);
                assertEquals("CANCELLED", f.await(next.runId()).status());
            }
            assertEquals("accepted", f.service.chat(f.input("third"), 1L, "ip").getContent());
            assertFalse(f.leases.isHeld("s"));
            verify(f.engine, times(3)).process(any(), any());
            assertEquals(java.util.List.of("first", "second", "third", "accepted"),
                    f.service.getSessionMessages("s", 1L).stream().map(m -> m.getContent()).toList());
        } finally {
            release.countDown();
            active.dispose();
            worker.shutdownNow();
        }
    }

    private static void assertConflict(RegisteredChatFixture f, long actor) {
        var error = assertThrows(BusinessException.class,
                () -> f.service.startRun(f.input("must-not-save"), actor, "ip"));
        assertEquals(409, error.getCode());
        assertTrue(f.leases.isHeld("s"));
        verify(f.messages, never()).saveAndFlush(argThat(m -> "must-not-save".equals(m.getContent())));
    }
}
