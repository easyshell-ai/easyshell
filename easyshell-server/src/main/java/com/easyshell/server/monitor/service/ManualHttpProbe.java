package com.easyshell.server.monitor.service;

import com.easyshell.server.monitor.service.MonitorProbeExecutor.HttpSample;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Outcome;
import com.fasterxml.jackson.databind.JsonNode;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.resources.LoopResources;

import java.net.URI;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Manual probes only. Managed targets must always go through ManagedNetworkProbe. */
final class ManualHttpProbe implements AutoCloseable {
    static final int GLOBAL_LIMIT = 16;
    static final int TARGET_LIMIT = 2;
    static final int BANDWIDTH_LIMIT = 2;
    static final int WAIT_LIMIT = 20;
    private static final int OUTSTANDING_LIMIT = GLOBAL_LIMIT + WAIT_LIMIT;
    private static final int MAX_REDIRECTS = 4;
    private static final Outcome BUSY = new Outcome("UNKNOWN", "HTTP probe capacity exhausted", "HTTP_BUSY", Map.of());
    private static final Outcome STOPPED = new Outcome("UNKNOWN", "HTTP probe stopped", "HTTP_STOPPED", Map.of());
    private static final Outcome TIMEOUT = new Outcome("UNKNOWN", "HTTP probe timed out", "TIMEOUT", Map.of());
    private static final Outcome FAILED = new Outcome("FAILED", "HTTP probe I/O failed", "NETWORK_IO_FAILED", Map.of());

    record Reading(Outcome outcome, LocalDateTime observedAt, long durationMs) { }
    record Completion(Consumer<Reading> persist, Runnable released) { }

    private record Target(String host, int port) {
        static Target of(URI uri) {
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
            int port = uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
            return new Target(host, port);
        }
    }

    private static final class Transfer {
        final Target target;
        final Sinks.Empty<Void> ready = Sinks.empty();

        Transfer(Target target) {
            this.target = target;
        }
    }

    // The local queue consumes the run budget, but it is not endpoint latency or download time.
    private static final class Timing {
        final long started = System.nanoTime();
        final long deadline;
        long waiting;

        Timing(int seconds) {
            deadline = started + TimeUnit.SECONDS.toNanos(seconds);
        }
    }

    private final Set<Transfer> active = new HashSet<>();
    private final ArrayDeque<Transfer> waiting = new ArrayDeque<>();
    private int outstanding;
    private int bandwidthCount;
    private final LoopResources loops = LoopResources.create("monitor-http", 2, true);
    private final Scheduler deadlines = Schedulers.newSingle("monitor-http-deadline", true);
    private HttpClient cold;
    private record Pool(ConnectionProvider provider, HttpClient client) { }
    private final Map<Target, Pool> shared = new LinkedHashMap<>(GLOBAL_LIMIT, 0.75f, true);
    private final Sinks.Empty<Void> stopping = Sinks.empty();
    private boolean closed;

