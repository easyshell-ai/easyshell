package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import reactor.core.Disposable;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.ToLongFunction;
import java.util.stream.IntStream;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/** Observational baseline using the default pollers, with no HTTP, model or persistence. */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_CHAT_DELIVERY_PERF", matches = "1")
class AiChatRunsDeliveryPerfTest {
    private static final int CHUNKS = 120; // Plus DONE, well below the 512-event and 2 MiB replay limits.
    private static final int SAMPLES = 5;

    @Test
    @Timeout(60)
    void measuresPacedIngressToSubscriber() throws Exception {
        var runs = new AiChatRuns();
        System.out.println("P0 AiChatRuns in-process ingress -> subscriber (no HTTP/model/DB); "
                + CHUNKS + " CONTENT + DONE per run; requested spacing 13-27 ms");
        printSample("warmup (excluded)", measure(runs, 0));

        var samples = new ArrayList<Sample>(SAMPLES);
        for (int i = 1; i <= SAMPLES; i++) {
            var sample = measure(runs, i);
            samples.add(sample);
            printSample("sample " + i, sample);
        }
        System.out.printf("P0 median [min, max] across %d runs: CONTENT p50=%s p95=%s max=%s; DONE=%s%n",
                SAMPLES, medianRange(samples, s -> s.latency().p50()), medianRange(samples, s -> s.latency().p95()),
                medianRange(samples, s -> s.latency().max()), medianRange(samples, Sample::done));
    }

    private static Sample measure(AiChatRuns runs, int seed) throws Exception {
        String sessionId = "synthetic-delivery-" + seed;
        List<String> payloads = IntStream.range(0, CHUNKS).mapToObj(i -> " synthetic chunk " + i).toList();
        var ingress = new ArrayList<Long>(CHUNKS + 1);
        var received = new ArrayList<Delivery>(CHUNKS + 1);
        var sourceReady = new CountDownLatch(1);
        var sourceTerminal = new CompletableFuture<SignalType>();
        var finalized = new CompletableFuture<Void>();
        var readerTerminal = new CompletableFuture<Void>();
        var source = Sinks.many().unicast().<AgentEvent>onBackpressureBuffer();
        var run = runs.start(sessionId, source.asFlux()
                .doOnRequest(ignored -> sourceReady.countDown())
                .doOnNext(ignored -> ingress.add(System.nanoTime())) // Just before AiChatRuns calls append.
                .doFinally(sourceTerminal::complete), finalized, () -> null);

        var fallbackRecoveries = new java.util.concurrent.atomic.AtomicLong();
        Disposable reader = null;
        try {
            assertThat(sourceReady.await(5, SECONDS)).as("source received demand").isTrue();
            // Subscribe (with unbounded demand) before producing anything; use the real delivery path.
            reader = runs.eventsWithWakeup(run.runId(), 0, java.time.Duration.ofSeconds(1), fallbackRecoveries).subscribe(
                    event -> received.add(new Delivery(System.nanoTime(), event)),
                    readerTerminal::completeExceptionally, () -> readerTerminal.complete(null));
            var pacing = new SplittableRandom(seed);
            for (String payload : payloads) {
                MILLISECONDS.sleep(pacing.nextInt(13, 28)); // Vary the phase relative to the reader pollers.
                source.emitNext(AgentEvent.content(payload), Sinks.EmitFailureHandler.FAIL_FAST);
            }
            MILLISECONDS.sleep(pacing.nextInt(13, 28));
            source.emitNext(AgentEvent.done(sessionId), Sinks.EmitFailureHandler.FAIL_FAST);
            source.emitComplete(Sinks.EmitFailureHandler.FAIL_FAST);
            // doFinally runs after terminal propagation into AiChatRuns (which marks the source settled).
            assertThat(sourceTerminal.get(5, SECONDS)).isEqualTo(SignalType.ON_COMPLETE);
            finalized.complete(null);
            readerTerminal.get(5, SECONDS); // Require natural completion, not cancellation after DONE.

            assertThat(ingress).hasSize(CHUNKS + 1);
            assertThat(received).hasSize(CHUNKS + 1);
            var latency = new long[CHUNKS];
            var spacing = new long[CHUNKS - 1];
            var json = JsonNodeFactory.instance;
            for (int i = 0; i < CHUNKS; i++) {
                var delivery = received.get(i);
                assertThat(delivery.event().sequence()).isEqualTo(i + 1L);
                assertThat(delivery.event().event())
                        .isEqualTo(json.objectNode().put("type", "CONTENT").put("content", payloads.get(i)));
                latency[i] = delivery.atNanos() - ingress.get(i);
                if (i > 0) spacing[i - 1] = ingress.get(i) - ingress.get(i - 1);
            }
            var done = received.get(CHUNKS);
            assertThat(done.event().sequence()).isEqualTo(CHUNKS + 1L);
            assertThat(done.event().event()).isEqualTo(json.objectNode().put("type", "DONE").put("sessionId", sessionId));
            var finished = runs.snapshot(run.runId());
            assertThat(finished.status()).isEqualTo("COMPLETED");
            assertThat(finished.finalized()).isTrue();
            assertThat(finished.error()).isNull();
            assertThat(finished.content()).isEqualTo(String.join("", payloads));
            return new Sample(Stats.of(latency), Stats.of(spacing), done.atNanos() - ingress.get(CHUNKS),
                    fallbackRecoveries.get());
        } finally {
            if (reader != null) reader.dispose();
            if (!finalized.isDone()) {
                runs.stop(run.runId());
                finalized.complete(null);
            }
        }
    }

    private static void printSample(String label, Sample sample) {
        System.out.printf("P0 %s: CONTENT latency %s; DONE=%s ms; fallbackRecoveries=%d; actual CONTENT ingress spacing %s%n",
                label, sample.latency().format(), ms(sample.done()), sample.fallbackRecoveries(), sample.spacing().format());
    }

    private static String medianRange(List<Sample> samples, ToLongFunction<Sample> metric) {
        long[] sorted = samples.stream().mapToLong(metric).sorted().toArray();
        return "%s [%s, %s] ms".formatted(ms(sorted[sorted.length / 2]), ms(sorted[0]), ms(sorted[sorted.length - 1]));
    }

    private static String ms(long nanos) {
        return String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0);
    }

    private record Delivery(long atNanos, AiChatRuns.Event event) { }

    private record Sample(Stats latency, Stats spacing, long done, long fallbackRecoveries) { }

    private record Stats(long min, long p50, long p95, long max) {
        static Stats of(long[] nanos) {
            Arrays.sort(nanos);
            // Nearest-rank percentiles, separately for each run.
            return new Stats(nanos[0], nanos[(nanos.length * 50 + 99) / 100 - 1],
                    nanos[(nanos.length * 95 + 99) / 100 - 1], nanos[nanos.length - 1]);
        }

        String format() {
            return "min=%s p50=%s p95=%s max=%s ms".formatted(ms(min), ms(p50), ms(p95), ms(max));
        }
    }
}
