package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.publisher.BaseSubscriber;
import org.reactivestreams.Subscription;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class AiChatRunsTest {
    @Test void finalizedReplayDrainsDoneUnderBackpressureBeforeTerminalPollCanComplete() throws Exception {
        var runs = new AiChatRuns();
        var source = Sinks.many().unicast().<AgentEvent>onBackpressureBuffer();
        var subscribed = new CountDownLatch(1);
        var finalized = new CompletableFuture<Void>();
        var snapshot = runs.start("session", source.asFlux().doOnSubscribe(ignored -> subscribed.countDown()),
                finalized, () -> null);
        assertThat(subscribed.await(3, TimeUnit.SECONDS)).isTrue();
        source.emitNext(AgentEvent.content("content"), Sinks.EmitFailureHandler.FAIL_FAST);
        source.emitNext(AgentEvent.builder().type(AgentEvent.Type.DONE).build(), Sinks.EmitFailureHandler.FAIL_FAST);
        source.emitComplete(Sinks.EmitFailureHandler.FAIL_FAST);
        finalized.complete(null);

        var replayPolls = Sinks.many().unicast().<Long>onBackpressureBuffer();
        var terminalPolls = Sinks.many().unicast().<Long>onBackpressureBuffer();
        var received = new java.util.ArrayList<AiChatRuns.Event>();
        var completed = new java.util.concurrent.atomic.AtomicBoolean();
        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var readerSubscribed = new CountDownLatch(1);
        var reader = new BaseSubscriber<AiChatRuns.Event>() {
            @Override protected void hookOnSubscribe(Subscription subscription) { request(1); readerSubscribed.countDown(); }
            @Override protected void hookOnNext(AiChatRuns.Event event) { received.add(event); }
            @Override protected void hookOnComplete() { completed.set(true); }
            @Override protected void hookOnError(Throwable failure) { error.set(failure); }
        };
        runs.events(snapshot.runId(), 0, replayPolls.asFlux(), terminalPolls.asFlux()).subscribe(reader);
        try {
            assertThat(readerSubscribed.await(3, TimeUnit.SECONDS)).isTrue();
            replayPolls.emitNext(0L, Sinks.EmitFailureHandler.FAIL_FAST);
            assertThat(received).extracting(AiChatRuns.Event::sequence).containsExactly(1L);
            // Deterministically run the terminal check while DONE is still queued by concatMap.
            terminalPolls.emitNext(0L, Sinks.EmitFailureHandler.FAIL_FAST);
            assertThat(completed).isFalse();
            assertThat(error.get()).isNull();

            reader.request(1);
            assertThat(received).extracting(event -> event.event().path("type").asText())
                    .containsExactly("CONTENT", "DONE");
            // The private completion sentinel also obeys demand and is never delivered.
            reader.request(1);
            assertThat(completed).isTrue();
            assertThat(error.get()).isNull();
        } finally { reader.dispose(); }
    }

    @Test void waitingInputEndsTheRunWithoutMarkingItFailed() {
        var runs = new AiChatRuns();
        var lifetime = new OrchestrationRun();
        lifetime.markWaitingInput();
        var finalized = new CompletableFuture<Void>();
        var snapshot = runs.start("session", Flux.empty(), finalized, () -> lifetime);

        finalized.complete(null);

        var finished = runs.snapshot(snapshot.runId());
        assertThat(finished.status()).isEqualTo("WAITING_INPUT");
        assertThat(finished.finalized()).isTrue();
        assertThat(lifetime.isFailed()).isFalse();
    }

    @Test void sourceFailureWaitsForFinalizerBeforeEndingReplay() throws Exception {
        var runs = new AiChatRuns();
        var finalized = new CompletableFuture<Void>();
        var lifetime = new OrchestrationRun();
        var failed = new CountDownLatch(1);
        var failure = new BusinessException(429, "Quota exceeded");
        var snapshot = runs.start("session", Flux.<AgentEvent>error(failure)
                .doFinally(signal -> failed.countDown()), finalized, () -> lifetime);
        assertThat(failed.await(3, TimeUnit.SECONDS)).isTrue();
        var replay = runs.events(snapshot.runId(), 0).collectList().toFuture();
        assertThat(replay.isDone()).isFalse();
        assertThat(runs.snapshot(snapshot.runId()).status()).isEqualTo("FAILED");
        assertThat(runs.snapshot(snapshot.runId()).finalized()).isFalse();
        assertThat(runs.snapshot(snapshot.runId()).error()).isEqualTo("Quota exceeded");
        finalized.complete(null);
        assertThat(runs.snapshot(snapshot.runId()).finalized()).isTrue();
        assertThatThrownBy(() -> replay.get(3, TimeUnit.SECONDS))
                .isInstanceOf(java.util.concurrent.ExecutionException.class).hasCause(failure);
    }

    @Test void stopWithoutPublishedLifetimeWaitsForFinalizer() throws Exception {
        var runs = new AiChatRuns();
        var finalized = new CompletableFuture<Void>();
        var subscribed = new CountDownLatch(1);
        var snapshot = runs.start("session", Flux.<AgentEvent>never()
                .doOnSubscribe(ignored -> subscribed.countDown()), finalized, () -> null);
        assertThat(subscribed.await(3, TimeUnit.SECONDS)).isTrue();
        runs.stop(snapshot.runId());
        // A missing lifetime is not proof that an admitted callback has exited.
        assertThat(runs.snapshot(snapshot.runId()).status()).isEqualTo("STOPPING");
        finalized.complete(null);
        assertThat(runs.snapshot(snapshot.runId()).status()).isEqualTo("CANCELLED");
    }

    @Test void disconnectAndReplayNeverResubscribeExecutionAndStopWaitsForFinalization() throws Exception {
        var runs = new AiChatRuns();
        var source = Sinks.many().unicast().<AgentEvent>onBackpressureBuffer();
        var finalized = new CompletableFuture<Void>();
        var lifetime = new OrchestrationRun();
        var started = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var subscriptions = new AtomicInteger();
        var snapshot = runs.start("session", source.asFlux().doOnSubscribe(s -> {
            subscriptions.incrementAndGet(); started.countDown();
        }).doOnCancel(cancelled::countDown), finalized, () -> lifetime);
        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        source.tryEmitNext(AgentEvent.content("hello"));
        assertThat(runs.events(snapshot.runId(), 0).next().block(Duration.ofSeconds(3)).sequence()).isEqualTo(1);
        // next() cancels the browser subscriber only.
        assertThat(cancelled.getCount()).isEqualTo(1);
        source.tryEmitNext(AgentEvent.content(" world"));
        assertThat(runs.events(snapshot.runId(), 1).next().block(Duration.ofSeconds(3)).sequence()).isEqualTo(2);
        assertThat(runs.snapshot(snapshot.runId()).content()).isEqualTo("hello world");
        assertThat(subscriptions).hasValue(1);
        runs.stop(snapshot.runId());
        assertThat(cancelled.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(lifetime.isCancelled()).isTrue();
        assertThat(runs.snapshot(snapshot.runId()).status()).isEqualTo("STOPPING");
        finalized.complete(null);
        assertThat(runs.snapshot(snapshot.runId()).status()).isEqualTo("CANCELLED");
    }

    @Test void boundedReplayReportsGapAndSnapshotProvidesNewWaterline() throws Exception {
        var runs = new AiChatRuns();
        var done = new CompletableFuture<Void>();
        var emitted = new CountDownLatch(1);
        var snapshot = runs.start("session", Flux.range(0, 600).map(i -> AgentEvent.content("x"))
                .doOnComplete(() -> { done.complete(null); emitted.countDown(); }), done, () -> null);
        assertThat(emitted.await(3, TimeUnit.SECONDS)).isTrue();
        var latest = runs.snapshot(snapshot.runId());
        assertThat(latest.events()).hasSize(512);
        assertThat(latest.latestSequence()).isEqualTo(600);
        assertThat(latest.oldestSequence()).isEqualTo(89);
        assertThat(latest.content()).hasSize(600);
        assertThat(latest.presentationEvents()).isEmpty();
        assertThat(latest.finalized()).isTrue();
        assertThatThrownBy(() -> runs.events(snapshot.runId(), 0)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("gap");
        assertThat(runs.events(snapshot.runId(), 599).collectList().block(Duration.ofSeconds(3)))
                .extracting(AiChatRuns.Event::sequence).containsExactly(600L);
        assertThat(runs.events(snapshot.runId(), 600).collectList().block(Duration.ofSeconds(3))).isEmpty();
    }

    @Test void processRestartCannotRecoverOrRedispatchRun() {
        var restarted = new AiChatRuns();
        assertThat(restarted.latest("session")).isNull();
        assertThatThrownBy(() -> restarted.snapshot("old-run")).isInstanceOf(BusinessException.class)
                .hasMessageContaining("Never resend");
    }

    @Test void displayFactsSurviveContentEvictionAtTheSnapshotWaterline() throws Exception {
        var runs = new AiChatRuns();
        var emitted = new CountDownLatch(1);
        var done = new CompletableFuture<Void>();
        var snapshot = runs.start("session", Flux.concat(Flux.just(AgentEvent.toolResult("lookup", "result", "agent")),
                Flux.range(0, 600).map(i -> AgentEvent.content("x")))
                .doOnComplete(emitted::countDown), done, () -> null);
        assertThat(emitted.await(3, TimeUnit.SECONDS)).isTrue();
        var latest = runs.snapshot(snapshot.runId());
        assertThat(latest.latestSequence()).isEqualTo(601);
        assertThat(latest.presentationEvents()).singleElement().satisfies(event ->
                assertThat(event.path("type").asText()).isEqualTo("TOOL_RESULT"));
        assertThat(latest.finalized()).isFalse();
        done.complete(null);
        assertThat(runs.snapshot(snapshot.runId()).finalized()).isTrue();
    }

    @Test void sideEffectFailuresAreCountedWithoutChangingOutcome() {
        var runs = new AiChatRuns();
        var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        runs.setMetrics(metrics);
        var notifications = org.mockito.Mockito.mock(ChatNotificationService.class);
        var stats = org.mockito.Mockito.mock(ChatRunStatsService.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("notification down"))
                .when(notifications).runFinished(org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.doThrow(new IllegalStateException("stats down")).when(stats)
                .record(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.anyInt());
        runs.setNotifications(notifications);
        runs.setStats(stats);
        var finalized = new CompletableFuture<Void>();
        var snapshot = runs.start("session", Flux.empty(), finalized, () -> null);

        finalized.complete(null);

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            assertThat(runs.snapshot(snapshot.runId()).status()).isEqualTo("COMPLETED");
            assertThat(metrics.counter("easyshell.ai.run.side-effect.failures",
                    "stage", "chat-run-notification").count()).isEqualTo(1.0);
            assertThat(metrics.counter("easyshell.ai.run.side-effect.failures",
                    "stage", "chat-run-stats").count()).isEqualTo(1.0);
        });
    }

    @Test void oversizedEventForcesGapWithoutKeepingPayload() throws Exception {
        var runs = new AiChatRuns();
        var done = new CompletableFuture<Void>();
        var emitted = new CountDownLatch(1);
        var snapshot = runs.start("session", Flux.just(AgentEvent.content("x".repeat(3 * 1024 * 1024)))
                .doOnComplete(() -> { done.complete(null); emitted.countDown(); }), done, () -> null);
        assertThat(emitted.await(3, TimeUnit.SECONDS)).isTrue();
        var latest = runs.snapshot(snapshot.runId());
        assertThat(latest.events()).isEmpty();
        assertThat(latest.content()).hasSize(1024 * 1024);
        assertThat(latest.contentTruncated()).isTrue();
        assertThatThrownBy(() -> runs.events(snapshot.runId(), 0)).hasMessageContaining("gap");
    }

    @Test void recentDeliverySettingsSurviveCompletedRuns() {
        var runs = new AiChatRuns();
        var settings = new AiChatRuns.DeliverySettings("p", "m", java.util.List.of("host-1"),
                "PLAN", "expert", true);
        var finalized = new CompletableFuture<Void>();
        runs.start("session", Flux.never(), finalized, () -> null, ignored -> { }, settings);

        finalized.complete(null);

        assertThat(runs.deliverySettings("session")).isEqualTo(settings);
    }

    @Test void recentDeliverySettingsSurviveWaitingInput() {
        var runs = new AiChatRuns();
        var settings = new AiChatRuns.DeliverySettings("p", "m", java.util.List.of("host-1"),
                "PLAN", "expert", true);
        var lifetime = new OrchestrationRun();
        lifetime.markWaitingInput();
        var finalized = new CompletableFuture<Void>();
        runs.start("session", Flux.never(), finalized, () -> lifetime, ignored -> { }, settings);

        finalized.complete(null);

        assertThat(runs.deliverySettings("session")).isEqualTo(settings);
    }

    @Test void activeRunSettingsRemainAuthoritativeOverRecentSettings() {
        var runs = new AiChatRuns();
        var first = new AiChatRuns.DeliverySettings("p1", "m1", null, "PLAN", null, true);
        var second = new AiChatRuns.DeliverySettings("p2", "m2", null, "BUILD", null, true);
        var firstFinalized = new CompletableFuture<Void>();
        runs.start("session", Flux.never(), firstFinalized, () -> null, ignored -> { }, first);
        var secondFinalized = new CompletableFuture<Void>();
        runs.start("session", Flux.never(), secondFinalized, () -> null, ignored -> { }, second);

        assertThat(runs.deliverySettings("session")).isEqualTo(second);
        firstFinalized.complete(null);
        secondFinalized.complete(null);
        assertThat(runs.deliverySettings("session")).isEqualTo(second);
    }

    @Test void recentDeliverySettingsExpire() {
        var runs = new AiChatRuns();
        org.springframework.test.util.ReflectionTestUtils.setField(runs, "recentDeliverySettingsTtlMs", 0L);
        var settings = new AiChatRuns.DeliverySettings("p", "m", null, "PLAN", null, true);
        var finalized = new CompletableFuture<Void>();
        runs.start("session", Flux.never(), finalized, () -> null, ignored -> { }, settings);
        finalized.complete(null);

        assertThat(runs.deliverySettings("session")).isNull();
    }
}
