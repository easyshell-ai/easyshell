package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.orchestrator.InquiryExecution;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api/v1/ai/script")
@RequiredArgsConstructor
public class ScriptAiController {
    private final InquiryExecution execution;
    private final SensitiveDataFilter filter;
    private final LiteUserAccess users;
    private static final int CAPACITY = 20;
    private final Semaphore admissions = new Semaphore(CAPACITY);
    private final Scheduler timer = Schedulers.parallel();
    private final Scheduler workers = Schedulers.newBoundedElastic(4, CAPACITY, "script-ai-generate");

    @PreDestroy
    void shutdown() { workers.dispose(); }

    @Getter @Setter
    public static class ScriptGenerateRequest {
        private String prompt;
        private String os;
        private String scriptType;
        private String language;
        private String existingScript;
    }

    public enum Type { DONE, ERROR }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Result(String name, String description, String content, String summary) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ScriptEvent(Type type, Result result, String errorCode) {
        static ScriptEvent failed() { return new ScriptEvent(Type.ERROR, null, "SCRIPT_GENERATION_FAILED"); }
    }

    @PostMapping(value = "/generate", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Flux<ServerSentEvent<ScriptEvent>>> generateScript(
            @RequestBody ScriptGenerateRequest request, Authentication auth) {
        long actor;
        try {
            actor = users.requireActive(auth).getId();
        } catch (BusinessException denied) {
            return failure(denied.getCode());
        }
        ScriptGeneration input;
        try {
            input = ScriptGeneration.prepare(request, filter);
        } catch (IllegalArgumentException invalid) {
            return failure(400);
        }

        // Reserve before committing HTTP status. Only the first subscriber may take over the permit.
        if (!admissions.tryAcquire()) return failure(429);
        var pending = new AtomicBoolean(true);
        Disposable expiry;
        try {
            expiry = timer.schedule(() -> {
                if (pending.compareAndSet(true, false)) admissions.release();
            }, 5, TimeUnit.SECONDS);
        } catch (RejectedExecutionException unavailable) {
            admissions.release();
            return failure(429);
        }
        return response(200, Flux.defer(() -> {
            if (!pending.compareAndSet(true, false)) return Flux.just(data(ScriptEvent.failed()));
            expiry.dispose();
            return generate(actor, input).doFinally(signal -> admissions.release());
        }));
    }

    private Flux<ServerSentEvent<ScriptEvent>> generate(long actor, ScriptGeneration input) {
        var cancelled = new AtomicBoolean();
        var result = Mono.fromCallable(() -> draft(actor, input, cancelled))
                .subscribeOn(workers)
                .doOnCancel(() -> cancelled.set(true))
                .timeout(Duration.ofSeconds(90))
                .onErrorReturn(ScriptEvent.failed());
        var heartbeats = Flux.interval(Duration.ofSeconds(10)).onBackpressureDrop()
                .map(tick -> ServerSentEvent.<ScriptEvent>builder().comment("heartbeat").build());
        return Flux.merge(result.map(ScriptAiController::data), heartbeats)
                .takeUntil(event -> event.data() != null);
    }

    private ScriptEvent draft(long actor, ScriptGeneration input, AtomicBoolean cancelled) {
        if (cancelled.get()) return ScriptEvent.failed();
        try {
            String answer = execution.script(actor, input.message(), () -> {
                users.requireActive(actor);
                if (cancelled.get()) throw new CancellationException();
            });
            var draft = input.parse(answer, filter);
            users.requireActive(actor);
            return new ScriptEvent(Type.DONE, draft, null);
        } catch (RuntimeException failure) {
            // Keep provider errors out of Reactor's dropped-error logs even after cancellation.
            return ScriptEvent.failed();
        }
    }

    private static ServerSentEvent<ScriptEvent> data(ScriptEvent event) {
        return ServerSentEvent.<ScriptEvent>builder().data(event).build();
    }

    private static ResponseEntity<Flux<ServerSentEvent<ScriptEvent>>> failure(int status) {
        return response(status, Flux.just(data(ScriptEvent.failed())));
    }

    private static ResponseEntity<Flux<ServerSentEvent<ScriptEvent>>> response(
            int status, Flux<ServerSentEvent<ScriptEvent>> body) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_EVENT_STREAM)
                .header("X-Accel-Buffering", "no").header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }
}
