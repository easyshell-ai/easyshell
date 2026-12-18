package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ChatRunEndedEvent")
class AiChatRunEndedEventTest {
    @Test
    void finalizerPublishesCompletedEventAfterTheRunClosesSteerAdmission() {
        var runs = new AiChatRuns();
        List<ChatRunEndedEvent> events = new ArrayList<>();
        runs.setEventPublisher(event -> events.add((ChatRunEndedEvent) event));
        var finalized = new CompletableFuture<Void>();
        var settings = new AiChatRuns.DeliverySettings("p", "m", List.of("host-1"), "PLAN", "expert", true);
        runs.start("chat", Flux.never(), finalized, () -> null, ignored -> { }, settings);

        assertThat(runs.acceptsSteer("chat")).isTrue();
        assertThat(runs.deliverySettings("chat")).isEqualTo(settings);
        finalized.complete(null);

        assertThat(events).hasSize(1);
        assertThat(events.get(0).status()).isEqualTo("COMPLETED");
        assertThat(events.get(0).stoppedByUser()).isFalse();
        assertThat(events.get(0).waitingInput()).isFalse();
        assertThat(runs.acceptsSteer("chat")).isFalse();
    }

    @Test
    void waitingInputEventNeverClaimsAQueueWake() {
        var runs = new AiChatRuns();
        List<ChatRunEndedEvent> events = new ArrayList<>();
        runs.setEventPublisher(event -> events.add((ChatRunEndedEvent) event));
        var lifetime = new OrchestrationRun();
        lifetime.markWaitingInput();
        var finalized = new CompletableFuture<Void>();
        runs.start("chat", Flux.never(), finalized, () -> lifetime);

        finalized.complete(null);

        assertThat(events).hasSize(1);
        assertThat(events.get(0).status()).isEqualTo("WAITING_INPUT");
        assertThat(events.get(0).waitingInput()).isTrue();
    }

    @Test
    void explicitStopCarriesStoppedByUser() {
        var runs = new AiChatRuns();
        List<ChatRunEndedEvent> events = new ArrayList<>();
        runs.setEventPublisher(event -> events.add((ChatRunEndedEvent) event));
        var lifetime = new OrchestrationRun();
        var finalized = new CompletableFuture<Void>();
        var snapshot = runs.start("chat", Flux.never(), finalized, () -> lifetime);

        runs.stop(snapshot.runId());
        finalized.complete(null);

        assertThat(events).hasSize(1);
        assertThat(events.get(0).status()).isEqualTo("CANCELLED");
        assertThat(events.get(0).stoppedByUser()).isTrue();
        assertThat(lifetime.isStoppedByUser()).isTrue();
    }

    @Test
    void steerAppliedEventKeepsOriginalTextAndReplaysOnceByMessageId() {
        var runs = new AiChatRuns();
        var source = reactor.core.publisher.Sinks.many().unicast()
                .<com.easyshell.server.ai.orchestrator.AgentEvent>onBackpressureBuffer();
        var started = runs.start("chat", source.asFlux(), new CompletableFuture<>(), () -> null);
        source.tryEmitNext(com.easyshell.server.ai.orchestrator.AgentEvent.steerApplied(70L, "original secret", "user"));
        source.tryEmitComplete();

        var replay = runs.events(started.runId(), 0).take(1).collectList().block();
        assertThat(replay).hasSize(1);
        assertThat(replay.get(0).event().path("type").asText()).isEqualTo("STEER_APPLIED");
        assertThat(replay.get(0).event().path("messageId").asLong()).isEqualTo(70L);
        assertThat(replay.get(0).event().path("messageRole").asText()).isEqualTo("user");
        assertThat(replay.get(0).event().path("content").asText()).isEqualTo("original secret");
    }
}
