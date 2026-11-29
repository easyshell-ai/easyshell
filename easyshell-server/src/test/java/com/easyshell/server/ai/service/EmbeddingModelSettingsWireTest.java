package com.easyshell.server.ai.service;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Wire contract for the Spring AI 2 SDK embedding builder, not real inference. */
class EmbeddingModelSettingsWireTest {

    @Test
    void openAiEmbeddingUsesConfiguredBaseUrlAndKeepsV1Path() throws Exception {
        var requests = new LinkedBlockingQueue<JsonNode>();
        var paths = new LinkedBlockingQueue<String>();
        var json = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/embeddings", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            requests.add(json.readTree(exchange.getRequestBody()));
            byte[] response = """
                    {"object":"list","data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]}],"model":"fixture-embedding","usage":{"prompt_tokens":1,"total_tokens":1}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var values = new ConcurrentHashMap<String, String>();
            values.put("ai.enabled", "true");
            values.put("ai.openai.api-key", "synthetic-ciphertext");
            values.put("ai.openai.base-url", "http://127.0.0.1:" + server.getAddress().getPort());
            var factory = factory(values);
            float[] embedding = factory.getEmbeddingModel("openai", "fixture-embedding").embed("hello");
            assertArrayEquals(new float[]{0.1f, 0.2f}, embedding);
            assertEquals("/v1/embeddings", paths.poll(3, TimeUnit.SECONDS));
            var wire = requests.poll(3, TimeUnit.SECONDS);
            assertNotNull(wire);
            assertEquals("fixture-embedding", wire.path("model").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void baseUrlNormalizationPreservesExistingV1AndAddsOneForOpenAiRoots() {
        assertEquals("https://api.openai.com/v1",
                ChatModelFactory.openAiCompatibleBaseUrl("https://api.openai.com"));
        assertEquals("https://legacy.example/v1",
                ChatModelFactory.openAiCompatibleBaseUrl("https://legacy.example/v1/"));
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai/v1",
                ChatModelFactory.openAiCompatibleBaseUrl("https://generativelanguage.googleapis.com/v1beta/openai/"));
    }

    private static EmbeddingModelFactory factory(Map<String, String> values) {
        values.putIfAbsent(ModelOutboundPolicy.ALLOWLIST_KEY, "127.0.0.1/32");
        var repository = mock(SystemConfigRepository.class);
        when(repository.findByConfigKey(anyString())).thenAnswer(invocation -> {
            String value = values.get(invocation.getArgument(0));
            if (value == null) return Optional.empty();
            var row = new SystemConfig();
            row.setConfigValue(value);
            return Optional.of(row);
        });
        var crypto = mock(CryptoUtils.class);
        when(crypto.decrypt("synthetic-ciphertext")).thenReturn("synthetic-key-not-a-real-credential");
        var policy = new ModelOutboundPolicy(
                () -> values.getOrDefault(ModelOutboundPolicy.ALLOWLIST_KEY, ""),
                EmbeddingModelSettingsWireTest::resolveForTest,
                new OutboundAddressPolicy());
        return new EmbeddingModelFactory(repository, crypto, mock(AgenticConfigService.class),
                mock(ProviderConnectionService.class), policy);
    }

    /** Keeps construction offline: public names resolve to a synthetic public address. */
    private static InetAddress[] resolveForTest(String host) throws UnknownHostException {
        if ("127.0.0.1".equals(host) || "::1".equals(host) || "localhost".equals(host)) {
            return InetAddress.getAllByName(host);
        }
        return new InetAddress[]{InetAddress.getByName("93.184.216.34")};
    }
}
