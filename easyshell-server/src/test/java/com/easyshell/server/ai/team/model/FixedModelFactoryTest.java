package com.easyshell.server.ai.team.model;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

class FixedModelFactoryTest {
    @Test void actualHttpPayloadUsesFixedSnapshotAndNoTools() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> payload = new AtomicReference<>();
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/fixed/chat/completions", exchange -> {
            requests.incrementAndGet();
            payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String response = "data: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"answer\"},\"finish_reason\":null}]}\n\n"
                    + "data: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var config = signed("http://127.0.0.1:" + server.getAddress().getPort());
            var factory = new DefaultFixedModelFactory(reference -> {
                assertThat(reference).isEqualTo(config.credential());
                return "synthetic-test-key";
            });
            var adapter = new DefaultTeamModelAdapter(factory, new SensitiveDataFilter());
            var result = adapter.generate(new TeamModelAdapter.Request(config, "Coordinator", List.of(
                    new TeamModelAdapter.Turn(TeamModelAdapter.Role.USER, "hello")), TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
            assertThat(result.status()).isEqualTo(ModelResult.Status.SUCCESS);
            assertThat(result.text()).isEqualTo("answer");
            var json = new ObjectMapper().readTree(payload.get());
            assertThat(json.path("model").asText()).isEqualTo("gpt-4o");
            assertThat(json.path("temperature").asDouble()).isEqualTo(0.2);
            assertThat(json.path("top_p").asDouble()).isEqualTo(0.8);
            assertThat(json.path("max_tokens").asInt()).isEqualTo(321);
            assertThat(json.has("tools")).isFalse();
            assertThat(json.has("tool_choice")).isFalse();
            assertThat(requests).hasValue(1);
        } finally { server.stop(0); }
    }

