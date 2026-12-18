package com.easyshell.server.ai.diagnostics;

import com.easyshell.server.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Debug diagnostics use a fresh correlation ID, never a request parameter, URL or business ID. */
@Slf4j
public final class ChatReadTrace {
    public enum Phase { RECOVERY, RUN, HISTORY, PROJECTION, SNAPSHOT, EVENTS, STREAM }

    private static final ThreadLocal<ChatReadTrace> CURRENT = new ThreadLocal<>();
    private final String request;
    private final Phase operation;
    private Phase phase;
    private long started = System.nanoTime();
    private int statements;
    private volatile String outcome = "COMPLETE";

    private ChatReadTrace(String request, Phase operation) {
        this.request = request;
        this.operation = this.phase = operation;
    }

    private static String correlate() {
        String id = UUID.randomUUID().toString();
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var response = attributes.getResponse();
            if (response != null) response.setHeader("X-Request-Id", id);
        }
        return id;
    }

    public static <T> T read(Phase operation, Supplier<T> action) {
        if (!log.isDebugEnabled()) return action.get();
        var previous = CURRENT.get();
        var trace = new ChatReadTrace(correlate(), operation);
        CURRENT.set(trace);
        try {
            return action.get();
        } catch (RuntimeException failure) {
            trace.outcome = category(failure);
            throw failure;
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
            trace.record();
        }
    }

    public static void enter(Phase phase) {
        var trace = CURRENT.get();
        if (trace == null) return;
        trace.record();
        trace.phase = phase;
        trace.started = System.nanoTime();
        trace.statements = 0;
    }

    static void statement() {
        var trace = CURRENT.get();
        if (trace != null) trace.statements++;
    }

    /** Capture only the ID before MVC releases the request. Each subscription owns its terminal state. */
    public static <T> Flux<ServerSentEvent<T>> stream(Phase operation, Flux<ServerSentEvent<T>> source) {
        if (!log.isDebugEnabled()) return source;
        String id = correlate();
        return Flux.defer(() -> {
            var trace = new ChatReadTrace(id, operation);
            return source.doOnNext(event -> {
                if ("reset".equals(event.event())) trace.outcome = "RESET";
            }).doOnError(error -> trace.outcome = category(error)).doFinally(signal -> {
                if (signal == SignalType.CANCEL) trace.outcome = "CANCEL";
                trace.record();
            });
        });
    }

    private static String category(Throwable failure) {
        if (failure instanceof BusinessException business) return switch (business.getCode()) {
            case 401, 403 -> "ACCESS";
            case 404 -> "MISSING";
            case 409 -> "CONFLICT";
            default -> business.getCode() >= 500 ? "SERVER" : "REJECTED";
        };
        if (failure instanceof DataAccessException) return "DATABASE";
        if (failure instanceof IOException) return "IO";
        return "SERVER";
    }

    private void record() {
        log.debug("CHAT_READ request={} operation={} phase={} elapsedUs={} sqlObserved={} outcome={}",
                request, operation, phase, TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - started),
                statements == 0 ? "-" : statements, outcome);
    }
}