    // One task per reservation, retained until the transaction (including its failure path) returns.
    // This bounds the queue even if the database stalls, without ever blocking an I/O or timer thread.
    private final ThreadPoolExecutor completions = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(OUTSTANDING_LIMIT), task -> {
                var thread = new Thread(task, "monitor-http-complete");
                thread.setDaemon(true);
                return thread;
            });

    /** A null result transfers completion to the callback. The synchronous API has no callback. */
    Outcome execute(URI uri, int seconds, boolean bandwidth, JsonNode config, Completion completion) {
        if (seconds < 1 || seconds > 120) return new Outcome("FAILED", "Invalid HTTP timeout", "INVALID_TIMEOUT", Map.of());
        Timing timing = new Timing(seconds);
        boolean reuse = "REUSE".equals(config.path("connectionMode").textValue());
        long limit = MonitorProbeExecutor.bodyLimit(bandwidth, config);
        synchronized (this) {
            if (closed) return STOPPED;
            if (outstanding >= OUTSTANDING_LIMIT || bandwidth && bandwidthCount >= BANDWIDTH_LIMIT) return BUSY;
            outstanding++;
            if (bandwidth) bandwidthCount++;
        }
        boolean handedOff = false;
        try {
            // One timeout covers pool acquisition, DNS, TLS, redirects and the entire streaming body.
            Mono<Outcome> sample = Mono.defer(() -> fetch(uri, reuse, limit, bandwidth ? 0 : MAX_REDIRECTS, timing))
                    .timeout(Duration.ofNanos(Math.max(1, timing.deadline - System.nanoTime())), deadlines)
                    .map(response -> {
                        long finished = System.nanoTime();
                        if (finished - timing.deadline >= 0) return TIMEOUT;
                        return MonitorProbeExecutor.measured(response, bandwidth, config,
                                TimeUnit.NANOSECONDS.toMillis(finished - timing.started - timing.waiting));
                    })
                    .takeUntilOther(stopping.asMono()).defaultIfEmpty(STOPPED)
                    .onErrorReturn(Busy.class, BUSY)
                    .onErrorReturn(TimeoutException.class, TIMEOUT)
                    .onErrorReturn(FAILED)
                    .map(result -> new Outcome(result.status(),
                            result.message() + (reuse ? " [connectionMode=REUSE]" : " [connectionMode=COLD]"),
                            result.errorCode(), result.metrics()));
            if (completion == null) return sample.block();
            sample.subscribe(outcome -> {
                var reading = new Reading(outcome, LocalDateTime.now().truncatedTo(ChronoUnit.MICROS),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timing.started));
                completions.execute(() -> {
                    try {
                        completion.persist().accept(reading);
                    } finally {
                        // A coalesced follow-up can claim this slot as soon as the marker is transferred.
                        release(bandwidth);
                        completion.released().run();
                    }
                });
            });
            handedOff = true;
            return null;
        } finally {
            if (!handedOff) release(bandwidth);
        }
    }

    private record Hop(int status, long bytes, URI redirect) { }
    private static final class Busy extends RuntimeException { }

    private Mono<HttpSample> fetch(URI uri, boolean reuse, long limit, int redirects, Timing timing) {
        long queuedAt = System.nanoTime();
        if (queuedAt - timing.deadline >= 0) return Mono.error(new TimeoutException());
        var transfer = new Transfer(Target.of(uri));
        return acquire(transfer).then(Mono.<Hop>defer(() -> {
                    long started = System.nanoTime();
                    if (started - timing.deadline >= 0) return Mono.error(new TimeoutException());
                    timing.waiting += started - queuedAt;
                    return request(client(transfer, reuse), uri, limit, redirects);
                }))
                .doFinally(signal -> finish(transfer))
                .flatMap(hop -> hop.redirect() == null
                        ? Mono.just(new HttpSample(hop.status(), hop.bytes()))
                        : fetch(hop.redirect(), reuse, limit, redirects - 1, timing));
    }

    private Mono<Hop> request(HttpClient client, URI uri, long limit, int redirects) {
        return client.get().uri(uri).response((response, body) -> Mono.defer(() -> {
            int status = response.status().code();
            if (redirects > 0 && (status == 301 || status == 302 || status == 303
                    || status == 307 || status == 308)) {
                URI next = uri.resolve(response.responseHeaders().get("Location"));
                if (!MonitorProbeExecutor.validHttpTarget(next)) throw new IllegalArgumentException("Invalid redirect");
                if (!"https".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(next.getScheme())) {
                    return Mono.just(new Hop(status, 0, next));
                }
            }
            // Count bytes while Netty owns the buffers. Cancellation at the cap discards the connection.
            return body.scan(0L, (count, buffer) -> Math.min(limit, count + buffer.readableBytes()))
                    .takeUntil(bytes -> bytes >= limit).last().map(bytes -> new Hop(status, bytes, null));
        })).single();
    }

    private boolean full(Target target) {
        return active.stream().filter(transfer -> target.equals(transfer.target)).count() >= TARGET_LIMIT;
    }

    // A normal 4+16 batch can target a single origin. Wait asynchronously, within the same deadline.
    private synchronized Mono<Void> acquire(Transfer transfer) {
        if (closed) return Mono.error(new Busy());
        if (active.size() < GLOBAL_LIMIT && !full(transfer.target)) {
            active.add(transfer);
            return Mono.empty();
        }
        if (waiting.size() >= WAIT_LIMIT) return Mono.error(new Busy());
        waiting.addLast(transfer);
        return transfer.ready.asMono();
    }

    private void finish(Transfer transfer) {
        Transfer next;
        synchronized (this) {
            if (!active.remove(transfer)) {
                waiting.remove(transfer);
                return;
            }
            if (closed) return;
            // Skip saturated origins while preserving the order of eligible transfers.
            next = waiting.stream().filter(candidate -> !full(candidate.target)).findFirst().orElse(null);
            if (next == null) return;
            waiting.remove(next);
            active.add(next);
        }
        next.ready.tryEmitEmpty();
    }

    private synchronized HttpClient client(Transfer transfer, boolean reuse) {
        if (closed || !active.contains(transfer)) throw new Busy();
        if (!reuse) {
            if (cold == null) cold = HttpClient.newConnection().runOn(loops).keepAlive(false).disableRetry(true);
            return cold;
        }
        Pool pool = shared.get(transfer.target);
        if (pool == null) {
            // Reactor's connection limit is per remote address. Also cap the number of idle origins.
            if (shared.size() >= GLOBAL_LIMIT) {
                Target idle = shared.keySet().stream()
                        .filter(key -> active.stream().noneMatch(s -> s.target.equals(key))).findFirst().orElseThrow();
                shared.remove(idle).provider().dispose();
            }
            var provider = ConnectionProvider.builder("monitor-http")
                    .maxConnections(TARGET_LIMIT).pendingAcquireMaxCount(TARGET_LIMIT)
                    .pendingAcquireTimeout(Duration.ofMillis(250)).maxIdleTime(Duration.ofSeconds(60)).build();
            pool = new Pool(provider, HttpClient.create(provider).runOn(loops).disableRetry(true));
            shared.put(transfer.target, pool);
        }
        return pool.client();
    }

    private synchronized void release(boolean bandwidth) {
        if (bandwidth) bandwidthCount--;
        if (--outstanding == 0 && closed) completions.shutdown();
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            if (outstanding == 0) completions.shutdown();
        }
        stopping.tryEmitEmpty();
        shared.values().forEach(pool -> pool.provider().dispose());
        deadlines.dispose();
        loops.dispose();
    }
}
