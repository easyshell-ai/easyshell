package com.easyshell.server.workflow.code;

import com.easyshell.server.workflow.properties.WorkflowCodeWorkerProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Real HTTP transport tests: no injected transport, no code runtime or application server. */
class WorkflowCodeLiteHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "test-only-sandbox-key";
    @TempDir Path temporary;
    private HttpServer server;
    private ExecutorService httpThreads;
    private WorkflowCodeWorkerProperties properties;
    private final List<String> methods = new CopyOnWriteArrayList<>();
    private final List<String> keys = new CopyOnWriteArrayList<>();
    private final AtomicInteger posts = new AtomicInteger();
    private final AtomicReference<Handler> postHandler = new AtomicReference<>();
    private final AtomicReference<com.fasterxml.jackson.databind.JsonNode> lastRequest = new AtomicReference<>();
    private final AtomicReference<String> health = new AtomicReference<>("{\"status\":\"ready\",\"policyVerified\":true}");
    private final AtomicBoolean confirmCancel = new AtomicBoolean(true);
    private final CountDownLatch deleted = new CountDownLatch(1);

    @BeforeEach void start() throws Exception {
        Path key = temporary.resolve("code-sandbox-key");
        Files.writeString(key, KEY + "\n");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpThreads = Executors.newCachedThreadPool();
        server.setExecutor(httpThreads);
        server.createContext("/internal/v1/code-health", exchange -> {
            record(exchange);
            send(exchange, 200, health.get());
        });
        server.createContext("/internal/v1/code-executions", exchange -> {
            record(exchange);
            try {
                if (exchange.getRequestMethod().equals("POST")) {
                    posts.incrementAndGet();
                    var request = JSON.readTree(exchange.getRequestBody());
                    lastRequest.set(request);
                    postHandler.get().handle(exchange, request.path("requestId").asText());
                } else if (exchange.getRequestMethod().equals("DELETE")) {
                    String id = exchange.getRequestURI().getPath().substring("/internal/v1/code-executions/".length());
                    send(exchange, 200, confirmCancel.get()
                            ? "{\"requestId\":\"" + id + "\",\"status\":\"cancelled\"}"
                            : success(id, "null"));
                    deleted.countDown();
                }
            } catch (Exception error) {
                exchange.close();
            }
        });
        postHandler.set((exchange, id) -> send(exchange, 200, success(id, "{\"value\":42}")));
        server.start();
        properties = new WorkflowCodeWorkerProperties();
        properties.setEnabled(true);
        properties.setBackend("lite");
        properties.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKeyFile(key.toString());
    }

    @AfterEach void stop() {
        deleted.countDown();
        server.stop(0);
        httpThreads.shutdownNow();
    }

    @Test void authenticatesHealthAndExecutionAndPreservesUuidOutput() {
        try (var client = client()) {
            var result = execute(client);
            assertTrue(result.succeeded());
            assertNotNull(result.requestId());
            assertEquals(UUID.fromString(result.requestId().toString()), result.requestId());
            assertEquals(Map.of("value", 42), result.output());
            assertEquals(List.of("GET /internal/v1/code-health", "POST /internal/v1/code-executions"), methods);
            assertEquals(List.of(KEY, KEY), keys);
        }
    }

    @Test void healthIsCheckedForEveryExecutionAndNeverRetried() {
        try (var client = client()) {
            assertTrue(execute(client).succeeded());
            health.set("{\"status\":\"ready\",\"policyVerified\":false}");
            assertEquals("CODE_RUNTIME_UNAVAILABLE", execute(client).errorCode());
            assertEquals(1, posts.get());
            assertEquals(3, keys.size());
        }
    }

    @Test void pythonUsesTheSameFixedMainInputProtocolWithoutSourceRewriting() {
        String source = "def main(input):\n    return input['value']\n";
        try (var client = client()) {
            assertTrue(client.execute("python", source, Map.of("value", 42), 1000).succeeded());
            var request = lastRequest.get();
            assertEquals(5, request.size());
            assertEquals("python", request.path("language").textValue());
            assertEquals(source, request.path("source").textValue());
            assertEquals(Map.of("value", 42), JSON.convertValue(request.path("input"), Map.class));
            assertEquals(1000, request.path("timeoutMs").intValue());
        }
    }

    @Test void rejectsPublicHttpDestinationBeforeSendingTheKey() {
        properties.setEndpoint("http://192.0.2.1:8194");
        try (var client = client()) {
            assertEquals("CODE_RUNTIME_UNAVAILABLE", execute(client).errorCode());
            assertTrue(methods.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "worker.internal", "easyshell-code-sandbox.example.com",
            "easyshell-code-sandbox.", "127.0.0.1.nip.io", "192.0.2.1", "[2001:db8::1]"})
    void rejectsArbitraryDnsAndPublicLiteralsWithoutDowngrade(String host) {
        properties.setEndpoint("http://" + host + ":8194");
        try (var client = client()) {
            assertFalse(client.isAvailable());
            assertEquals("CODE_RUNTIME_UNAVAILABLE", execute(client).errorCode());
            assertTrue(methods.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"easyshell-code-sandbox", "127.0.0.1", "10.0.0.2", "172.20.0.2",
            "192.168.1.2", "[::1]", "[fd00::2]"})
    void acceptsOnlyDeploymentServiceNameOrPrivateLiterals(String host) {
        properties.setEndpoint("http://" + host + ":8194");
        try (var client = client()) {
            assertTrue(client.isAvailable()); // Configuration only, no network or secret file read.
            assertTrue(methods.isEmpty());
        }
    }

    @Test void missingOrMalformedFileNeverSendsAnUnauthenticatedRequest() throws Exception {
        Files.writeString(Path.of(properties.getApiKeyFile()), KEY + "\nInjected: value");
        try (var client = client()) {
            assertEquals("CODE_RUNTIME_UNAVAILABLE", execute(client).errorCode());
            assertTrue(methods.isEmpty());
            Files.delete(Path.of(properties.getApiKeyFile()));
            assertEquals("CODE_RUNTIME_UNAVAILABLE", execute(client).errorCode());
            assertTrue(methods.isEmpty());
        }
    }

    @Test void reReadsFileForEachAuthenticatedExchange() throws Exception {
        try (var client = client()) {
            assertTrue(execute(client).succeeded());
            Files.writeString(Path.of(properties.getApiKeyFile()), "rotated-test-key");
            assertTrue(execute(client).succeeded());
            assertEquals(List.of(KEY, KEY, "rotated-test-key", "rotated-test-key"), keys);
        }
    }

    @Test void mismatchedIdentityIsUncertainAndPostIsNeverReplayed() {
        postHandler.set((exchange, id) -> send(exchange, 200, success(UUID.randomUUID().toString(), "null")));
        try (var client = client()) {
            var result = execute(client);
            assertEquals("CODE_EXECUTION_UNCERTAIN", result.errorCode());
            assertNull(result.output());
            assertEquals(1, posts.get());
        }
    }

    @Test void lostPostResponseIsUncertainAndNeverReplayed() {
        postHandler.set((exchange, id) -> exchange.close());
        try (var client = client()) {
            assertEquals("CODE_EXECUTION_UNCERTAIN", execute(client).errorCode());
            assertEquals(1, posts.get());
        }
    }

    @Test void rejectsOversizedResponseAndDepthWithoutReplay() {
        postHandler.set((exchange, id) -> send(exchange, 200, success(id, "\"" + "x".repeat(65_536) + "\"")));
        try (var client = client()) {
            assertEquals("CODE_EXECUTION_UNCERTAIN", execute(client).errorCode());
            postHandler.set((exchange, id) -> send(exchange, 200, success(id, "[".repeat(65) + "0" + "]".repeat(65))));
            assertEquals("CODE_EXECUTION_UNCERTAIN", execute(client).errorCode());
            assertEquals(2, posts.get());
        }
    }

    @Test void rejectsSourceAndFullRequestBeforeHealthOrPost() {
        try (var client = client()) {
            assertEquals("CODE_SOURCE_TOO_LARGE", client.execute("javascript", "x".repeat(32_769), Map.of(), 1000).errorCode());
            assertEquals("CODE_REQUEST_TOO_LARGE", client.execute("javascript", "function main(input){return input;}",
                    Map.of("value", "x".repeat(61_440)), 1000).errorCode());
            assertTrue(methods.isEmpty());
        }
    }

    @Test void redirectNeverForwardsTokenOrPostsElsewhere() {
        AtomicInteger redirects = new AtomicInteger();
        server.createContext("/redirect-target", exchange -> {
            redirects.incrementAndGet();
            send(exchange, 200, "{}");
        });
        postHandler.set((exchange, id) -> {
            exchange.getResponseHeaders().set("Location", "/redirect-target");
            send(exchange, 307, "{}");
        });
        try (var client = client()) {
            assertEquals("CODE_EXECUTION_UNCERTAIN", execute(client).errorCode());
            assertEquals(0, redirects.get());
            assertEquals(1, posts.get());
        }
    }

    @Test void cancellationUsesAuthenticatedDeleteAndRequiresTerminalReceipt() throws Exception {
        assertCancellation("CODE_CANCELLED_CONFIRMED");
    }

    @Test void twoRequestsActuallyRunConcurrentlyWithDistinctIdentities() throws Exception {
        CountDownLatch bothPosted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        postHandler.set((exchange, id) -> {
            bothPosted.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("Test deadline");
            send(exchange, 200, success(id, "{\"value\":42}"));
        });
        ExecutorService execution = Executors.newFixedThreadPool(2);
        try (var client = client()) {
            var first = execution.submit(() -> execute(client));
            var second = execution.submit(() -> execute(client));
            assertTrue(bothPosted.await(3, TimeUnit.SECONDS));
            release.countDown();
            var firstResult = first.get(3, TimeUnit.SECONDS);
            var secondResult = second.get(3, TimeUnit.SECONDS);
            assertTrue(firstResult.succeeded());
            assertTrue(secondResult.succeeded());
            assertNotEquals(firstResult.requestId(), secondResult.requestId());
        } finally {
            release.countDown();
            execution.shutdownNow();
        }
    }

    @Test void unconfirmedCancellationRemainsUncertain() throws Exception {
        confirmCancel.set(false);
        assertCancellation("CODE_EXECUTION_UNCERTAIN");
    }

    private void assertCancellation(String expected) throws Exception {
        CountDownLatch posted = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        postHandler.set((exchange, id) -> {
            posted.countDown();
            deleted.await(5, TimeUnit.SECONDS);
            exchange.close();
        });
        ExecutorService execution = Executors.newSingleThreadExecutor();
        try (var client = client()) {
            var future = execution.submit(() -> client.execute("javascript", "function main(input){return input;}",
                    Map.of(), 1000, cancelled::get));
            assertTrue(posted.await(3, TimeUnit.SECONDS));
            cancelled.set(true);
            var result = future.get(5, TimeUnit.SECONDS);
            assertEquals(expected, result.errorCode());
            assertEquals(1, posts.get());
            assertTrue(methods.contains("DELETE /internal/v1/code-executions/" + result.requestId()));
            assertEquals(List.of(KEY, KEY, KEY), keys);
        } finally {
            execution.shutdownNow();
        }
    }

    @Test void explicitBackendRejectsMixedCredentialsAndNeverFallsBack() {
        properties.setClientKeyStore("/trusted/unused.p12");
        assertThrows(IllegalArgumentException.class, this::client);
        properties.setClientKeyStore(null);
        properties.setEndpoint("https://127.0.0.1:" + server.getAddress().getPort());
        try (var client = client()) { assertFalse(client.isAvailable()); }
        properties.setBackend("hardened");
        assertThrows(IllegalArgumentException.class, this::client);
        properties.setBackend("unknown");
        assertThrows(IllegalArgumentException.class, this::client);
        assertTrue(methods.isEmpty());
    }

    private WorkflowCodeWorkerClient client() { return new WorkflowCodeWorkerClient(properties, "", ""); }
    private static CodeExecutionBackend.ExecutionResult execute(CodeExecutionBackend client) {
        return client.execute("javascript", "function main(input){return input;}", Map.of(), 1000);
    }
    private void record(HttpExchange exchange) {
        methods.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
        keys.add(exchange.getRequestHeaders().getFirst("X-EasyShell-Code-Key"));
    }
    private static String success(String id, String output) {
        return "{\"requestId\":\"" + id + "\",\"status\":\"succeeded\",\"output\":" + output + "}";
    }
    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }
    @FunctionalInterface private interface Handler { void handle(HttpExchange exchange, String id) throws Exception; }
}
