package com.easyshell.server.ai.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.content.Media;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CopilotResponsesChatModelTest {
    private HttpServer server;
    private CopilotResponsesChatModel model;
    private Logger logger;
    private Level previousLevel;
    private ListAppender<ILoggingEvent> logs;
    private final AtomicReference<String> requestBody = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        model = new CopilotResponsesChatModel(
                "http://127.0.0.1:" + server.getAddress().getPort(), "test-token", "test-model");
        logger = (Logger) LoggerFactory.getLogger(CopilotResponsesChatModel.class);
        previousLevel = logger.getLevel();
        logger.setLevel(Level.TRACE);
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        logger.detachAppender(logs);
        logger.setLevel(previousLevel);
        logs.stop();
    }

    @Test
    void legacyCopilotResponsesRejectsImagesAndPdfsAtPreflight() {
        var factory = ChatModelSettingsWireTest.factory(new ConcurrentHashMap<>());
        var capabilities = factory.resolveModel("github-copilot", "gpt-5.4").capabilities();
        for (String mime : List.of("image/png", "application/pdf")) {
            var message = UserMessage.builder().text("attachment").media(List.of(media(mime))).build();
            assertThatThrownBy(() -> capabilities.requireSupportedMedia(List.of(message)))
                    .isInstanceOf(ModelCapabilities.UnsupportedMedia.class);
        }
        assertThat(factory.resolveModel("github-copilot", "gpt-4o").capabilities()).isEqualTo(ModelCapabilities.UNKNOWN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"image/png", "application/pdf", "audio/wav"})
    void directAdapterRejectsMediaBeforeSendingAnyRequest(String mime) {
        respond(200, sse("response.completed", "{}"));
        var attachment = media(mime);
        var user = UserMessage.builder().text("upstream-private-detail").media(List.of(attachment)).build();
        var assistant = AssistantMessage.builder().content("history").media(List.of(attachment)).build();
        var prompt = new Prompt(user, new UserMessage("follow-up"));
        assertSafeFailure(() -> model.call(prompt));
        assertSafeFailure(() -> model.stream(prompt).blockLast());
        assertSafeFailure(() -> model.call(new Prompt(assistant, new UserMessage("follow-up"))));
        assertThat(requestBody.get()).isNull();
        assertSafeLogs();
    }

    private static Media media(String mime) {
        return Media.builder().mimeType(MimeTypeUtils.parseMimeType(mime))
                .data(new ByteArrayResource(new byte[]{1})).build();
    }

    @Test
    void failedResponseIsATypedErrorForSyncAndStreamingCalls() {
        respond(200, "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"upstream-private-detail\"}}}\n\n");

        assertSafeFailure(() -> model.call(new Prompt("hello")));
        var chunks = new ArrayList<>();
        assertSafeFailure(() -> model.stream(new Prompt("hello")).doOnNext(chunks::add).blockLast());
        assertThat(chunks).isEmpty();
        assertSafeLogs();
    }

    @Test
    void partialTextDoesNotTurnSubsequentFailureIntoSyncSuccess() {
        respond(200, "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}\n\n"
                + "data: {\"type\":\"response.failed\",\"error\":{\"message\":\"upstream-private-detail\"}}\n\n");

        assertSafeFailure(() -> model.call(new Prompt("hello")));
        var chunks = new ArrayList<String>();
        assertSafeFailure(() -> model.stream(new Prompt("hello"))
                .doOnNext(chunk -> chunks.add(chunk.getResult().getOutput().getText())).blockLast());
        assertThat(chunks).containsExactly("partial");
        assertSafeLogs();
    }

    @Test
    void httpErrorsDoNotRetainResponseBodies() {
        respond(500, "upstream-private-detail");
        assertSafeFailure(() -> model.call(new Prompt("hello")));
        assertSafeLogs();
    }

    @Test
    void malformedEventsFailWithoutLoggingPayloadOrParserCause() {
        respond(200, "data: {upstream-private-detail\n\n");
        assertSafeFailure(() -> model.stream(new Prompt("hello")).blockLast());
        assertSafeLogs();
    }

    @Test
    void successfulStreamStillAggregatesText() {
        respond(200, "data: {\"type\":\"response.output_text.delta\",\"delta\":\"hello\"}\n\n"
                + "data: {\"type\":\"response.output_text.delta\",\"delta\":\" world\"}\n\n"
                + "data: {\"type\":\"response.completed\"}\n\n");
        assertThat(model.call(new Prompt("hello")).getResult().getOutput().getText()).isEqualTo("hello world");
    }

    @ParameterizedTest
    @CsvSource({"0,0,0", "2147483646,1,2147483647"})
    void completedStreamRetainsExplicitRepresentableUsage(int input, int output, int total) {
        respond(200, sse("response.completed", """
                {"response":{"usage":{"input_tokens":%d,"output_tokens":%d,"total_tokens":%d}}}"""
                .formatted(input, output, total)));

        var terminal = model.stream(new Prompt("hello")).blockLast();
        var usage = terminal.getMetadata().getUsage();
        assertThat(usage.getPromptTokens()).isEqualTo(input);
        assertThat(usage.getCompletionTokens()).isEqualTo(output);
        assertThat(usage.getTotalTokens()).isEqualTo(total);
        assertThat(usage.getNativeUsage()).isEqualTo(Map.of(
                "input_tokens", input, "output_tokens", output, "total_tokens", total));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "null", "[]", "{}", "{\"input_tokens\":7}",
            "{\"input_tokens\":3,\"output_tokens\":1}",
            "{\"input_tokens\":3,\"total_tokens\":3}",
            "{\"output_tokens\":1,\"total_tokens\":1}",
            "{\"input_tokens\":null,\"output_tokens\":1,\"total_tokens\":1}",
            "{\"input_tokens\":\"3\",\"output_tokens\":1,\"total_tokens\":4}",
            "{\"input_tokens\":3,\"output_tokens\":true,\"total_tokens\":4}",
            "{\"input_tokens\":3,\"output_tokens\":1.5,\"total_tokens\":4}",
            "{\"input_tokens\":3,\"output_tokens\":1,\"total_tokens\":4.0}",
            "{\"input_tokens\":3,\"output_tokens\":-1,\"total_tokens\":2}",
            "{\"input_tokens\":4294967296,\"output_tokens\":1,\"total_tokens\":1}",
            "{\"input_tokens\":1,\"output_tokens\":18446744073709551616,\"total_tokens\":1}",
            "{\"input_tokens\":2147483647,\"output_tokens\":1,\"total_tokens\":2147483648}",
            "{\"input_tokens\":2147483647,\"output_tokens\":1,\"total_tokens\":-2147483648}",
            "{\"input_tokens\":3,\"output_tokens\":1,\"total_tokens\":5}"})
    void invalidUsageLeavesCompletedContentAndFinishReasonIntact(String usage) {
        respond(200, sse("response.completed", """
                {"response":{"id":"resp_1","status":"completed","usage":%s,"output":[{"type":"message","content":[{"type":"output_text","text":"complete"}]}]}}"""
                .formatted(usage)));

        var chunks = model.stream(new Prompt("hello")).collectList().block();
        assertThat(chunks).extracting(chunk -> chunk.getResult().getOutput().getText()).containsExactly("complete", "");
        var terminal = chunks.get(1);
        assertThat(terminal.getMetadata().getId()).isEqualTo("resp_1");
        assertThat(terminal.getResult().getMetadata().getFinishReason()).isEqualTo("stop");
        assertThat(terminal.getMetadata().getUsage().getNativeUsage()).isEqualTo(Map.of());
        assertThat(model.call(new Prompt("hello")).getResult().getOutput().getText()).isEqualTo("complete");
    }

    @Test
    void sendsResponsesFunctionSchemasAndPairedToolHistory() throws Exception {
        respond(200, sse("response.completed", "{\"response\":{\"status\":\"completed\"}}"));
        ToolCallback callback = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name("delegate_task").description("Delegate a task")
                        .inputSchema("{\"type\":\"object\",\"properties\":{\"task\":{\"type\":\"string\"}},\"required\":[\"task\"]}").build();
            }

            @Override
            public String call(String input) { throw new AssertionError("Model must not execute tools"); }
        };
        var options = ToolCallingChatOptions.builder().toolCallbacks(callback).build();
        List<org.springframework.ai.chat.messages.Message> history = List.of(new UserMessage("hello"), AssistantMessage.builder().content("")
                        .toolCalls(List.of(new AssistantMessage.ToolCall("call_old", "function", "delegate_task", "{}"))).build(),
                ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse("call_old", "delegate_task", "done"))).build());
        model.call(new Prompt(history, options));
        var body = new ObjectMapper().readTree(requestBody.get());
        assertThat(body.path("stream").asBoolean()).isTrue();
        assertThat(body.path("store").asBoolean()).isFalse();
        var tool = body.path("tools").get(0);
        assertThat(tool.path("type").asText()).isEqualTo("function");
        assertThat(tool.path("name").asText()).isEqualTo("delegate_task");
        assertThat(tool.path("description").asText()).isEqualTo("Delegate a task");
        assertThat(tool.path("strict").asBoolean()).isFalse();
        assertThat(tool.has("function")).isFalse();
        assertThat(tool.path("parameters").path("required").get(0).asText()).isEqualTo("task");
        assertThat(body.path("input").get(1).path("call_id").asText()).isEqualTo("call_old");
        assertThat(body.path("input").get(2).path("type").asText()).isEqualTo("function_call_output");
        assertThat(body.path("input").get(2).path("call_id").asText()).isEqualTo("call_old");
    }

    @Test
    void interleavedToolDeltasUseCallIdsAndFinalSnapshotsAreNotAppendedTwice() {
        String first = "{\"id\":\"fc_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"delegate_task\",\"arguments\":\"\"}";
        String second = "{\"id\":\"fc_2\",\"type\":\"function_call\",\"call_id\":\"call_2\",\"name\":\"read_host\",\"arguments\":\"\"}";
        String finalFirst = first.replace("\"arguments\":\"\"", "\"arguments\":\"{\\\"task\\\":\\\"inspect\\\"}\"");
        String finalSecond = second.replace("\"arguments\":\"\"", "\"arguments\":\"{}\"");
        respond(200, ": heartbeat\n\n"
                + sse("response.output_item.added", "{\"output_index\":0,\"item\":" + first + "}")
                + sse("response.output_item.added", "{\"output_index\":1,\"item\":" + second + "}")
                + sse("response.function_call_arguments.delta", "{\"item_id\":\"fc_1\",\"delta\":\"{\\\"task\\\":\"}")
                + sse("response.function_call_arguments.delta", "{\"item_id\":\"fc_2\",\"delta\":\"{}\"}")
                + sse("response.function_call_arguments.done", "{\"item_id\":\"fc_1\",\"arguments\":\"{\\\"task\\\":\\\"inspect\\\"}\"}")
                + sse("response.output_item.done", "{\"output_index\":0,\"item\":" + finalFirst + "}")
                + sse("response.completed", "{\"response\":{\"id\":\"resp_1\",\"model\":\"returned-model\",\"status\":\"completed\",\"output\":["
                + finalFirst + "," + finalSecond + "],\"usage\":{\"input_tokens\":11,\"output_tokens\":7,\"total_tokens\":18,\"output_tokens_details\":{\"reasoning_tokens\":3}}}}")
                + "data: [DONE]\n\n");
        var response = model.call(new Prompt("hello"));
        assertThat(response.getResult().getOutput().getToolCalls()).containsExactly(
                new AssistantMessage.ToolCall("call_1", "function", "delegate_task", "{\"task\":\"inspect\"}"),
                new AssistantMessage.ToolCall("call_2", "function", "read_host", "{}"));
        assertThat(response.getMetadata().getId()).isEqualTo("resp_1");
        assertThat(response.getMetadata().getModel()).isEqualTo("returned-model");
        assertThat(response.getMetadata().getUsage().getPromptTokens()).isEqualTo(11);
        assertThat(response.getMetadata().getUsage().getCompletionTokens()).isEqualTo(7);
        assertThat(response.getMetadata().getUsage().getTotalTokens()).isEqualTo(18);
        assertThat(response.getResult().getMetadata().getFinishReason()).isEqualTo("tool_calls");
        var accumulator = new com.easyshell.server.ai.orchestrator.ToolCallAccumulator();
        model.stream(new Prompt("hello")).doOnNext(chunk -> accumulator.accumulate(chunk.getResult().getOutput().getToolCalls())).blockLast();
        assertThat(accumulator.getCompleted()).isEqualTo(response.getResult().getOutput().getToolCalls());
    }

    @Test
    void textDoneAndCompletedOnlyEmitMissingSuffixAndSubscriptionsAreIndependent() {
        respond(200, sse("response.output_text.delta", "{\"item_id\":\"msg_1\",\"output_index\":0,\"content_index\":0,\"delta\":\"hello\"}")
                + sse("response.output_text.done", "{\"item_id\":\"msg_1\",\"output_index\":0,\"content_index\":0,\"text\":\"hello world\"}")
                + sse("response.completed", "{\"response\":{\"status\":\"completed\",\"output\":[{\"id\":\"msg_1\",\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"hello world!\"}]}]}}"));
        var stream = model.stream(new Prompt("hello"));
        for (int i = 0; i < 2; i++) {
            assertThat(stream.map(chunk -> chunk.getResult().getOutput().getText()).collectList().block())
                    .containsExactly("hello", " world", "!", "");
        }
        assertThat(model.call(new Prompt("hello")).getResult().getOutput().getText()).isEqualTo("hello world!");
    }

    @Test
    void completedSnapshotCanSupplyAllOutputWithoutDeltas() {
        respond(200, sse("response.completed", "{\"response\":{\"status\":\"completed\",\"output\":[{\"id\":\"msg_1\",\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"complete\"}]},{\"id\":\"fc_1\",\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"delegate_task\",\"arguments\":\"{}\"}]}}"));
        var response = model.call(new Prompt("hello"));
        assertThat(response.getResult().getOutput().getText()).isEqualTo("complete");
        assertThat(response.getResult().getOutput().getToolCalls()).containsExactly(
                new AssistantMessage.ToolCall("call_1", "function", "delegate_task", "{}"));
    }

    @Test
    void incompleteCancelledAndPrematureEofFailSafely() {
        respond(200, sse("response.incomplete", "{\"response\":{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"upstream-private-detail\"}}}"));
        assertSafeFailure(() -> model.call(new Prompt("hello")));
        server.removeContext("/responses");
        respond(200, sse("response.cancelled", "{}"));
        assertSafeFailure(() -> model.call(new Prompt("hello")));
        server.removeContext("/responses");
        respond(200, sse("response.output_text.delta", "{\"delta\":\"partial\"}") + "data: [DONE]\n\n");
        assertSafeFailure(() -> model.call(new Prompt("hello")));
        assertSafeLogs();
    }

    @Test
    void completedEventWithFailedStatusCannotBecomeSuccess() {
        respond(200, sse("response.completed", "{\"response\":{\"status\":\"failed\",\"error\":{\"message\":\"upstream-private-detail\"}}}"));
        assertSafeFailure(() -> model.call(new Prompt("hello")));
        assertSafeLogs();
    }

    @ParameterizedTest
    @CsvSource({"fc_1,call_2,read_host", "fc_2,call_1,read_host", "fc_1,call_1,other_tool"})
    void finalSnapshotCannotReassignEitherIdentityOrRenameACall(String item, String call, String name) {
        respond(200, sse("response.output_item.added", """
                {"item":{"id":"fc_1","type":"function_call","call_id":"call_1","name":"read_host","arguments":"{}"}}""")
                + sse("response.completed", """
                {"response":{"status":"completed","output":[{"id":"%s","type":"function_call","call_id":"%s",\
                "name":"%s","arguments":"{}"}]}}""".formatted(item, call, name)));
        assertSafeFailure(() -> model.stream(new Prompt("hello")).blockLast());
        assertSafeFailure(() -> model.call(new Prompt("hello")));
        assertSafeLogs();
    }

    @ParameterizedTest
    @ValueSource(strings = {"eof", "incomplete", "missing-status", "late", "late-delta", "renamed"})
    void completeToolArgumentsDoNotAuthorizeAnUnconfirmedOrContradictoryStream(String ending) {
        String tool = sse("response.output_item.added", """
                {"item":{"id":"fc_1","type":"function_call","call_id":"call_1","name":"read_host","arguments":"{}"}}""");
        String tail = switch (ending) {
            case "incomplete" -> sse("response.incomplete", "{}");
            case "missing-status" -> sse("response.completed", "{}");
            case "late" -> sse("response.completed", "{\"response\":{\"status\":\"completed\"}}") + tool;
            case "late-delta" -> sse("response.function_call_arguments.done", "{\"item_id\":\"fc_1\",\"arguments\":\"{}\"}")
                    + sse("response.function_call_arguments.delta", "{\"item_id\":\"fc_1\",\"delta\":\" \"}")
                    + sse("response.completed", "{\"response\":{\"status\":\"completed\"}}");
            case "renamed" -> sse("response.function_call_arguments.done", """
                    {"item_id":"fc_1","name":"other_tool","arguments":"{}"}""")
                    + sse("response.completed", "{\"response\":{\"status\":\"completed\"}}");
            default -> "data: [DONE]\n\n";
        };
        respond(200, tool + tail);
        assertSafeFailure(() -> model.stream(new Prompt("hello")).blockLast());
        assertSafeLogs();
    }

    @Test
    void toolMappingsAreIndependentForConcurrentSubscriptionsToTheSameStream() {
        respond(200, sse("response.output_item.added", "{\"item\":{\"id\":\"fc_shared\",\"type\":\"function_call\",\"call_id\":\"call_shared\",\"name\":\"delegate_task\",\"arguments\":\"\"}}")
                + sse("response.function_call_arguments.done", "{\"item_id\":\"fc_shared\",\"arguments\":\"{}\"}")
                + sse("response.completed", "{\"response\":{\"status\":\"completed\"}}"));
        var stream = model.stream(new Prompt("hello"));
        var outputs = reactor.core.publisher.Flux.merge(stream.collectList(), stream.collectList()).collectList().block();
        assertThat(outputs).hasSize(2).allSatisfy(chunks -> {
            var accumulator = new com.easyshell.server.ai.orchestrator.ToolCallAccumulator();
            chunks.forEach(chunk -> accumulator.accumulate(chunk.getResult().getOutput().getToolCalls()));
            assertThat(accumulator.getCompleted()).containsExactly(
                    new AssistantMessage.ToolCall("call_shared", "function", "delegate_task", "{}"));
        });
    }

    @Test
    void finalSnapshotThatContradictsDeltasFailsSafely() {
        respond(200, sse("response.output_text.delta", "{\"delta\":\"partial\"}")
                + sse("response.output_text.done", "{\"text\":\"upstream-private-detail\"}"));
        assertSafeFailure(() -> model.call(new Prompt("hello")));
        assertSafeLogs();
    }

    private static String sse(String type, String fields) {
        return "event: " + type + "\ndata: {\"type\":\"" + type + "\""
                + ("{}".equals(fields) ? "}" : "," + fields.substring(1)) + "\n\n";
    }

    private void assertSafeFailure(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(CopilotResponsesChatModel.ResponsesApiException.class)
                .hasMessageStartingWith("Copilot Responses API")
                .hasMessageNotContaining("upstream-private-detail")
                .hasNoCause();
    }

    private void assertSafeLogs() {
        assertThat(logs.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain("upstream-private-detail");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    private void respond(int status, String body) {
        server.createContext("/responses", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
    }
}
