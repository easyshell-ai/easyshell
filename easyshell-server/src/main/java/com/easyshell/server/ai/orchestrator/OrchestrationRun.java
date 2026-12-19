package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.assistant.GuardedAnswer;
import com.easyshell.server.ai.model.vo.AiChatSegmentVO;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.assistant.MaterialAnswer;
import com.easyshell.server.ai.assistant.ReviewFacts;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CancellationException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Internal lifetime of one subscription. Cancellation closes admission; exit releases ownership. */
public final class OrchestrationRun {
    /** Blocking model loops must not occupy the workers needed to subscribe or service their own requests. */
    public static ExecutorService blockingWorkers(String name) {
        var factory = new org.springframework.scheduling.concurrent.CustomizableThreadFactory(name + "-");
        factory.setDaemon(true);
        int capacity = reactor.core.scheduler.Schedulers.DEFAULT_BOUNDED_ELASTIC_SIZE;
        var workers = new ThreadPoolExecutor(capacity, capacity, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(256), factory);
        workers.allowCoreThreadTimeOut(true);
        return workers;
    }

    private static final ThreadLocal<OrchestrationRun> CURRENT = new ThreadLocal<>();
    private final Sinks.One<Boolean> cancellation = Sinks.one();
    private final CompletableFuture<Void> quiescence = new CompletableFuture<>();
    private final AtomicBoolean subscribed = new AtomicBoolean();
    private final Set<Ticket> tickets = new HashSet<>();
    private final Set<Runnable> cancellationHooks = new HashSet<>();
    private final ReviewFacts reviewFacts = new ReviewFacts();
    private final MaterialAnswer materialAnswer = new MaterialAnswer();
    private final TaskObservations taskObservations = new TaskObservations();

    TaskObservations taskObservations() { return taskObservations; }
    private boolean cancelled;
    private boolean sealed;
    private boolean failed;
    private boolean waitingInput;
    private boolean stoppedByUser;
    private boolean quiescent;
    private String response = "";
    private final java.util.List<com.easyshell.server.ai.model.vo.AiChatSegmentVO> segmentEntries = new ArrayList<>();
    private Long lastPersistedAssistantMessageId;
    private final ArrayList<Long> humanSteers = new ArrayList<>();

    synchronized void admitSteer(long messageId) { humanSteers.add(messageId); }

    public synchronized java.util.List<Long> humanSteers() { return java.util.List.copyOf(humanSteers); }
    private long modelTimeMs;
    private final java.util.Map<String, TrustedWorkflowDraftResult> trustedToolResults = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, java.util.Map<String, Object>> platformConfirmations = new java.util.LinkedHashMap<>();
    private volatile String sessionId;
    private volatile String runId;
    private final boolean delegated;
    private volatile Long delegatedInputId;
    private volatile String executionStage;
    private volatile com.easyshell.server.ai.context.ChatExecutionMode executionMode;
    private volatile java.util.function.Consumer<AgentEvent> eventEmitter;
    private volatile AiToolContext interactiveToolContext;

    public OrchestrationRun() { this(null); }

    public OrchestrationRun(String runId) { this(runId, false); }

    public OrchestrationRun(String runId, boolean delegated) {
        this.runId = runId;
        this.delegated = delegated;
    }

    public String runId() { return runId; }
    public ReviewFacts reviewFacts() { return reviewFacts; }
    public MaterialAnswer materialAnswer() { return materialAnswer; }
    public boolean isDelegated() { return delegated; }

    /** The committed DELEGATION message, not the input ledger's own primary key. */
    public Long delegatedInputId() { return delegatedInputId; }

    public synchronized void bindDelegatedInput(long messageId) {
        if (!delegated || runId == null || sessionId == null || messageId <= 0 || delegatedInputId != null) {
            throw new IllegalStateException("Invalid delegated input binding");
        }
        delegatedInputId = messageId;
    }

    /** The delegated run's registry assigns its ID before the source is subscribed. */
    public synchronized void bindRunId(String value) {
        if (value == null || value.isBlank() || (runId != null && !runId.equals(value))) {
            throw new IllegalArgumentException("Invalid admitted run id");
        }
        runId = value;
    }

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

