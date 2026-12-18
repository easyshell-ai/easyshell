package com.easyshell.server.ai.service;

import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("Provider model discovery URLs")
class ProviderModelDiscoveryServiceTest {

    @Test
    void rootOpenAiBaseGetsVersionedModelsPath() {
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://api.openai.com", null))
                .isEqualTo("https://api.openai.com/v1/models");
    }

    @Test
    void existingVersionPathIsNotDuplicated() {
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://gateway.example.com/v1", null))
                .isEqualTo("https://gateway.example.com/v1/models");
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://gateway.example.com/v1/", null))
                .isEqualTo("https://gateway.example.com/v1/models");
    }

    @Test
    void geminiCompatibleBaseUsesItsOwnVersionPath() {
        assertThat(ProviderModelDiscoveryService.modelsUrl(
                "https://generativelanguage.googleapis.com/v1beta/openai/", null))
                .isEqualTo("https://generativelanguage.googleapis.com/v1beta/openai/models");
    }

    @Test
    void explicitModelsPathIsKept() {
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://example.test/custom/models", null))
                .isEqualTo("https://example.test/custom/models");
    }

    @Test
    void plainGatewayPathStillGetsV1Models() {
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://example.test/openai", null))
                .isEqualTo("https://example.test/openai/v1/models");
    }

    @Test
    void missingBaseWithoutDefaultFailsClosed() {
        assertThatThrownBy(() -> ProviderModelDiscoveryService.modelsUrl(" ", null))
                .hasMessageContaining("base-url");
    }

    @Test
    void explicitConnectionDiscoverySendsItsOwnKeyAndParsesModels() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String body = "{\"data\":[{\"id\":\"model-a\",\"name\":\"Model A\"},{\"id\":\"model-a\"},{\"id\":\"model-b\"}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders("Bearer expected-key".equals(auth) ? 200 : 401, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var service = new ProviderModelDiscoveryService(null, null, new ObjectMapper(), null,
                    policy("127.0.0.1/32"));
            var models = service.discover(new ProviderModelDiscoveryService.ConnectionSpec(
                    "OPENAI_CHAT_COMPATIBLE", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "expected-key"));
            assertThat(models).extracting(ProviderModelDiscoveryService.DiscoveredModel::id)
                    .containsExactly("model-a", "model-b");
            assertThat(models.get(0).name()).isEqualTo("Model A");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anthropicReportsOnlyDeclaredLimitsAndNeverInfersClientTools() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] bytes = """
                    {"data":[{"id":"a","max_input_tokens":100000,"max_tokens":4096,
                      "capabilities":{"image_input":{"supported":false},"pdf_input":{"supported":true},
                                      "server_tools":{"supported":false}}},
                      {"id":"b","max_input_tokens":-1,"max_tokens":2147483648,
                      "capabilities":{"image_input":{"supported":"false"},"async_tools":{"supported":true}}}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var service = new ProviderModelDiscoveryService(null, null, new ObjectMapper(), null, policy("127.0.0.1/32"));
            var models = service.discover(new ProviderModelDiscoveryService.ConnectionSpec(
                    "ANTHROPIC_MESSAGES", "http://127.0.0.1:" + server.getAddress().getPort(), "fixture"));
            assertThat(models).extracting(ProviderModelDiscoveryService.DiscoveredModel::capabilities)
                    .containsExactly(new ModelCapabilities(null, 100000, 4096, false, true, null), ModelCapabilities.UNKNOWN);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void privateDiscoveryIsDeniedBeforeConnectingByDefault() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            requests.incrementAndGet();
            byte[] bytes = "{\"data\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var service = new ProviderModelDiscoveryService(null, null, new ObjectMapper(), null, policy(""));
            assertThatThrownBy(() -> service.discover(new ProviderModelDiscoveryService.ConnectionSpec(
                    "OPENAI_CHAT_COMPATIBLE", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "key")))
                    .hasMessageContaining(ModelOutboundPolicy.ALLOWLIST_KEY);
            assertEquals(0, requests.get());
        } finally {
            server.stop(0);
        }
    }

    private static ModelOutboundPolicy policy(String allowlist) {
        return new ModelOutboundPolicy(() -> allowlist, InetAddress::getAllByName,
                new OutboundAddressPolicy());
    }
}
