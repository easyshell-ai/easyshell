package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.common.exception.BusinessException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConnectorTransportTest {
    private static final String HOST = "connector-fixture.invalid";
    private static final URI TARGET = URI.create("https://" + HOST + "/v1/search");
    private static final byte[] QUERY = "{\"query\":\"fixture\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] RESULT = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
    private static final Duration BUDGET = Duration.ofSeconds(3);
    private static SSLContext serverTls;
    private static SSLContext clientTls;
    private HttpsServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private final List<InetSocketAddress> destinations = new CopyOnWriteArrayList<>();
    private final AtomicReference<Socket> socket = new AtomicReference<>();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void canonicalizesOnlyFixedHttpsDestinations() {
        assertThat(ConnectorTransport.endpoint("HTTPS://CONNECTOR-FIXTURE.INVALID:443/v1/search")).isEqualTo(TARGET);
        assertThat(ConnectorTransport.endpoint("https://" + HOST)).isEqualTo(TARGET.resolve("/"));
        for (String raw : List.of("http://docs.example/x", "//docs.example/x", "https:docs.example",
                "https://localhost/", "https://127.0.0.1/", "https://[::1]/", "https://docs.example./",
                "https://docs.example:", "https://docs.example:0443/x", "https://docs.example:8443/x",
                "https://user:private@docs.example/", "https://docs.example/x?key=private", "https://docs.example/#",
                "https://docs.example//other", "https://docs.example/../x", "https://docs.example/a/.",
                "https://docs.example/%2e%2e/x", "https://docs.example/x%2fy", "https://docs.example/x;y",
                "https://docs.example/\\x", "https://docs.example/\r\nHost: other", "https://docs.example/" + "x".repeat(2048))) {
            fails(() -> ConnectorTransport.endpoint(raw), 400, "EXTERNAL_INVALID_ENDPOINT");
        }
    }

    @Test
    void validatesAgainAndRejectsCallerHeadersOrMissingApprovalBeforeDns() {
        var lookups = new AtomicInteger();
        try (var transport = transport(host -> {
            lookups.incrementAndGet();
            throw new UnknownHostException(host);
        }, BUDGET)) {
            fails(() -> transport.post(URI.create(TARGET + "?private"), Map.of(), QUERY, null, () -> true),
                    400, "EXTERNAL_INVALID_ENDPOINT");
            for (var headers : List.of(Map.of("Host", HOST), Map.of("Cookie", "private"),
                    Map.of("Authorization", "Basic private"), Map.of("Authorization", "Bearer a b"),
                    Map.of("X-API-Key", "x\r\nInjected: yes"), Map.of("X-API-Key", "${key}"),
                    Map.of("X-API-Key", "x".repeat(2049)), Map.of("Authorization", "Bearer first", "X-API-Key", "second"),
                    Map.of("x-api-key", "first", "X-API-Key", "second"))) {
                fails(() -> transport.post(TARGET, headers, QUERY, null, () -> true), 400, "EXTERNAL_INVALID_HEADERS");
            }
            fails(() -> transport.post(TARGET, Map.of(), new byte[0], null, () -> true), 400, "EXTERNAL_INVALID_REQUEST");
            fails(() -> transport.post(TARGET, Map.of(), QUERY, null, () -> false), 409, "EXTERNAL_NOT_APPROVED");
            fails(() -> transport.post(TARGET, Map.of(), QUERY, null, () -> {
                throw new BusinessException(500, "private");
            }), 409, "EXTERNAL_NOT_APPROVED");
            var run = new OrchestrationRun();
            run.cancel();
            fails(() -> transport.post(TARGET, Map.of(), QUERY, run, () -> true), 409, "EXTERNAL_CANCELLED");
            assertThat(lookups).hasValue(0);
        }
    }

    @Test
    void rejectsMixedAnswersAndUnresolvedNamesWithoutDialing() {
        for (String blocked : List.of("127.0.0.1", "169.254.169.254", "10.0.0.1", "::1", "fc00::1",
                "::ffff:127.0.0.1", "64:ff9b::7f00:1", "2002:7f00:1::", "2001:db8::1")) {
            try (var transport = transport(host -> new InetAddress[]{publicIp(), InetAddress.getByName(blocked)}, BUDGET)) {
                fails(() -> transport.post(TARGET, Map.of(), QUERY, null, () -> true), 403, "EXTERNAL_ADDRESS_DENIED");
            }
        }
        try (var transport = transport(host -> { throw new UnknownHostException(host); }, BUDGET)) {
            fails(() -> transport.post(TARGET, Map.of(), QUERY, null, () -> true), 502, "EXTERNAL_DNS_FAILED");
        }
        var approved = new AtomicBoolean(true);
        try (var transport = transport(host -> {
            approved.set(false);
            return new InetAddress[]{publicIp()};
        }, BUDGET)) {
            fails(() -> transport.post(TARGET, Map.of(), QUERY, null, approved::get), 409, "EXTERNAL_NOT_APPROVED");
        }
        assertThat(destinations).isEmpty();
    }

    @Test
    void pinsOneAnswerPreservesTlsIdentityAndSendsOnlyTheCurrentCredential() throws Exception {
        var seen = new CopyOnWriteArrayList<String>();
        var names = new CopyOnWriteArrayList<String>();
        serve(exchange -> {
            var headers = exchange.getRequestHeaders();
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " " + headers.getFirst("Host")
                    + " " + headers.getFirst("Accept-Encoding") + " " + headers.getFirst("Authorization")
                    + " " + headers.getFirst("X-API-Key") + " " + headers.getFirst("Cookie")
                    + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Set-Cookie", "fixture=private");
            reply(exchange, 200, RESULT, false);
        });
        try (var transport = transport(name -> {
            names.add(name);
            return new InetAddress[]{publicIp(), InetAddress.getByAddress(new byte[]{1, 1, 1, 1})};
        }, BUDGET)) {
            assertThat(transport.post(TARGET, Map.of("Authorization", "Bearer fixture.one"), QUERY,
                    new OrchestrationRun(), () -> true)).isEqualTo(RESULT);
            assertThat(transport.post(TARGET, Map.of("x-api-key", "fixture-two"), QUERY, null, () -> true))
                    .isEqualTo(RESULT);
            assertThat(transport.post(TARGET, Map.of(), QUERY, null, () -> true)).isEqualTo(RESULT);
            assertThat(names).containsExactly(HOST, HOST, HOST);
            assertThat(destinations).hasSize(3).containsOnly(new InetSocketAddress(publicIp(), 443));
            assertThat(seen).containsExactly(
                    "POST /v1/search " + HOST + " identity Bearer fixture.one null null {\"query\":\"fixture\"}",
                    "POST /v1/search " + HOST + " identity null fixture-two null {\"query\":\"fixture\"}",
                    "POST /v1/search " + HOST + " identity null null null {\"query\":\"fixture\"}");

            URI wrong = URI.create("https://other.invalid/v1/search");
            fails(() -> transport.post(wrong, Map.of(), QUERY, null, () -> true), 502, "EXTERNAL_TLS_FAILED");
            assertThat(requests).hasValue(3);
        }
    }

    @Test
    void revocationDuringConnectStopsThePostAndRotationDuringResponseDiscardsTheBytes() throws Exception {
        var approved = new AtomicBoolean(true);
        serve(exchange -> {
            approved.set(false);
            reply(exchange, 200, RESULT, false);
        });
        try (var transport = transport(host -> new InetAddress[]{publicIp()}, BUDGET)) {
            fails(() -> transport.post(TARGET, Map.of("X-API-Key", "fixture"), QUERY, null,
                    () -> destinations.isEmpty()), 409, "EXTERNAL_NOT_APPROVED");
            assertThat(destinations).hasSize(1);
            assertThat(requests).hasValue(0);
            fails(() -> transport.post(TARGET, Map.of(), QUERY, null, approved::get), 409, "EXTERNAL_NOT_APPROVED");
            assertThat(requests).hasValue(1);
        }
    }

    @Test
    void neverFollowsRedirectsOrRetriesAndDoesNotExposeRemoteErrors() throws Exception {
        serve(exchange -> {
            int status = Integer.parseInt(exchange.getRequestURI().getPath().substring(1));
            exchange.getResponseHeaders().set("Location", "/200");
            exchange.getResponseHeaders().set("Retry-After", "1");
            reply(exchange, status, "private upstream details".getBytes(StandardCharsets.UTF_8), false);
        });
        try (var transport = transport(host -> new InetAddress[]{publicIp()}, BUDGET)) {
            record Failure(int upstream, int local, String reason) {}
            var failures = List.of(new Failure(307, 502, "EXTERNAL_REDIRECT"),
                    new Failure(401, 502, "EXTERNAL_AUTH_FAILED"), new Failure(403, 502, "EXTERNAL_FORBIDDEN"),
                    new Failure(429, 429, "EXTERNAL_RATE_LIMITED"), new Failure(503, 503, "EXTERNAL_UNAVAILABLE"),
                    new Failure(504, 504, "EXTERNAL_TIMEOUT"), new Failure(500, 502, "EXTERNAL_HTTP_ERROR"));
            for (var failure : failures) {
                fails(() -> transport.post(TARGET.resolve("/" + failure.upstream()), Map.of(), QUERY, null, () -> true),
                        failure.local(), failure.reason());
            }
            assertThat(requests).hasValue(failures.size());
            assertThat(destinations).hasSize(failures.size());
        }
    }

    @Test
    void enforcesEncodingMediaTypeAndDeclaredAndChunkedSizeLimits() throws Exception {
        byte[] limit = new byte[512 * 1024];
        Arrays.fill(limit, (byte) ' ');
        System.arraycopy(RESULT, 0, limit, 0, RESULT.length);
        serve(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/gzip")) exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            if (path.equals("/html")) exchange.getResponseHeaders().set("Content-Type", "text/html");
            byte[] bytes = path.startsWith("/large") ? Arrays.copyOf(limit, limit.length + 1)
                    : path.equals("/limit") ? limit : RESULT;
            reply(exchange, 200, bytes, path.endsWith("chunked"));
        });
        try (var transport = transport(host -> new InetAddress[]{publicIp()}, BUDGET)) {
            assertThat(transport.post(TARGET.resolve("/limit"), Map.of(), QUERY, null, () -> true)).hasSize(limit.length);
            fails(() -> transport.post(TARGET.resolve("/gzip"), Map.of(), QUERY, null, () -> true),
                    502, "EXTERNAL_UNSUPPORTED_ENCODING");
            fails(() -> transport.post(TARGET.resolve("/html"), Map.of(), QUERY, null, () -> true),
                    502, "EXTERNAL_INVALID_RESPONSE");
            for (String path : List.of("/large", "/large-chunked")) {
                fails(() -> transport.post(TARGET.resolve(path), Map.of(), QUERY, null, () -> true),
                        502, "EXTERNAL_RESPONSE_TOO_LARGE");
            }
        }
    }

    @Test
    void cancellationClosesTheSocketDuringBodyRead() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var run = new OrchestrationRun();
        serve(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            started.countDown();
            awaitRelease(release);
        });
        var caller = Executors.newSingleThreadExecutor();
        try (var transport = transport(host -> new InetAddress[]{publicIp()}, BUDGET)) {
            var pending = caller.submit(() -> fails(() -> transport.post(TARGET, Map.of(), QUERY, run, () -> true),
                    409, "EXTERNAL_CANCELLED"));
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            run.cancel();
            pending.get(1, TimeUnit.SECONDS);
            assertThat(socket.get().isClosed()).isTrue();
        } finally {
            release.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void absoluteDeadlineStopsAnActiveChunkedResponse() throws Exception {
        var finished = new CountDownLatch(1);
        var writes = new AtomicInteger();
        serve(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try {
                for (int i = 0; i < 150; i++) {
                    exchange.getResponseBody().write(' ');
                    exchange.getResponseBody().flush();
                    writes.incrementAndGet();
                    if (finished.await(25, TimeUnit.MILLISECONDS)) return;
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        try (var transport = transport(host -> new InetAddress[]{publicIp()}, Duration.ofSeconds(1))) {
            fails(() -> transport.post(TARGET, Map.of(), QUERY, null, () -> true), 504, "EXTERNAL_TIMEOUT");
            assertThat(writes.get()).isBetween(2, 149);
            assertThat(socket.get().isClosed()).isTrue();
        } finally {
            finished.countDown();
        }
    }

    @Test
    void deadlineIncludesTheResolverAndNoWorkerCanSendAfterTimeout() throws Exception {
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        try (var transport = transport(host -> {
            awaitRelease(release);
            exited.countDown();
            return new InetAddress[]{publicIp()};
        }, Duration.ofMillis(500))) {
            try {
                fails(() -> transport.post(TARGET, Map.of(), QUERY, null, () -> true), 504, "EXTERNAL_TIMEOUT");
            } finally {
                release.countDown();
            }
            assertThat(exited.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(destinations).isEmpty();
        }
    }

    @Test
    void blockedDnsCannotOccupyMoreThanTheGlobalWorkerLimitEvenAfterCancellation() throws Exception {
        var ready = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        var run = new OrchestrationRun();
        var callers = Executors.newFixedThreadPool(4);
        try (var transport = transport(host -> {
            ready.countDown();
            awaitRelease(release);
            return new InetAddress[]{publicIp()};
        }, BUDGET)) {
            var pending = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; i++) {
                pending.add(callers.submit(() -> fails(() -> transport.post(TARGET, Map.of(), QUERY, run, () -> true),
                        409, "EXTERNAL_CANCELLED")));
            }
            assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
            run.cancel();
            for (var call : pending) call.get(1, TimeUnit.SECONDS);
            fails(() -> transport.post(TARGET, Map.of(), QUERY, null, () -> true), 503, "EXTERNAL_BUSY");
            assertThat(destinations).isEmpty();
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    private static void awaitRelease(CountDownLatch release) {
        // Simulate a native resolver that ignores interruption.
        while (true) {
            try {
                release.await(5, TimeUnit.SECONDS);
                return;
            } catch (InterruptedException ignored) { }
        }
    }

    private static void fails(ThrowingCallable action, int status, String reason) {
        assertThatThrownBy(action).isInstanceOfSatisfying(BusinessException.class, error -> {
            assertThat(error.getCode()).isEqualTo(status);
            assertThat(error).hasMessage(reason).hasNoCause();
        });
    }

    private static InetAddress publicIp() throws UnknownHostException {
        return InetAddress.getByAddress(new byte[]{8, 8, 8, 8});
    }

    private ConnectorTransport transport(ConnectorTransport.HostLookup lookup, Duration budget) {
        return new ConnectorTransport(lookup, (raw, address, timeout) -> {
            destinations.add(address);
            socket.set(raw);
            // Only the final dial is redirected. No fixture can reach the advertised address.
            raw.connect(server.getAddress(), timeout);
        }, clientTls, budget);
    }

    private void serve(HttpHandler handler) throws IOException {
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverTls));
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                handler.handle(exchange);
            }
        });
        server.start();
    }

    private static void reply(HttpExchange exchange, int status, byte[] body, boolean chunked) throws IOException {
        exchange.sendResponseHeaders(status, chunked ? 0 : body.length);
        exchange.getResponseBody().write(body);
    }

    @BeforeAll
    static void ephemeralTls(@TempDir Path temp) throws Exception {
        Path file = temp.resolve("fixture.p12");
        String password = "local-fixture";
        Process generator = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "fixture", "-keyalg", "EC", "-dname", "CN=" + HOST, "-ext", "SAN=dns:" + HOST,
                "-validity", "1", "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass", password, "-noprompt")
                .redirectErrorStream(true).start();
        try {
            assertThat(generator.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(generator.exitValue()).isZero();
        } finally {
            generator.destroyForcibly();
        }
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(file)) {
            keys.load(input, password.toCharArray());
        }
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, password.toCharArray());
        serverTls = SSLContext.getInstance("TLS");
        serverTls.init(managers.getKeyManagers(), null, null);
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("fixture", keys.getCertificate("fixture"));
        var trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(trust);
        clientTls = SSLContext.getInstance("TLS");
        clientTls.init(null, trustManagers.getTrustManagers(), null);
    }
}