    @Test void digestMismatchNeverResolvesCredentialAndRuntimeRejectsLegacy() {
        AtomicInteger resolves = new AtomicInteger();
        var factory = new DefaultFixedModelFactory(reference -> { resolves.incrementAndGet(); return "synthetic"; });
        var invalid = unsigned("http://127.0.0.1:1", "0".repeat(64));
        assertThatThrownBy(() -> factory.create(invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThat(resolves).hasValue(0);
        var adapter = new DefaultTeamModelAdapter(factory, new SensitiveDataFilter());
        var result = adapter.generate(new TeamModelAdapter.Request("openai", "gpt-4o", "Coordinator", List.of(),
                TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
        assertThat(result.status()).isEqualTo(ModelResult.Status.FAILED);
        assertThat(result.requestMayHaveBeenSent()).isFalse();
        assertThat(resolves).hasValue(0);
    }

    @Test void serverFailureHasOnlyOneAttempt() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/fixed/chat/completions", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        try {
            var adapter = new DefaultTeamModelAdapter(new DefaultFixedModelFactory(reference -> "synthetic"), new SensitiveDataFilter());
            var result = adapter.generate(new TeamModelAdapter.Request(signed("http://127.0.0.1:" + server.getAddress().getPort()),
                    "Coordinator", List.of(), TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
            assertThat(result.status()).isEqualTo(ModelResult.Status.FAILED);
            assertThat(requests).hasValue(1);
        } finally { server.stop(0); }
    }

    private static FixedModelConfiguration signed(String url) {
        return unsigned(url, FixedModelConfigurationDigest.compute(unsigned(url, "0".repeat(64))));
    }

    @Test void headersAndFirstChunkThenStallHitsChunkIdleBeforeOverallDeadline() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var release = new java.util.concurrent.CountDownLatch(1);
        var entered = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/fixed/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(chunk().getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            entered.countDown();
            try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.start();
        try {
            var c = unsigned("http://127.0.0.1:" + server.getAddress().getPort(), "0".repeat(64));
            var shortRead = new FixedModelConfiguration(c.provider(), c.model(), c.baseUrl(), c.chatCompletionsPath(), c.temperature(), c.topP(),
                    c.connectTimeout(), Duration.ofMillis(750), Duration.ofSeconds(4), 1, c.maxOutputTokens(), c.credential(), c.configurationDigest());
            var signed = new FixedModelConfiguration(shortRead.provider(), shortRead.model(), shortRead.baseUrl(), shortRead.chatCompletionsPath(),
                    shortRead.temperature(), shortRead.topP(), shortRead.connectTimeout(), shortRead.readTimeout(), shortRead.overallTimeout(),
                    1, shortRead.maxOutputTokens(), shortRead.credential(), FixedModelConfigurationDigest.compute(shortRead));
            var adapter = new DefaultTeamModelAdapter(new DefaultFixedModelFactory(reference -> "synthetic"), new SensitiveDataFilter());
            long start = System.nanoTime();
            var result = adapter.generate(new TeamModelAdapter.Request(signed, "Coordinator", List.of(), TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
            assertThat(entered.getCount()).isZero();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            assertThat(result.status()).isEqualTo(ModelResult.Status.TIMED_OUT);
            assertThat(result.text()).isEmpty();
            assertThat(result.requestMayHaveBeenSent()).isTrue();
        } finally { release.countDown(); server.stop(0); }
    }

    @Test void midstreamTruncatedConnectionDoesNotCauseApplicationReplay() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/fixed/chat/completions", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            byte[] bytes = chunk().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length + 1000);
            try { exchange.getResponseBody().write(bytes); exchange.getResponseBody().flush(); }
            finally { exchange.close(); }
        });
        server.start();
        try {
            var adapter = new DefaultTeamModelAdapter(new DefaultFixedModelFactory(reference -> "synthetic"), new SensitiveDataFilter());
            var result = adapter.generate(new TeamModelAdapter.Request(signed("http://127.0.0.1:" + server.getAddress().getPort()),
                    "Coordinator", List.of(), TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
            assertThat(result.status()).isNotEqualTo(ModelResult.Status.SUCCESS);
            assertThat(result.text()).isEmpty();
            assertThat(requests).hasValue(1);
        } finally { server.stop(0); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {301, 302, 307, 308})
    void streamAndSyncNeverFollowRedirectOrForwardAuthorization(int status) throws Exception {
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer source = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger targetRequests = new AtomicInteger(), sourceRequests = new AtomicInteger();
        AtomicReference<String> targetAuthorization = new AtomicReference<>();
        target.createContext("/capture", exchange -> {
            targetRequests.incrementAndGet();
            targetAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        source.createContext("/fixed/chat/completions", exchange -> {
            sourceRequests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + target.getAddress().getPort() + "/capture");
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        target.start();
        source.start();
        try {
            var factory = new DefaultFixedModelFactory(reference -> "synthetic-redirect-key");
            var config = signed("http://127.0.0.1:" + source.getAddress().getPort());
            var adapter = new DefaultTeamModelAdapter(factory, new SensitiveDataFilter());
            adapter.generate(new TeamModelAdapter.Request(config, "Coordinator", List.of(), TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
            try {
                factory.create(config).call(new org.springframework.ai.chat.prompt.Prompt("hello"));
            } catch (RuntimeException rejected) {
                // SDK handling of an un-followed 3xx is not part of the redirect guarantee.
            }
            assertThat(sourceRequests).hasValue(2);
            assertThat(targetRequests).hasValue(0);
            assertThat(targetAuthorization.get()).isNull();
        } finally { source.stop(0); target.stop(0); }
    }

    private static String chunk() {
        return "data: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"partial\"},\"finish_reason\":null}]}\n\n";
    }
    private static FixedModelConfiguration unsigned(String url, String digest) {
        return new FixedModelConfiguration("openai", "gpt-4o", url, "/fixed/chat/completions", 0.2, 0.8,
                Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(3), 1, 321,
                new CredentialReference("server-issued-ref", "v1"), digest);
    }
}
