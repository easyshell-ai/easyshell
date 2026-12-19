package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.service.ChatModelFactory;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ToolCallFinishWireTest {
    @ParameterizedTest
    @CsvSource({"tool_calls,true", "length,false", "eof,false"})
    void openAiRequiresAChoiceFinishEvenWhenArgumentsAreComplete(String reason, boolean accepted) throws Exception {
        String body = """
                data: {"id":"reply","model":"fixture","object":"chat.completion.chunk","created":1,\
                "choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call",\
                "type":"function","function":{"name":"read","arguments":"{}"}}]},"finish_reason":null}]}

                """;
        if (!"eof".equals(reason)) body += """
                data: {"id":"reply","model":"fixture","object":"chat.completion.chunk","created":1,\
                "choices":[{"index":0,"delta":{},"finish_reason":"%s"}]}

                data: [DONE]

                """.formatted(reason);
        var server = serve("/v1/chat/completions", "text/event-stream", body);
        try {
            var model = OpenAiChatModel.builder().options(OpenAiChatOptions.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .apiKey("synthetic-key").proxy(Proxy.NO_PROXY).model("fixture")
                    .maxRetries(0).timeout(Duration.ofSeconds(5)).build()).build();
            check(model, accepted);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"tool_use,true", "max_tokens,false", "missing,false"})
    void anthropicRequiresTheMessageDeltaStopReason(String reason, boolean accepted) throws Exception {
        var server = serve("/v1/messages", "text/event-stream", """
                event: message_start
                data: {"type":"message_start","message":{"id":"msg_fixture","type":"message","role":"assistant",\
                "model":"claude-sonnet-4-20250514","content":[],"stop_reason":null,"stop_sequence":null,\
                "usage":{"input_tokens":1,"output_tokens":0}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"call","name":"read","input":{}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{}"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":%s,"stop_sequence":null},"usage":{"output_tokens":1}}

                event: message_stop
                data: {"type":"message_stop"}

                """.formatted("missing".equals(reason) ? "null" : "\"" + reason + "\""));
        try {
            var model = AnthropicChatModel.builder().options(AnthropicChatOptions.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .apiKey("synthetic-key").proxy(Proxy.NO_PROXY).model("claude-sonnet-4-20250514")
                    .maxTokens(100).maxRetries(0).timeout(Duration.ofSeconds(5)).build()).build();
            check(model, accepted);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,stop,true", "false,stop,false", "true,length,false", "true,'',false"})
    void ollamaRequiresBothDoneAndASuccessfulReason(boolean done, String reason, boolean accepted) throws Exception {
        var server = serve("/api/chat", "application/x-ndjson", """
                {"model":"fixture","created_at":"2026-01-01T00:00:00Z","message":{"role":"assistant","content":"",\
                "tool_calls":[{"id":"call","function":{"name":"read","arguments":{}}}]},\
                "done":%s,"done_reason":"%s","prompt_eval_count":1,"eval_count":1}
                """.formatted(done, reason));
        try {
            var api = OllamaApi.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
            var model = OllamaChatModel.builder().ollamaApi(api)
                    .options(OllamaChatOptions.builder().model("fixture").build()).build();
            check(model, accepted);
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer serve(String path, String type, String body) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", type);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        return server;
    }

    private static void check(ChatModel model, boolean accepted) {
        var options = ChatModelFactory.toolChatOptions(model, List.of());
        var accumulator = new ToolCallAccumulator();
        model.stream(new Prompt("test", options)).doOnNext(chunk -> {
            accumulator.observe(chunk, options);
            var output = OrchestratorEngine.actionableOutput(chunk);
            if (output != null) accumulator.accumulate(output.getToolCalls());
        }).blockLast(Duration.ofSeconds(8));
        assertThat(accumulator.names()).containsExactly("read");
        assertThat(accumulator.finish().invalid()).isEqualTo(!accepted);
    }
}
