package com.easyshell.server.monitor.service;

import com.easyshell.server.monitor.model.MonitorProbe;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ManualHttpProbeTest {
    private static final String REUSE = "{\"connectionMode\":\"REUSE\"}";
    private final MonitorProbeExecutor executor = new MonitorProbeExecutor(new ObjectMapper());
    private final List<HttpServer> servers = new ArrayList<>();
    private final ThreadPoolExecutor handlers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8));
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        release.countDown();
        executor.shutdown();
        servers.forEach(server -> server.stop(0));
        handlers.shutdownNow();
    }

    @Test
    void onlyExplicitReuseSharesConnectionsAndBothModesReportTheirMeasurementBasis() throws Exception {
        var ports = new CopyOnWriteArrayList<Integer>();
        String url = server(exchange -> {
            try (exchange) {
                ports.add(exchange.getRemoteAddress().getPort());
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write(new byte[]{1, 2});
            }
        });
        for (String config : List.of("{}", "{\"connectionMode\":\"reuse\"}")) {
            var cold = async(probe("HTTP", url, config)).get(8, TimeUnit.SECONDS).outcome();
            assertThat(cold.status()).isEqualTo("HEALTHY");
            assertThat(cold.message()).contains("connectionMode=COLD");
        }
        assertThat(ports).hasSize(2).doesNotHaveDuplicates();
        for (int i = 0; i < 4; i++) {
            var reused = async(probe("HTTP", url, REUSE)).get(8, TimeUnit.SECONDS).outcome();
            assertThat(reused.message()).contains("connectionMode=REUSE");
            assertThat(reused.metrics().get("body_bytes").value()).isEqualTo(2);
        }
        assertThat(ports).hasSize(6);
        assertThat(ports.subList(2, 6)).doesNotContain(ports.get(0), ports.get(1));
        assertThat(ports.stream().skip(2).distinct().count()).isLessThanOrEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "BANDWIDTH"})
    void cancelsAtTheStreamingCapBeforeThePeerFinishes(String kind) throws Exception {
        int limit = kind.equals("HTTP") ? 1024 * 1024 : 64 * 1024;
        String url = server(exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 2L * limit);
                byte[] chunk = new byte[8192];
                for (int n = 0; n < limit; n += chunk.length) exchange.getResponseBody().write(chunk);
                exchange.getResponseBody().flush();
                awaitRelease();
            }
        });
        var result = async(probe(kind, url, "{\"maxBytes\":1,\"connectionMode\":\"REUSE\"}"))
                .get(8, TimeUnit.SECONDS).outcome();
        assertThat(result.status()).isEqualTo("HEALTHY");
        assertThat(result.metrics().get(kind.equals("HTTP") ? "body_bytes" : "bytes").value()).isEqualTo(limit);
    }

    @Test
    void slowActiveBodyTimesOutOnceEvenAfterARedirect() throws Exception {
        var writes = new AtomicInteger();
        String url = server(exchange -> {
            try (exchange) {
                if (exchange.getRequestURI().getPath().equals("/")) {
                    exchange.getResponseHeaders().add("Location", "/slow");
                    exchange.sendResponseHeaders(302, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, 0);
                do {
                    exchange.getResponseBody().write('x');
                    exchange.getResponseBody().flush();
                    writes.incrementAndGet();
                } while (!release.await(40, TimeUnit.MILLISECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        var probe = probe("HTTP", url, REUSE);
        probe.setTimeoutSeconds(2);
        var reading = async(probe).get(5, TimeUnit.SECONDS);
        assertThat(writes.get()).isGreaterThan(1);
        assertThat(reading.outcome().status()).isEqualTo("UNKNOWN");
        assertThat(reading.outcome().errorCode()).isEqualTo("TIMEOUT");
        assertThat(reading.outcome().metrics()).isEmpty();
        assertThat(reading.durationMs()).isBetween(1800L, 4500L);
    }

    @Test
    void targetBudgetIncludesOverridesAndRedirectsAndBandwidthNeverFollows() throws Exception {
        var started = new CountDownLatch(2);
        var hits = new AtomicInteger();
        String target = server(exchange -> {
            try (exchange) {
                hits.incrementAndGet();
                started.countDown();
                awaitRelease();
                exchange.sendResponseHeaders(200, 1);
                exchange.getResponseBody().write('x');
            }
        });
        String redirect = server(exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Location", target);
                exchange.sendResponseHeaders(302, -1);
            }
        });
        var first = async(probe("HTTP", redirect, "{\"url\":\"" + target + "one\"}"));
        var second = async(probe("BANDWIDTH", target + "two", REUSE));
        assertThat(started.await(8, TimeUnit.SECONDS)).isTrue();
        var queued = async(probe("HTTP", target + "three", REUSE));
        var redirected = async(probe("HTTP", redirect, null));
        assertThat(executor.execute(probe("BANDWIDTH", redirect, null)).errorCode()).isEqualTo("BANDWIDTH_FAILED");
        assertThat(hits.get()).isEqualTo(2);
        assertThat(queued).isNotDone();
        assertThat(redirected).isNotDone();
        release.countDown();
        assertThat(first.get(5, TimeUnit.SECONDS).outcome().status()).isEqualTo("HEALTHY");
        assertThat(second.get(5, TimeUnit.SECONDS).outcome().status()).isEqualTo("HEALTHY");
        assertThat(queued.get(5, TimeUnit.SECONDS).outcome().status()).isEqualTo("HEALTHY");
        assertThat(redirected.get(5, TimeUnit.SECONDS).outcome().status()).isEqualTo("HEALTHY");
        assertThat(hits.get()).isEqualTo(4);
    }

    @Test
    void sameOriginBatchQueuesWithinItsDeadlineAndNeverSendsExpiredWork() throws Exception {
        var entered = new CountDownLatch(2);
        var hits = new AtomicInteger();
        var inFlight = new AtomicInteger();
        var peak = new AtomicInteger();
        String target = server(exchange -> {
            try (exchange) {
                hits.incrementAndGet();
                peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                entered.countDown();
                awaitRelease();
                inFlight.decrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        var batch = new ArrayList<CompletableFuture<ManualHttpProbe.Reading>>();
        for (int i = 0; i < 20; i++) {
            var request = probe("HTTP", target + i, null);
            request.setTimeoutSeconds(6);
            batch.add(async(request));
        }
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        var impatient = probe("HTTP", target + "expired", null);
        impatient.setTimeoutSeconds(1);
        assertThat(async(impatient).get(3, TimeUnit.SECONDS).outcome().errorCode()).isEqualTo("TIMEOUT");
        assertThat(hits.get()).isEqualTo(2);
        release.countDown();
        for (var reading : batch) {
            assertThat(reading.get(6, TimeUnit.SECONDS).outcome().status()).isEqualTo("HEALTHY");
        }
        var last = batch.get(19).join();
        assertThat(last.durationMs() - last.outcome().metrics().get("response_ms").value()).isGreaterThan(600);
        assertThat(hits.get()).isEqualTo(20);
        assertThat(peak.get()).isEqualTo(2);
    }

    @Test
    void saturatedCompletionsHoldBandwidthReservationsButFreeTheNetwork() throws Exception {
        String target = server(exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        String other = server(exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        var finishing = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) {
            assertThat(MonitorProbeExecutor.executeForWorker(executor, probe("BANDWIDTH", target, null), reading -> {
                finishing.countDown();
                awaitRelease();
            }, () -> {})).isNull();
        }
        assertThat(finishing.await(8, TimeUnit.SECONDS)).isTrue();
        assertThat(executor.execute(probe("HTTP", target, null)).status()).isEqualTo("HEALTHY");
        assertThat(executor.execute(probe("BANDWIDTH", other, null)).errorCode()).isEqualTo("HTTP_BUSY");
        assertThat(executor.execute(probe("HTTP", other, null)).status()).isEqualTo("HEALTHY");
        release.countDown();
    }

    @Test
    void globalBudgetRejectsWithoutWaitingAndShutdownSettlesOutstandingRequests() throws Exception {
        var listeners = new ArrayList<ServerSocket>();
        var readings = new ArrayList<CompletableFuture<ManualHttpProbe.Reading>>();
        try {
            for (int i = 0; i < ManualHttpProbe.GLOBAL_LIMIT + ManualHttpProbe.WAIT_LIMIT; i++) {
                if (i % ManualHttpProbe.TARGET_LIMIT == 0) {
                    listeners.add(new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")));
                }
                int port = listeners.get(listeners.size() - 1).getLocalPort();
                readings.add(async(probe("HTTP", "http://127.0.0.1:" + port + "/", null)));
            }
            var extra = probe("HTTP", "http://127.0.0.1:1/", null);
            assertThat(executor.execute(extra).errorCode()).isEqualTo("HTTP_BUSY");
            executor.shutdown();
            for (var reading : readings) {
                assertThat(reading.get(5, TimeUnit.SECONDS).outcome().errorCode()).isEqualTo("HTTP_STOPPED");
            }
            assertThat(executor.execute(extra).errorCode()).isEqualTo("HTTP_STOPPED");
        } finally {
            for (var listener : listeners) listener.close();
        }
    }

    @Test
    void reuseNeverSelectsTheManualTransportForManagedTargets() throws Exception {
        var probe = probe("HTTP", "https://127.0.0.1/", REUSE);
        probe.setManaged(true);
        var response = MonitorProbeExecutor.executeForWorker(executor, probe, reading -> {
            throw new AssertionError("Unexpected asynchronous managed probe");
        }, () -> {});
        assertThat(response.errorCode()).isEqualTo("PROTECTED_ADDRESS");
    }

    private CompletableFuture<ManualHttpProbe.Reading> async(MonitorProbe probe) throws Exception {
        var result = new CompletableFuture<ManualHttpProbe.Reading>();
        assertThat(MonitorProbeExecutor.executeForWorker(executor, probe, result::complete, () -> {})).isNull();
        return result;
    }

    private String server(HttpHandler handler) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        servers.add(server);
        server.setExecutor(handlers);
        server.createContext("/", handler);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static MonitorProbe probe(String kind, String url, String config) {
        var probe = new MonitorProbe();
        probe.setKind(kind);
        probe.setTarget(url);
        probe.setConfigJson(config);
        probe.setTimeoutSeconds(15);
        return probe;
    }

    private void awaitRelease() {
        try {
            release.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