    public synchronized void registerPlatformConfirmation(String id, java.util.Map<String, Object> intent) {
        if (id == null || intent == null || cancelled || quiescent) throw new IllegalStateException("Run cannot accept platform confirmation");
        platformConfirmations.put(id, java.util.Map.copyOf(intent));
    }

    public synchronized void removePlatformConfirmation(String id) { platformConfirmations.remove(id); }

    public synchronized java.util.Map<String, Object> consumePlatformConfirmation(String id) {
        if (cancelled || quiescent) return null;
        return platformConfirmations.remove(id);
    }

    public synchronized void bindSession(String value, java.util.function.Consumer<AgentEvent> emitter) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Session required");
        if (delegatedInputId != null && !value.equals(sessionId)) {
            throw new IllegalStateException("Delegated input session cannot change");
        }
        sessionId = value; eventEmitter = emitter;
    }

    public String sessionId() { return sessionId; }
    public void stage(String value) { executionStage = value; }
    public String stage() { return executionStage; }
    public boolean hasEventEmitter() { return eventEmitter != null; }
    public void bindExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode mode) {
        if (mode == null) throw new IllegalArgumentException("Execution mode required");
        executionMode = mode;
    }
    public com.easyshell.server.ai.context.ChatExecutionMode executionMode() { return executionMode; }

    synchronized void bindInteractiveToolContext(AiToolContext context) {
        if (interactiveToolContext != null && !interactiveToolContext.equals(context)) {
            throw new IllegalStateException("Interactive Chat actor cannot change during a run");
        }
        interactiveToolContext = context;
    }

    public boolean matchesInteractiveToolContext(AiToolContext context) {
        return context.equals(interactiveToolContext) && context.sessionId().equals(sessionId)
                && context.executionMode() == executionMode;
    }

    public boolean emit(AgentEvent event) {
        var emitter = eventEmitter;
        if (emitter == null || isCancelled()) return false;
        emitter.accept(event);
        return true;
    }

    public static OrchestrationRun current() { return CURRENT.get(); }
    public synchronized boolean isCancelled() { return cancelled; }
    public synchronized boolean isFailed() { return failed; }
    public synchronized void fail() { failed = true; }
    public synchronized boolean isWaitingInput() { return waitingInput; }
    public synchronized void markWaitingInput() { waitingInput = true; }
    public synchronized boolean isStoppedByUser() { return stoppedByUser; }
    /** Explicit chat stop only; parent cancellation is an internal interruption. */
    public synchronized void markStoppedByUser() { stoppedByUser = true; }
    public CompletableFuture<Void> quiescence() { return quiescence; }
    public record SegmentSnapshot(String content,
                                  java.util.List<com.easyshell.server.ai.model.vo.AiChatSegmentVO> segments,
                                  java.util.List<TrustedWorkflowDraftResult> trustedResults) {
        public boolean hasOutput() {
            return (content != null && !content.isEmpty())
                    || (trustedResults != null && !trustedResults.isEmpty())
                    || (segments != null && segments.stream().anyMatch(AiChatSegmentVO::requiresStorage));
        }
    }

    public synchronized String response() { return response; }
    public synchronized void response(String value) {
        if (!cancelled) {
            response = value == null ? "" : value;
            segmentEntries.clear();
            if (!response.isBlank()) {
                segmentEntries.add(com.easyshell.server.ai.model.vo.AiChatSegmentVO.builder()
                        .kind("text").text(response).build());
            }
        }
    }

    synchronized void appendFacts(GuardedAnswer.Facts facts) {
        if (!cancelled) segmentEntries.add(AiChatSegmentVO.builder().kind("facts").facts(facts).build());
    }

    public synchronized void append(String value) {
        if (cancelled || value == null || value.isEmpty()) return;
        response += value;
        if (!segmentEntries.isEmpty() && "text".equals(segmentEntries.get(segmentEntries.size() - 1).getKind())) {
            var tail = segmentEntries.get(segmentEntries.size() - 1);
            tail.setText((tail.getText() == null ? "" : tail.getText()) + value);
        } else {
            segmentEntries.add(com.easyshell.server.ai.model.vo.AiChatSegmentVO.builder()
                    .kind("text").text(value).build());
        }
    }
    public synchronized void recordToolCall(String callId, String toolName, String toolArgs) {
        if (cancelled || quiescent || toolName == null || toolName.isBlank()) return;
        segmentEntries.add(com.easyshell.server.ai.model.vo.AiChatSegmentVO.builder()
                .kind("tool")
                .toolCallId(callId)
                .toolName(toolName)
                .toolArgs(toolArgs == null ? "" : toolArgs)
                .partStatus("RUNNING")
                .build());
    }
    public void recordToolResult(String callId, String toolName, String toolResult) {
        recordToolResult(callId, toolName, toolResult, null);
    }

    /** Preserve the receipt before callback delivery or a cancellation race can interrupt presentation. */
    public synchronized void recordToolOutcome(ToolOutcome outcome) {
        if (quiescent || outcome == null) return;
        var target = pendingTool(outcome.invocationId(), outcome.toolName());
        if (target == null || target.getToolOutcome() != null) return;
        target.setToolOutcome(outcome);
        if (cancelled) target.setPartStatus("CANCELLED");
    }

    private AiChatSegmentVO pendingTool(String callId, String toolName) {
        for (int i = segmentEntries.size() - 1; i >= 0; i--) {
            var segment = segmentEntries.get(i);
            if (!"tool".equals(segment.getKind()) || !callId.equals(segment.getToolCallId())) continue;
            return segment.getToolName().equals(toolName) && "RUNNING".equals(segment.getPartStatus()) ? segment : null;
        }
        return null;
    }

    /** An admitted producer can settle after cancellation. Never append late callback text. */
    public synchronized void recordToolResult(String callId, String toolName, String toolResult, ToolOutcome outcome) {
        if (quiescent || (cancelled && outcome == null) || (outcome != null && !outcome.matches(callId, toolName))) return;
        AiChatSegmentVO target = null;
        if (callId != null && !callId.isBlank()) {
            target = pendingTool(callId, toolName);
        } else {
            for (int i = segmentEntries.size() - 1; i >= 0; i--) {
                var candidate = segmentEntries.get(i);
                if ("tool".equals(candidate.getKind()) && "RUNNING".equals(candidate.getPartStatus())
                        && (candidate.getToolCallId() == null || candidate.getToolCallId().isBlank())
                        && (toolName == null || toolName.isEmpty() || toolName.equals(candidate.getToolName()))) {
                    target = candidate;
                    break;
                }
            }
        }
        if (target != null) {
            if (target.getToolOutcome() != null && !target.getToolOutcome().equals(outcome)) return;
            if (outcome != null) target.setToolOutcome(outcome);
            if (cancelled) {
                target.setPartStatus("CANCELLED");
                return;
            }
            target.setToolResult(toolResult);
            target.setPartStatus("COMPLETED");
            if (outcome == null && target.getApprovalTaskId() == null
                    && com.easyshell.server.ai.service.ChatRunSegments.isRiskApprovalTool(target.getToolName())) {
                String taskId = com.easyshell.server.ai.service.ChatRunSegments.extractApprovalTaskId(toolResult);
                if (taskId != null) target.setApprovalTaskId(taskId);
            }
        }
    }

    /** Called only after the durable wait has been published. */
    public synchronized AgentEvent recordToolWait(String callId, String toolName, String kind, String ref) {
        if (quiescent || ref == null || ref.isBlank() || !("RISK_CONFIRMATION".equals(kind) || "QUESTION".equals(kind))) {
            throw new IllegalArgumentException("Invalid tool wait");
        }
        var outcome = new ToolOutcome(callId, toolName, ToolOutcome.Status.WAITING, kind);
        var segment = pendingTool(callId, toolName);
        if (segment != null && (segment.getToolOutcome() == null
                || segment.getToolOutcome().status() == ToolOutcome.Status.UNKNOWN)) {
            if ("RISK_CONFIRMATION".equals(kind)) {
                segment.setApprovalTaskId(ref);
                segment.setPartStatus("WAITING_APPROVAL");
            } else segment.setQuestionId(ref);
            segment.setToolOutcome(outcome);
            var event = AgentEvent.awaitingInput(kind, ref, callId);
            event.setToolName(toolName);
            event.setToolOutcome(outcome);
            return event;
        }
        // A committed wait still needs publication even without a matching local display segment.
        return AgentEvent.awaitingInput(kind, ref, callId);
    }

    public synchronized SegmentSnapshot snapshotSegment() {
        var copy = new ArrayList<com.easyshell.server.ai.model.vo.AiChatSegmentVO>(segmentEntries.size());
        for (var seg : segmentEntries) {
            if ("text".equals(seg.getKind()) && (seg.getText() == null || seg.getText().isBlank())) continue;
            copy.add(com.easyshell.server.ai.model.vo.AiChatSegmentVO.builder()
                    .kind(seg.getKind())
                    .facts(seg.getFacts())
                    .text(seg.getText())
                    .toolCallId(seg.getToolCallId())
                    .toolName(seg.getToolName())
                    .toolArgs(seg.getToolArgs())
                    .toolResult(seg.getToolResult())
                    .toolOutcome(seg.getToolOutcome())
                    .approvalTaskId(seg.getApprovalTaskId())
                    .questionId(seg.getQuestionId())
                    .partStatus(partStatus(seg))
                    .build());
        }
        return new SegmentSnapshot(response, java.util.List.copyOf(copy), java.util.List.copyOf(trustedToolResults.values()));
    }
    private String partStatus(AiChatSegmentVO seg) {
        if (!"tool".equals(seg.getKind())) return null;
        if (cancelled && "RUNNING".equals(seg.getPartStatus()) && seg.getQuestionId() == null) return "CANCELLED";
        if (seg.getPartStatus() != null) return seg.getPartStatus();
        if (seg.getToolResult() != null) return "COMPLETED";
        if (seg.getApprovalTaskId() != null) return "WAITING_APPROVAL";
        return "FAILED";
    }

    public synchronized void resetSegmentAfterSeal(Long sealedMessageId) {
        if (sealedMessageId != null) lastPersistedAssistantMessageId = sealedMessageId;
        response = "";
        segmentEntries.clear();
        trustedToolResults.clear();
    }
    public synchronized Long lastPersistedAssistantMessageId() { return lastPersistedAssistantMessageId; }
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
            platformConfirmations.clear();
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
        return submit(executor, callback, false);
    }

    private CompletableFuture<Void> submit(Executor executor, Runnable callback, boolean root) {
        Ticket ticket = reserve();
        // Seal with the root ticket still held. Even a fast worker then owns its exit
        // and finalization instead of handing blocking persistence back to the subscriber.
        if (root) finishScheduling();
        if (ticket == null) return CompletableFuture.completedFuture(null);
        try {
            executor.execute(() -> {
                if (!ticket.begin()) return;
                try {
                    inContext(() -> { callback.run(); return null; });
                    ticket.completion.complete(null);
                } catch (Throwable error) {
                    if (root && !isCancelled()) fail();
                    ticket.completion.completeExceptionally(error);
                } finally { ticket.exit(); }
            });
        } catch (RuntimeException | Error error) {
            if (root) fail();
            ticket.completion.completeExceptionally(error);
            ticket.cancelQueued();
            throw error;
        }
        return ticket.completion;
    }

    /** The subscription owns cancellation and transport completion, independent of the terminal database write. */
    public Flux<AgentEvent> events(Executor executor, Consumer<FluxSink<AgentEvent>> worker) {
        return Flux.create(sink -> {
            if (!subscribed.compareAndSet(false, true)) {
                sink.error(new IllegalStateException("Execution already subscribed"));
                return;
            }
            sink.onCancel(this::cancel);
            CompletableFuture<Void> root;
            try {
                root = submit(executor, () -> worker.accept(sink), true);
            } catch (RuntimeException failure) {
                sink.error(failure);
                return;
            }
            root.whenComplete((ignored, failure) -> quiescence.thenRun(() -> {
                if (sink.isCancelled()) return;
                if (failure == null || isCancelled()) sink.complete();
                else sink.error(failure);
            }));
        });
    }

    public void start(Executor executor, Runnable callback) {
        submit(executor, callback, true);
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
