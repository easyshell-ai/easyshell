package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiSharedSessionLeaseTest {
    @Test
    void rejectedSynchronousRequestCannotPersistUserMessage() throws Exception {
        Fixture fixture = new Fixture();
        var subscription = fixture.leased(1L, ignored -> Flux.never()).subscribe();
        try {
            AiChatRequest request = new AiChatRequest();
            request.setSessionId("s");
            request.setMessage("must-not-save");
            BusinessException error = assertThrows(BusinessException.class,
                    () -> fixture.service.chat(request, 2L, null));
            assertEquals(409, error.getCode());
            verifyNoInteractions(fixture.messages);
        } finally { subscription.dispose(); }
    }

    @Test
    void crossActorCancellationRetainsLeaseUntilActualWorkerExit() throws Exception {
        Fixture fixture = new Fixture();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<OrchestratorRequest> running = new AtomicReference<>();
        var first = fixture.leased(1L, request -> Flux.create(sink -> {
            running.set(request);
            request.getRun().start(worker, () -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("worker release timeout");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(error);
                }
            });
        }));
        var active = first.subscribe();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertConflict(fixture.leased(2L, ignored -> fail("rejected actor work started")));
            // Rejection must leave the original lease intact, even for another subscriber.
            assertConflict(fixture.leased(2L, ignored -> fail("rejected actor work started")));
            active.dispose();
            assertTrue(running.get().getRun().isCancelled());
            assertFalse(running.get().getRun().quiescence().isDone());
            assertConflict(fixture.leased(2L, ignored -> fail("cancelled worker still owns lease")));

            release.countDown();
            // The same worker executes this barrier only after its exit finalizer, persistence and audit.
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertTrue(running.get().getRun().quiescence().isDone());
            var next = fixture.leased(2L, ignored -> Flux.never()).subscribe();
            try {
                assertConflict(fixture.leased(1L, ignored -> fail("new actor lease was lost")));
                // Disposing the old subscription again must not release the replacement lease.
                active.dispose();
                assertConflict(fixture.leased(1L, ignored -> fail("old cancellation removed new lease")));
            } finally { next.dispose(); }
            assertEquals("accepted", fixture.leased(1L, ignored -> Flux.just("accepted")).blockLast());
            verifyNoInteractions(fixture.messages);
        } finally {
            release.countDown();
            active.dispose();
            worker.shutdownNow();
        }
    }

    private static void assertConflict(Flux<String> stream) {
        BusinessException error = assertThrows(BusinessException.class, stream::blockLast);
        assertEquals(409, error.getCode());
    }

    private static class Fixture {
        final AiChatService service;
        final AiChatMessageRepository messages;
        final Method lease;

        Fixture() throws Exception {
            var constructor = AiChatService.class.getConstructors()[0];
            Object[] args = new Object[constructor.getParameterCount()];
            AiChatSessionRepository sessions = null;
            AiChatMessageRepository messageRepository = null;
            for (int i = 0; i < args.length; i++) {
                args[i] = mock(constructor.getParameterTypes()[i]);
                if (args[i] instanceof AiChatSessionRepository value) sessions = value;
                if (args[i] instanceof AiChatMessageRepository value) messageRepository = value;
            }
            service = (AiChatService) constructor.newInstance(args);
            messages = messageRepository;
            LiteUserAccess users = mock(LiteUserAccess.class);
            when(users.requireActive(anyLong())).thenAnswer(call -> {
                com.easyshell.server.model.entity.User user = new com.easyshell.server.model.entity.User();
                user.setId(call.getArgument(0));
                user.setUsername("actor-" + call.getArgument(0));
                return user;
            });
            org.springframework.test.util.ReflectionTestUtils.setField(service, "liteUsers", users);
            org.springframework.test.util.ReflectionTestUtils.setField(service, "sessionAccess",
                    new com.easyshell.server.ai.security.AiSessionAccess(sessions, users));
            AiChatSession session = new AiChatSession();
            session.setId("s");
            session.setUserId(1L);
            when(sessions.findById("s")).thenReturn(Optional.of(session));
            when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
            org.springframework.test.util.ReflectionTestUtils.setField(service, "legacyWriter",
                    new com.easyshell.server.ai.security.AiLegacySessionWriter(sessions, messages));
            lease = AiChatService.class.getDeclaredMethod("withSessionActor", String.class,
                    OrchestratorRequest.class, String.class, Supplier.class);
            lease.setAccessible(true);
        }

        @SuppressWarnings("unchecked")
        Flux<String> leased(Long actor, java.util.function.Function<OrchestratorRequest, Flux<String>> work) throws Exception {
            OrchestratorRequest request = new OrchestratorRequest();
            request.setSessionId("s");
            request.setUserId(actor);
            return (Flux<String>) lease.invoke(service, "s", request, "actor-" + actor,
                    (Supplier<Flux<String>>) () -> work.apply(request));
        }
    }
}
