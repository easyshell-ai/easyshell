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
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ChatModelToolOptionsTest {

    @Test
    void providerDefaultsAreMergedIntoPerCallToolOptions() {
        var values = new ConcurrentHashMap<String, String>();
        values.put("ai.enabled", "true");
        values.put("ai.openai.api-key", "synthetic-ciphertext");
        values.put("ai.openai.model", "fixture-model");
        values.put("ai.openai.temperature", "0.25");
        var factory = factory(values);
        var model = factory.getChatModel("openai");
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder()
                .name("fixture").description("fixture").inputSchema("{\"type\":\"object\"}").build());

        var options = ChatModelFactory.toolChatOptions(model, List.of(callback));

        // Spring AI 2 provider models cast prompt options to their concrete options type.
        assertThat(options).isInstanceOf(OpenAiChatOptions.class);
        var openAi = (OpenAiChatOptions) options;
        assertThat(openAi.getModel()).isEqualTo("fixture-model");
        assertThat(openAi.getTemperature()).isEqualTo(0.25);
        assertThat(((ToolCallingChatOptions) options).getToolCallbacks()).containsExactly(callback);
    }

    @Test
    void realOpenAiModelAcceptsProviderToolOptionsWithoutLosingDefaults() throws Exception {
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
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var values = new ConcurrentHashMap<String, String>();
            values.put("ai.enabled", "true");
            values.put("ai.openai.api-key", "synthetic-ciphertext");
            values.put("ai.openai.base-url", "http://127.0.0.1:" + server.getAddress().getPort());
            values.put("ai.openai.model", "fixture-model");
            var model = factory(values).getChatModel("openai");
            ToolCallback callback = mock(ToolCallback.class);
            when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder()
                    .name("fixture").description("fixture").inputSchema("{\"type\":\"object\"}").build());

            var response = model.call(new Prompt("hello",
                    ChatModelFactory.toolChatOptions(model, List.of(callback))));

            assertThat(response.getResult().getOutput().getText()).isEqualTo("fixture");
            var wire = requests.poll(3, TimeUnit.SECONDS);
            assertThat(wire).isNotNull();
            assertThat(wire.path("model").asText()).isEqualTo("fixture-model");
            assertThat(wire.path("tools")).hasSize(1);
            assertThat(wire.at("/tools/0/function/name").asText()).isEqualTo("fixture");
        } finally {
            server.stop(0);
        }
    }

    private static ChatModelFactory factory(Map<String, String> values) {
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
        var copilot = mock(CopilotAuthService.class);
        var policy = new ModelOutboundPolicy(
                () -> values.getOrDefault(ModelOutboundPolicy.ALLOWLIST_KEY, ""),
                ChatModelToolOptionsTest::resolveForTest,
                new OutboundAddressPolicy());
        return new ChatModelFactory(repository, crypto, mock(AgenticConfigService.class), copilot, null, policy);
    }

    private static InetAddress[] resolveForTest(String host) throws UnknownHostException {
        if ("127.0.0.1".equals(host) || "::1".equals(host) || "localhost".equals(host)) {
            return InetAddress.getAllByName(host);
        }
        return new InetAddress[]{InetAddress.getByName("93.184.216.34")};
    }
}
