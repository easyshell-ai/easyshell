package com.easyshell.server.ai.orchestrator;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

/** Internal lifetime of one subscription. Cancellation closes admission; exit releases ownership. */
public final class OrchestrationRun {
    private static final ThreadLocal<OrchestrationRun> CURRENT = new ThreadLocal<>();
    private final Sinks.One<Boolean> cancellation = Sinks.one();
    private final CompletableFuture<Void> quiescence = new CompletableFuture<>();
    private final Set<Ticket> tickets = new HashSet<>();
    private final Set<Runnable> cancellationHooks = new HashSet<>();
    private boolean cancelled;
    private boolean sealed;
    private boolean failed;
    private boolean quiescent;
    private String response = "";
    private long modelTimeMs;
    private final java.util.Map<String, TrustedWorkflowDraftResult> trustedToolResults = new java.util.LinkedHashMap<>();

    /** Application invocation identity; provider call IDs belong only to the model protocol. */
    public String newToolInvocationId() {
        return "stream-" + java.util.UUID.randomUUID();
    }

    /** Completed admitted calls may report after cancellation, but never after quiescence. */
    public synchronized boolean recordTrustedToolResult(TrustedWorkflowDraftResult result) {
        if (result == null || !result.isInvocationResult() || quiescent || trustedToolResults.containsKey(result.getCallId())
                || trustedToolResults.size() >= TrustedWorkflowDraftResult.MAX_RESULTS) return false;
        trustedToolResults.put(result.getCallId(), result);
        return true;
    }

    public synchronized java.util.List<TrustedWorkflowDraftResult> trustedToolResults() {
        return java.util.List.copyOf(trustedToolResults.values());
    }

    public static OrchestrationRun current() { return CURRENT.get(); }
    public synchronized boolean isCancelled() { return cancelled; }
    public synchronized boolean isFailed() { return failed; }
    public synchronized void fail() { failed = true; }
    public CompletableFuture<Void> quiescence() { return quiescence; }
    public synchronized String response() { return response; }
    public synchronized void response(String value) { if (!cancelled) response = value == null ? "" : value; }
    public synchronized void append(String value) { if (!cancelled) response += value; }
    public synchronized void addModelTime(long elapsedMs) { if (elapsedMs > 0 && !cancelled) modelTimeMs += elapsedMs; }
    public synchronized long modelTimeMs() { return modelTimeMs; }
    public synchronized boolean accept(Runnable update) {
        if (cancelled) return false;
        update.run();
        return true;
    }

    public void cancel() {
        ArrayList<Runnable> hooks;
        ArrayList<Ticket> queued;
        synchronized (this) {
            if (cancelled) return;
            cancelled = true;
            hooks = new ArrayList<>(cancellationHooks);
            cancellationHooks.clear();
            queued = new ArrayList<>(tickets);
        }
        try {
            hooks.forEach(hook -> {
                try { hook.run(); }
                catch (RuntimeException ignored) { fail(); }
            });
        } finally {
            cancellation.tryEmitValue(true);
            queued.forEach(Ticket::cancelQueued);
        }
    }

    /** Registration and cancellation arbitrate under the same lock. Hooks never run under it. */
    public AutoCloseable onCancel(Runnable hook) {
        boolean invoke;
        synchronized (this) {
            invoke = cancelled;
            if (!invoke) cancellationHooks.add(hook);
        }
        if (invoke) hook.run();
        return () -> { synchronized (this) { cancellationHooks.remove(hook); } };
    }

    public <T> Flux<T> bind(Supplier<Flux<T>> source) {
        return Flux.defer(() -> {
            Ticket ticket = reserve();
            if (ticket == null || !ticket.begin()) return Flux.empty();
            try {
                // The factory can block. It owns a ticket until it actually returns, even on cancel.
                Flux<T> publisher = source.get();
                if (isCancelled()) return Flux.empty();
                return publisher.takeUntilOther(cancellation.asMono());
            } finally { ticket.exit(); }
        });
    }

    /** Admit an opaque callback before invoking it. An admitted callback may outlive cancellation. */
    public <T> T call(Supplier<T> callback) {
        Ticket ticket = reserve();
        if (ticket == null || !ticket.begin()) throw new CancellationException("Response cancelled");
        try { return inContext(callback); }
        finally { ticket.exit(); }
    }

    public CompletableFuture<Void> submit(Executor executor, Runnable callback) {
        Ticket ticket = reserve();
        if (ticket == null) return CompletableFuture.completedFuture(null);
        try {
            executor.execute(() -> {
                if (!ticket.begin()) return;
                try {
                    inContext(() -> { callback.run(); return null; });
                    ticket.completion.complete(null);
                } catch (Throwable error) {
                    ticket.completion.completeExceptionally(error);
                } finally { ticket.exit(); }
            });
        } catch (RuntimeException error) {
            ticket.completion.completeExceptionally(error);
            ticket.cancelQueued();
            throw error;
        }
        return ticket.completion;
    }

    public void start(Executor executor, Runnable callback) {
        try { submit(executor, callback); }
        finally { finishScheduling(); }
    }

    public void finishScheduling() {
        synchronized (this) { sealed = true; }
        checkQuiescence();
    }

    private synchronized Ticket reserve() {
        if (cancelled || quiescent) return null;
        Ticket ticket = new Ticket();
        tickets.add(ticket);
        return ticket;
    }

    private <T> T inContext(Supplier<T> work) {
        OrchestrationRun previous = CURRENT.get();
        CURRENT.set(this);
        try { return work.get(); }
        finally {
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }

    private void checkQuiescence() {
        boolean done;
        synchronized (this) {
            done = sealed && tickets.isEmpty() && !quiescent;
            if (done) quiescent = true;
        }
        if (done) quiescence.complete(null);
    }

    private final class Ticket {
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private boolean running;
        private boolean exited;
        boolean begin() {
            synchronized (OrchestrationRun.this) {
                if (exited) return false;
                // Admission was reserved before cancellation. Queued work still must not start.
                if (!cancelled) { running = true; return true; }
            }
            cancelQueued();
            return false;
        }
        void cancelQueued() {
            synchronized (OrchestrationRun.this) {
                if (running || exited) return;
                exited = true;
                tickets.remove(this);
            }
            completion.complete(null);
            checkQuiescence();
        }
        void exit() {
            synchronized (OrchestrationRun.this) {
                if (exited) return;
                exited = true;
                tickets.remove(this);
            }
            checkQuiescence();
        }
    }
}
