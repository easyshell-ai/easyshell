package com.easyshell.server.ai.diagnostics;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.UUID;

import static com.easyshell.server.ai.diagnostics.ChatReadTrace.Phase.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChatReadTraceTest {
    private final Logger logger = (Logger) LoggerFactory.getLogger(ChatReadTrace.class);
    private final Level original = logger.getLevel();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @BeforeEach void setup() {
        var request = new MockHttpServletRequest("GET", "/private");
        request.addHeader("X-Request-Id", "private");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request, response));
        logs.start();
        logger.addAppender(logs);
        logger.setLevel(Level.DEBUG);
    }

    @AfterEach void cleanup() {
        RequestContextHolder.resetRequestAttributes();
        logger.detachAppender(logs);
        logger.setLevel(original);
        logs.stop();
    }

    @Test void logsPhaseCountsWithoutReadingSqlOrLeakingContextOnFailure() {
        var counter = new ChatSqlCounter();
        var failure = new BusinessException(403, "private");
        assertThatThrownBy(() -> ChatReadTrace.read(RECOVERY, () -> {
            counter.preProcess(() -> { throw new AssertionError(); }, null);
            ChatReadTrace.enter(HISTORY);
            counter.preProcess(null, null);
            counter.preProcess(null, null);
            throw failure;
        })).isSameAs(failure);
        ChatReadTrace.enter(PROJECTION);
        var request = UUID.fromString(response.getHeader("X-Request-Id"));
        assertThat(ChatReadTrace.read(SNAPSHOT, () -> 42)).isEqualTo(42);
        assertThat(response.getHeader("X-Request-Id")).isNotEqualTo(request.toString());
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
                s -> assertThat(s).contains(request.toString(), "phase=RECOVERY", "sqlObserved=1"),
                s -> assertThat(s).contains(request.toString(), "phase=HISTORY", "sqlObserved=2", "outcome=ACCESS"),
                s -> assertThat(s).contains("phase=SNAPSHOT", "sqlObserved=-").doesNotContain(request.toString()));
        assertThat(logs.list).allSatisfy(log -> {
            assertThat(log.getFormattedMessage()).doesNotContain("private");
            assertThat(log.getThrowableProxy()).isNull();
        });
    }

    @Test void terminalSignalsArePerSubscriptionAndDoNotConsumeDataOrSwallowFailures() {
        var reset = ServerSentEvent.builder("private").event("reset").build();
        var failed = new IOException("private");
        var channel = ChatReadTrace.stream(EVENTS, Flux.just(reset));
        assertThat(channel.blockLast()).isSameAs(reset);
        channel.take(1).blockLast();
        ChatReadTrace.stream(STREAM, Flux.never()).subscribe().dispose();
        assertThatThrownBy(() -> ChatReadTrace.stream(EVENTS, Flux.error(failed)).blockLast()).hasCause(failed);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
                s -> assertThat(s).contains("outcome=RESET").doesNotContain("private"),
                s -> assertThat(s).contains("outcome=CANCEL"),
                s -> assertThat(s).contains("outcome=CANCEL"),
                s -> assertThat(s).contains("outcome=IO").doesNotContain("private"));
    }

    @Test void normalLoggingDoesNotDecorateStreamsOrResponses() {
        logger.setLevel(Level.INFO);
        Flux<ServerSentEvent<String>> source = Flux.never();
        assertThat(ChatReadTrace.stream(EVENTS, source)).isSameAs(source);
        assertThat(ChatReadTrace.read(SNAPSHOT, () -> 42)).isEqualTo(42);
        assertThat(response.getHeader("X-Request-Id")).isNull();
        assertThat(logs.list).isEmpty();
    }
}
