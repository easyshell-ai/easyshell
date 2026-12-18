package com.easyshell.server.ai.service;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.prompt.Prompt;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Adapter contract tests against synthetic loopback HTTP, not evidence of real inference. */
class ChatModelSettingsWireTest {
    @Test void transientProviderErrorDoesNotReplayAdmittedStream() throws Exception {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        try {
            var values = new ConcurrentHashMap<String, String>();
            values.put("ai.enabled", "true");
            values.put("ai.openai.api-key", "synthetic-ciphertext");
            values.put("ai.openai.base-url", "http://127.0.0.1:" + server.getAddress().getPort());
            var model = factory(values).getChatModel("openai");
            assertThrows(RuntimeException.class, () -> model.stream(new Prompt("synthetic")).blockLast(java.time.Duration.ofSeconds(15)));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test void retainedAdmissionCoversAnthropicGeminiAndBothCopilotBranchesWithoutNetwork() {
        for (String provider : java.util.List.of("anthropic", "gemini", "github-copilot")) {
            for (String copilotModel : java.util.List.of("gpt-4o", "gpt-5.4")) {
                var values = new ConcurrentHashMap<String, String>();
                values.put("ai.enabled", "true");
                values.put("ai." + provider + ".api-key", "synthetic-ciphertext");
                values.put("ai.github-copilot.model", copilotModel);
                var factory = factory(values);
                var retained = factory.getChatModel(provider);
                var delayed = retained.stream(new Prompt("blocked synthetic"));
                values.put("ai.enabled", "false");
                assertThrows(BusinessException.class, () -> retained.call(new Prompt("blocked synthetic")));
                assertThrows(BusinessException.class, delayed::blockLast);
            }
        }
    }

    @Test void loopbackModelEndpointRequiresExplicitAllowlist() {
        var values = new ConcurrentHashMap<String, String>();
        values.put("ai.enabled", "true");
        values.put("ai.ollama.base-url", "http://127.0.0.1:11434");
        values.put("ai.ollama.model", "fixture-model");
        values.put("ai.model-outbound.allowlist", "");

        var factory = factory(values);
        var error = assertThrows(BusinessException.class, () -> factory.getChatModel("ollama"));
        assertTrue(error.getMessage().contains(ModelOutboundPolicy.ALLOWLIST_KEY));
    }

    @Test void allowlistedLoopbackModelEndpointIsConstructed() {
        var values = new ConcurrentHashMap<String, String>();
        values.put("ai.enabled", "true");
        values.put("ai.ollama.base-url", "http://127.0.0.1:11434");
        values.put("ai.ollama.model", "fixture-model");
        values.put("ai.model-outbound.allowlist", "127.0.0.1/32");

        var factory = factory(values);
        assertNotNull(factory.getChatModel("ollama"));
    }

    @Test void publicProviderDefaultsDoNotNeedAnAllowlist() {
        for (String provider : java.util.List.of("openai", "anthropic", "gemini")) {
            var values = new ConcurrentHashMap<String, String>();
            values.put("ai.enabled", "true");
            values.put("ai." + provider + ".api-key", "synthetic-ciphertext");
            values.put("ai.model-outbound.allowlist", "");

            var factory = factory(values);
            assertNotNull(factory.getChatModel(provider), provider + " public default must remain usable");
        }
    }

    @Test void realOpenAiCompatibleAdapterSerializesAllProviderDefaults() throws Exception {
        var requests = new LinkedBlockingQueue<JsonNode>();
        var json = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.add(json.readTree(exchange.getRequestBody()));
            byte[] response = """
                    {"id":"fixture","object":"chat.completion","created":1,"model":"fixture-model","choices":[{"index":0,"message":{"role":"assistant","content":"fixture"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response); exchange.close();
        });
        server.start();
        try {
            var values = new ConcurrentHashMap<String, String>();
            values.put("ai.enabled", "true");
            values.put("ai.openai.api-key", "synthetic-ciphertext");
            values.put("ai.openai.base-url", "http://127.0.0.1:" + server.getAddress().getPort());
            values.put("ai.openai.model", "fixture-model");
            values.put("ai.openai.temperature", "0.3");
            values.put("ai.openai.top-p", "0.75");
            values.put("ai.openai.max-tokens", "128");
            var factory = factory(values);
            factory.getChatModel("openai").call(new Prompt("synthetic"));
            var wire = requests.poll(3, TimeUnit.SECONDS);
            assertNotNull(wire);
            assertEquals(0.3, wire.path("temperature").asDouble());
            assertEquals(0.75, wire.path("top_p").asDouble());
            assertEquals(128, wire.path("max_tokens").asInt());
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @CsvSource({
            "gpt-4o,   max_tokens,            123, 4096, 2048, 123",
            "o3-mini,  max_completion_tokens, 456, 4096, 2048, 456",
            "gpt-5.4,  max_output_tokens,     789,  128, 2048, 789",
            "gpt-4o,   max_tokens,,               4096, 2048, 2048",
            "o3-mini,  max_completion_tokens,,,         2048, 2048",
            "gpt-5.4,  max_output_tokens,,        4096, 2048, 2048",
            "gpt-5.4,  max_output_tokens,,,             2048, 2048",
            "gpt-4o,   max_tokens,,                256, 2048, 256"
    })
    void copilotConnectionSendsEffectiveOutputLimitOnTheSelectedTransport(String modelId, String field,
            Integer configured, String inherited, int limit, int expected) throws Exception {
        var requests = new LinkedBlockingQueue<JsonNode>();
        var json = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        boolean responses = "max_output_tokens".equals(field);
        server.createContext(responses ? "/responses" : "/chat/completions", exchange -> {
            requests.add(json.readTree(exchange.getRequestBody()));
            String body = responses ? "data: {\"type\":\"response.completed\"}\n\n" : """
                    {"id":"fixture","object":"chat.completion","created":1,"model":"fixture-model",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"fixture"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", responses ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        try {
            var values = new ConcurrentHashMap<String, String>();
            if (inherited != null) values.put("ai.github-copilot.max-tokens", inherited);
            var connections = mock(ProviderConnectionService.class);
            var capabilities = new ModelCapabilities(7, 64000, limit, true, true, true);
            when(connections.resolveRuntime("conn_copilot", modelId)).thenReturn(new ProviderConnectionService.Runtime(
                    "conn_copilot", "Copilot", "GITHUB_COPILOT", "COPILOT_OAUTH", "", "", 1, modelId,
                    null, null, configured, capabilities));
            var factory = factory(values, connections, "http://127.0.0.1:" + server.getAddress().getPort());
            var resolved = factory.resolveModel("conn_copilot", modelId);
            assertEquals(responses ? new ModelCapabilities(7, 64000, limit, false, false, true) : capabilities,
                    resolved.capabilities());
            var model = resolved.chatModel();
            model.call(new Prompt("synthetic", ChatModelFactory.toolChatOptions(model, List.of())));
            var wire = requests.poll(3, TimeUnit.SECONDS);
            assertNotNull(wire);
            assertEquals(modelId, wire.path("model").asText());
            assertEquals(expected, wire.path(field).asInt());
            for (String other : List.of("max_tokens", "max_completion_tokens", "max_output_tokens")) {
                if (!field.equals(other)) assertFalse(wire.has(other), other);
            }
        } finally { server.stop(0); }
    }

    @Test void realOllamaAdapterSerializesProviderDefaultsAndNodeOverrideAndRetainedAdmission() throws Exception {
        var requests = new LinkedBlockingQueue<JsonNode>();
        var json = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat", exchange -> {
            requests.add(json.readTree(exchange.getRequestBody()));
            byte[] response = """
                    {"model":"fixture-model","created_at":"2026-01-01T00:00:00Z","message":{"role":"assistant","content":"fixture"},"done":true,"prompt_eval_count":1,"eval_count":1}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response); exchange.close();
        });
        server.start();
        try {
            Map<String, String> values = new ConcurrentHashMap<>();
            values.put("ai.enabled", "true");
            values.put("ai.ollama.base-url", "http://127.0.0.1:" + server.getAddress().getPort());
            values.put("ai.ollama.model", "fixture-model");
            values.put("ai.ollama.temperature", "0.25");
            values.put("ai.ollama.top-p", "0.8");
            values.put("ai.ollama.max-tokens", "64");
            var factory = factory(values);
            var model = factory.getChatModel("ollama");
            model.call(new Prompt("synthetic"));
            JsonNode wire = requests.poll(3, TimeUnit.SECONDS);
            assertNotNull(wire);
            assertEquals("fixture-model", wire.path("model").asText());
            assertEquals(0.25, wire.at("/options/temperature").asDouble());
            assertEquals(0.8, wire.at("/options/top_p").asDouble());
            assertEquals(64, wire.at("/options/num_predict").asInt());
            var override = factory.getChatModel("ollama", null, 0.9);
            override.call(new Prompt("synthetic override"));
            wire = requests.poll(3, TimeUnit.SECONDS);
            assertNotNull(wire);
            assertEquals(0.9, wire.at("/options/temperature").asDouble());
            assertEquals(0.8, wire.at("/options/top_p").asDouble());
            assertEquals(64, wire.at("/options/num_predict").asInt());
            assertSame(model, factory.getChatModel("ollama"));
            assertNotSame(model, override);
            values.put("ai.enabled", "false");
            assertThrows(BusinessException.class, () -> model.call(new Prompt("blocked")));
            assertNull(requests.poll(100, TimeUnit.MILLISECONDS));
        } finally { server.stop(0); }
    }

    @Test void providerOptionsFallbackAndCopilotReasoningUseActualSdkOptions() {
        var values = new ConcurrentHashMap<String, String>();
        var factory = factory(values);
        assertEquals(0.7, factory.resolveOptions("openai", null).temperature());
        assertNull(factory.resolveOptions("openai", null).topP());
        assertNull(factory.resolveOptions("openai", null).maxTokens());
        values.put("ai.openai.temperature", "0.2");
        values.put("ai.openai.top-p", "0.6");
        values.put("ai.openai.max-tokens", "256");
        assertEquals(0.2, factory.resolveOptions("openai", null).temperature());
        assertEquals(0.4, factory.resolveOptions("openai", 0.4).temperature());
        var reasoning = ChatModelFactory.copilotOptions("o3-mini", factory.resolveOptions("openai", null));
        assertNull(reasoning.getTemperature());
        assertNull(reasoning.getTopP());
        assertNull(reasoning.getMaxTokens());
        assertEquals(256, reasoning.getMaxCompletionTokens());
    }

    static ChatModelFactory factory(Map<String, String> values) {
        return factory(values, null, "http://127.0.0.1:1");
    }

    private static ChatModelFactory factory(Map<String, String> values, ProviderConnectionService connections,
                                             String copilotBaseUrl) {
        values.putIfAbsent(ModelOutboundPolicy.ALLOWLIST_KEY, "127.0.0.1/32");
        var repository = mock(SystemConfigRepository.class);
        when(repository.findByConfigKey(anyString())).thenAnswer(invocation -> {
            String value = values.get(invocation.getArgument(0));
            if (value == null) return Optional.empty();
            var row = new SystemConfig(); row.setConfigValue(value); return Optional.of(row);
        });
        var crypto = mock(CryptoUtils.class);
        when(crypto.decrypt("synthetic-ciphertext")).thenReturn("synthetic-key-not-a-real-credential");
        var copilot = mock(CopilotAuthService.class);
        when(copilot.getCopilotBearerToken()).thenReturn("synthetic-copilot-token");
        when(copilot.getCopilotApiBaseUrl()).thenReturn(copilotBaseUrl);
        var policy = new ModelOutboundPolicy(
                () -> values.getOrDefault(ModelOutboundPolicy.ALLOWLIST_KEY, ""),
                ChatModelSettingsWireTest::resolveForTest,
                new OutboundAddressPolicy());
        return new ChatModelFactory(repository, crypto, mock(AgenticConfigService.class), copilot, connections, policy);
    }

    /** Keeps construction tests offline: public names resolve to a synthetic public address. */
    private static InetAddress[] resolveForTest(String host) throws UnknownHostException {
        if ("127.0.0.1".equals(host) || "::1".equals(host) || "localhost".equals(host)) {
            return InetAddress.getAllByName(host);
        }
        return new InetAddress[] {InetAddress.getByName("93.184.216.34")};
    }
}
