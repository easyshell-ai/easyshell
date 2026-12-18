package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunStore;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class AiChatRunsConcurrencyTest {
    private final ChatRunStore store = mock(ChatRunStore.class);
    private final AiChatRuns runs = new AiChatRuns(store);
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final java.util.concurrent.ExecutorService requests = Executors.newFixedThreadPool(2);
    private final CompletableFuture<Void> done = new CompletableFuture<>();

    @AfterEach void cleanup() {
        release.countDown();
        done.complete(null);
        requests.shutdownNow();
        runs.shutdownFlushWorkers();
    }

    private void stall() throws InterruptedException {
        entered.countDown();
        assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
    }

    private String dirtyRun(String session) throws InterruptedException {
        var emitted = new CountDownLatch(1);
        var snapshot = runs.start(session, Flux.just(AgentEvent.content(session)).doOnComplete(emitted::countDown),
                done, () -> null);
        assertThat(emitted.await(3, TimeUnit.SECONDS)).isTrue();
        return snapshot.runId();
    }

    private void verifyIndependentSession() throws Exception {
        requests.submit(() -> {
            var id = dirtyRun("B");
            assertThat(runs.latest("empty")).isNull();
            assertThat(runs.latest("B").runId()).isEqualTo(id);
            assertThat(runs.isActive(id)).isTrue();
            assertThat(runs.sessionId(id)).isEqualTo("B");
            runs.flushPending();
            verify(store).save(argThat(record -> id.equals(record.snapshot().runId())
                    && "B".equals(record.snapshot().content())));
            return null;
        }).get(4, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"latest", "find", "projection"})
    void slowLookupDoesNotOwnTheRegistryAndRechecksLocalPublication(String lookup) throws Exception {
        when(store.latest("A")).thenAnswer(call -> { stall(); return Optional.empty(); });
        when(store.find("old")).thenAnswer(call -> { stall(); return Optional.empty(); });
        when(store.nonIdleSessions(List.of("A"))).thenAnswer(call -> { stall(); return Set.of(); });
        var reading = requests.submit(() -> {
            switch (lookup) {
                case "find" -> assertThatThrownBy(() -> runs.events("old", 0)).isInstanceOfSatisfying(
                        BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(410));
                case "projection" -> assertThat(runs.nonIdleSessions(List.of("A"))).containsExactly("A");
                default -> assertThat(runs.latest("A").status()).isEqualTo("COMPLETED");
            }
        });
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        verifyIndependentSession();
        var terminal = new CompletableFuture<Void>();
        runs.start("A", Flux.empty(), terminal, () -> null);
        if (lookup.equals("latest")) terminal.complete(null);
        release.countDown();
        reading.get(3, TimeUnit.SECONDS);
        terminal.complete(null);
    }

    @Test void latestSeesTheRunRegisteredCompletedAndEvictedDuringItsStoreRead() throws Exception {
        var previous = new AiChatRuns.Snapshot("old-A", "A", "COMPLETED", 1, 0, "", false, List.of(), "PERSISTENT");
        var durable = new AtomicReference<>(new ChatRunRecord(previous, true));
        doAnswer(call -> {
            durable.set(call.getArgument(0));
            return null;
        }).when(store).save(argThat(record -> "A".equals(record.snapshot().sessionId())));
        when(store.latest("A")).thenAnswer(call -> {
            var captured = durable.get();
            stall();
            return Optional.of(captured);
        }).thenAnswer(call -> Optional.of(durable.get()));
        when(store.find(anyString())).thenAnswer(call -> Optional.of(durable.get())
                .filter(record -> record.snapshot().runId().equals(call.getArgument(0))));

        var reading = requests.submit(() -> runs.latest("A"));
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        var terminal = new CompletableFuture<Void>();
        String id = runs.start("A", Flux.empty(), terminal, () -> null).runId();
        terminal.complete(null);
        assertThat(durable.get().finished()).isTrue();
        assertThat(durable.get().snapshot().runId()).isEqualTo(id);
        assertThat(runs.snapshot(id).status()).isEqualTo("COMPLETED");
        verify(store, never()).find(id);

        fillRegistryWithActiveRuns();
        assertThat(runs.snapshot(id).runId()).isEqualTo(id);
        verify(store).find(id);
        release.countDown();
        var delayed = reading.get(3, TimeUnit.SECONDS);
        assertThat(runs.latest("A").runId()).isEqualTo(id);
        assertThat(delayed.runId()).as("latest after eviction during the read").isEqualTo(id);
    }

    private void fillRegistryWithActiveRuns() {
        for (int i = 0; i < 256; i++) {
            String session = "other-" + i;
            String other = runs.start(session, Flux.empty(), done, () -> null).runId();
            assertThat(runs.activeRunId(session)).isEqualTo(other);
        }
    }

    @Test void projectionSeesFailedButNotSuccessfulRunsPublishedAndEvictedDuringItsRead() throws Exception {
        var page = List.of("A", "B", "durable", "idle");
        when(store.nonIdleSessions(page)).thenAnswer(call -> { stall(); return Set.of("durable"); });
        var reading = requests.submit(() -> runs.nonIdleSessions(List.of("A", "B", "A", "durable", "idle")));
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

        var failed = new CompletableFuture<Void>();
        String a = runs.start("A", Flux.empty(), failed, () -> null).runId();
        failed.completeExceptionally(new IllegalStateException("failed"));
        assertThat(runs.snapshot(a).status()).isEqualTo("FAILED");
        var completed = new CompletableFuture<Void>();
        String b = runs.start("B", Flux.empty(), completed, () -> null).runId();
        completed.complete(null);
        assertThat(runs.snapshot(b).status()).isEqualTo("COMPLETED");
        fillRegistryWithActiveRuns();
        var registry = (Map<?, ?>) ReflectionTestUtils.getField(runs, "runs");
        assertThat(registry.containsKey(a)).as("failed run evicted").isFalse();
        assertThat(registry.containsKey(b)).as("completed run evicted").isFalse();

        release.countDown();
        assertThat(reading.get(3, TimeUnit.SECONDS)).containsExactlyInAnyOrder("A", "durable");
        verify(store).nonIdleSessions(anyList());
        verify(store, never()).latest(anyString());
        verify(store, never()).find(anyString());
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(runs, "latestWatches")).isEmpty();
    }

    @Test void overlappingLatestReadsRespectTheirOwnPublicationWindowAndReleaseFailedReads() throws Exception {
        var current = new AiChatRuns.Snapshot("durable-A", "A", "COMPLETED", 1, 0, "", false, List.of(), "PERSISTENT");
        var failure = new IllegalStateException("unavailable");
        when(store.latest("A")).thenAnswer(call -> { stall(); return Optional.empty(); })
                .thenThrow(failure).thenReturn(Optional.of(new ChatRunRecord(current, true)));
        var reading = requests.submit(() -> runs.latest("A"));
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

        var terminal = new CompletableFuture<Void>();
        String first = runs.start("A", Flux.empty(), terminal, () -> null).runId();
        terminal.complete(null);
        assertThat(runs.snapshot(first).finalized()).isTrue();
        assertThatThrownBy(() -> runs.latest("A")).isSameAs(failure);
        assertThat(runs.latest("A").runId()).isEqualTo(current.runId());

        var page = List.of("A", "B");
        when(store.nonIdleSessions(page)).thenThrow(failure);
        assertThatThrownBy(() -> runs.nonIdleSessions(page)).isSameAs(failure);

        String last = runs.start("A", Flux.empty(), done, () -> null).runId();
        done.complete(null);
        release.countDown();
        assertThat(reading.get(3, TimeUnit.SECONDS).runId()).isEqualTo(last);
        verify(store, times(3)).latest("A");
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(runs, "latestWatches")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void admissionIsExclusiveButOnlyPublishesAndSubscribesAfterCommit(boolean continuation) throws Exception {
        var pending = new AtomicReference<ChatRunRecord>();
        var order = new CopyOnWriteArrayList<String>();
        var subscribed = new CountDownLatch(1);
        var source = Flux.<AgentEvent>empty().doOnSubscribe(s -> {
            order.add("subscribed");
            subscribed.countDown();
        });
        var claim = mock(AiChatContinuationService.Row.class);
        when(claim.sessionId()).thenReturn("A");
        when(claim.id()).thenReturn("claim");
        if (continuation) {
            when(store.admit(any(), any())).thenAnswer(call -> {
                pending.set(call.getArgument(0));
                assertThat(call.<BooleanSupplier>getArgument(1).getAsBoolean()).isTrue();
                stall();
                order.add("committed");
                return true;
            });
        } else {
            doAnswer(call -> {
                if (pending.compareAndSet(null, call.getArgument(0))) {
                    stall();
                    order.add("committed");
                }
                return null;
            }).when(store).save(argThat(r -> r.snapshot().sessionId().equals("A")));
        }
        var opening = requests.submit(() -> continuation
                ? runs.startContinuation(claim, source, done, () -> null,
                        id -> order.add("registered"), null, id -> order.add("bound"))
                : runs.start("A", source, done, () -> null, id -> order.add("registered")));
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        verifyIndependentSession();
        String id = pending.get().snapshot().runId();
        when(store.latest("A")).thenReturn(Optional.of(pending.get()));
        assertThat(runs.activeRunId("A")).isNull();
        assertThat(runs.nonIdleSessions(List.of("A"))).containsExactly("A");
        assertThatThrownBy(() -> runs.latest("A")).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(503));
        assertThatThrownBy(() -> runs.start("A", source, done, () -> null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(order).doesNotContain("registered", "subscribed");
        release.countDown();
        assertThat(opening.get(3, TimeUnit.SECONDS).runId()).isEqualTo(id);
        assertThat(subscribed.await(3, TimeUnit.SECONDS)).isTrue();
        if (continuation) assertThat(order).containsExactly("bound", "committed", "registered", "subscribed");
        else assertThat(order).containsExactly("committed", "registered", "subscribed");
    }

    @Test void pendingReservationCountsTowardCapacityAndFailedSaveReturnsTheSlot() throws Exception {
        doAnswer(call -> {
            stall();
            throw new IllegalStateException("unavailable");
        }).when(store).save(argThat(r -> r.snapshot().sessionId().equals("A")));
        var opening = requests.submit(() -> runs.start("A", Flux.empty(), done, () -> null));
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        String first = runs.start("s0", Flux.empty(), done, () -> null).runId();
        for (int i = 1; i < 255; i++) runs.start("s" + i, Flux.empty(), done, () -> null);
        assertThatThrownBy(() -> runs.start("overflow", Flux.empty(), done, () -> null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(429));
        assertThat(runs.isActive(first)).isTrue();
        release.countDown();
        assertThatThrownBy(() -> opening.get(3, TimeUnit.SECONDS)).hasRootCauseMessage("unavailable");
        assertThat(runs.start("retry", Flux.empty(), done, () -> null).status()).isEqualTo("RUNNING");
        assertThat(runs.isActive(first)).isTrue();
    }

    @Test void slowFlushIsCoalescedAndCannotRegressAConcurrentFinalizer() throws Exception {
        var writes = new CopyOnWriteArrayList<ChatRunRecord>();
        doAnswer(call -> {
            var record = call.getArgument(0, ChatRunRecord.class);
            writes.add(record);
            if ("A".equals(record.snapshot().content()) && !record.finished()) {
                stall();
                throw new IllegalStateException("delayed failure");
            }
            return null;
        }).when(store).save(any());
        String a = dirtyRun("A");
        String b = dirtyRun("B");
        runs.scheduleFlushes();
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(3)).until(() -> writes.stream()
                .anyMatch(r -> b.equals(r.snapshot().runId()) && "B".equals(r.snapshot().content())));
        for (int i = 0; i < 100; i++) runs.scheduleFlushes();
        requests.submit(runs::flushPending).get(3, TimeUnit.SECONDS);
        var ending = requests.submit(() -> done.complete(null));
        await().atMost(Duration.ofSeconds(3)).until(() -> !runs.acceptsSteer("A"));
        assertThat(runs.isActive(a)).isTrue();
        assertThat(runs.snapshot(a).finalized()).isFalse();
        release.countDown();
        ending.get(3, TimeUnit.SECONDS);
        assertThat(runs.snapshot(a).status()).isEqualTo("COMPLETED");
        assertThat(writes).filteredOn(r -> a.equals(r.snapshot().runId()))
                .extracting(r -> r.snapshot().status()).containsExactly("RUNNING", "RUNNING", "COMPLETED");
    }

    @Test void failedTerminalWriteKeepsTheStreamAndSessionOpenUntilOneRetryPublishes() throws Exception {
        var notifications = mock(ChatNotificationService.class);
        var stats = mock(ChatRunStatsService.class);
        var ended = new CopyOnWriteArrayList<Object>();
        runs.setNotifications(notifications);
        runs.setStats(stats);
        runs.setEventPublisher(ended::add);
        var writes = new AtomicInteger();
        doAnswer(call -> {
            ChatRunRecord record = call.getArgument(0);
            if (record.finished()) {
                if (writes.incrementAndGet() == 1) throw new IllegalStateException("not committed");
                stall();
            } else {
                assertThat(record.snapshot().events()).noneMatch(e -> "DONE".equals(e.event().path("type").asText()));
            }
            return null;
        }).when(store).save(any());
        var settled = new CountDownLatch(1);
        var source = Flux.just(AgentEvent.content("partial"), AgentEvent.done("A"))
                .doFinally(signal -> settled.countDown());
        String id = runs.start("A", source, done, () -> null).runId();
        assertThat(settled.await(3, TimeUnit.SECONDS)).isTrue();
        var ticks = Sinks.many().unicast().<Long>onBackpressureBuffer();
        var received = new CopyOnWriteArrayList<Long>();
        var eof = runs.events(id, 0, ticks.asFlux(), Flux.never())
                .doOnNext(event -> received.add(event.sequence())).then().toFuture();
        done.complete(null);
        ticks.emitNext(0L, Sinks.EmitFailureHandler.FAIL_FAST);
        assertThat(received).containsExactly(1L);
        assertThat(eof.isDone()).isFalse();
        assertThat(runs.snapshot(id).latestSequence()).isEqualTo(1);
        assertThat(runs.latest("A").status()).isEqualTo("RUNNING");
        assertThat(runs.snapshot(id).finalized()).isFalse();
        assertThat(runs.nonIdleSessions(List.of("A"))).containsExactly("A");
        assertThat(runs.acceptsSteer("A")).isFalse();
        assertThatThrownBy(() -> runs.bindAssistantMessage(id, 1L)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> runs.start("A", Flux.empty(), new CompletableFuture<>(), () -> null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        runs.stop(id);
        var retry = requests.submit(runs::flushPending);
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        requests.submit(runs::flushPending).get(3, TimeUnit.SECONDS);
        ticks.emitNext(0L, Sinks.EmitFailureHandler.FAIL_FAST);
        assertThat(eof.isDone()).isFalse();
        assertThat(ended).isEmpty();
        verifyNoInteractions(notifications, stats);
        release.countDown();
        retry.get(3, TimeUnit.SECONDS);
        runs.flushPending();
        ticks.emitNext(0L, Sinks.EmitFailureHandler.FAIL_FAST);
        eof.get(3, TimeUnit.SECONDS);
        assertThat(received).containsExactly(1L, 2L);
        assertThat(runs.snapshot(id).status()).isEqualTo("COMPLETED");
        assertThat(runs.snapshot(id).finalized()).isTrue();
        assertThat(runs.nonIdleSessions(List.of("A"))).isEmpty();
        assertThat(writes).hasValue(2);
        assertThat(ended).containsExactly(new ChatRunEndedEvent("A", id, "COMPLETED", false, false));
        verify(notifications).runFinished("A", id, "COMPLETED");
        verify(stats).record(eq(id), eq("A"), eq("COMPLETED"), anyLong(), anyLong(), any(), any(), anyLong(), anyInt());
    }
}
