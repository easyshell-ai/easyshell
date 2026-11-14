package com.easyshell.server.ai.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.prompt.Prompt;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CopilotResponsesChatModelTest {
    private HttpServer server;
    private CopilotResponsesChatModel model;
    private Logger logger;
    private Level previousLevel;
    private ListAppender<ILoggingEvent> logs;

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
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
    }
}
