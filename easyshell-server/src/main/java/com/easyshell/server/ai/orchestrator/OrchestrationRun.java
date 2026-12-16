package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.assistant.MaterialAnswer;
import com.easyshell.server.ai.assistant.ReviewFacts;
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
    private final ReviewFacts reviewFacts = new ReviewFacts();
    private final MaterialAnswer materialAnswer = new MaterialAnswer();
    private boolean cancelled;
    private boolean sealed;
    private boolean failed;
    private boolean waitingInput;
    private boolean stoppedByUser;
    private boolean quiescent;
    private String response = "";
    private final java.util.List<com.easyshell.server.ai.model.vo.AiChatSegmentVO> segmentEntries = new ArrayList<>();
    private Long lastPersistedAssistantMessageId;
    private long modelTimeMs;
    private final java.util.Map<String, TrustedWorkflowDraftResult> trustedToolResults = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, java.util.Map<String, Object>> platformConfirmations = new java.util.LinkedHashMap<>();
    private volatile String sessionId;
    private volatile String runId;
    private final boolean parentLinkRequired;
    private volatile String executionStage;
    private volatile com.easyshell.server.ai.context.ChatExecutionMode executionMode;
    private volatile java.util.function.Consumer<AgentEvent> eventEmitter;
    private volatile AiToolContext interactiveToolContext;

    public OrchestrationRun() { this(null); }

    public OrchestrationRun(String runId) { this(runId, false); }

    public OrchestrationRun(String runId, boolean parentLinkRequired) {
        this.runId = runId;
        this.parentLinkRequired = parentLinkRequired;
    }

    public String runId() { return runId; }
    public ReviewFacts reviewFacts() { return reviewFacts; }
    public MaterialAnswer materialAnswer() { return materialAnswer; }
    public boolean requiresParentLink() { return parentLinkRequired; }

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

    public void bindSession(String value, java.util.function.Consumer<AgentEvent> emitter) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Session required");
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
                    || (segments != null && segments.stream().anyMatch(s -> "tool".equals(s.getKind())));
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

    public synchronized void finishDelegatedResponse(String value) {
        if (!cancelled) response = value == null ? "" : value;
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
        if (cancelled || toolName == null || toolName.isBlank()) return;
        segmentEntries.add(com.easyshell.server.ai.model.vo.AiChatSegmentVO.builder()
                .kind("tool")
                .toolCallId(callId)
                .toolName(toolName)
                .toolArgs(toolArgs == null ? "" : toolArgs)
                .partStatus("RUNNING")
                .build());
    }
    public synchronized void recordToolResult(String callId, String toolName, String toolResult) {
        if (cancelled) return;
        com.easyshell.server.ai.model.vo.AiChatSegmentVO target = null;
        if (callId != null && !callId.isBlank()) {
            for (int i = segmentEntries.size() - 1; i >= 0; i--) {
                var candidate = segmentEntries.get(i);
                if ("tool".equals(candidate.getKind()) && callId.equals(candidate.getToolCallId())) {
                    target = candidate;
                    break;
                }
            }
        }
        if (target == null && (callId == null || callId.isBlank())) {
            for (int i = segmentEntries.size() - 1; i >= 0; i--) {
                var candidate = segmentEntries.get(i);
                if ("tool".equals(candidate.getKind()) && candidate.getToolResult() == null
                        && (toolName == null || toolName.isEmpty() || toolName.equals(candidate.getToolName()))) {
                    target = candidate;
                    break;
                }
            }
        }
        if (target != null) {
            target.setToolResult(toolResult);
            target.setPartStatus("COMPLETED");
            if (target.getApprovalTaskId() == null
                    && com.easyshell.server.ai.service.ChatRunSegments.isRiskApprovalTool(target.getToolName())) {
                String taskId = com.easyshell.server.ai.service.ChatRunSegments.extractApprovalTaskId(toolResult);
                if (taskId != null) target.setApprovalTaskId(taskId);
            }
        }
    }
    public synchronized void recordRiskApprovalWait(String callId, String waitRef) {
        if (cancelled || waitRef == null || waitRef.isBlank()) return;
        com.easyshell.server.ai.model.vo.AiChatSegmentVO target = null;
        if (callId != null && !callId.isBlank()) {
            for (int i = segmentEntries.size() - 1; i >= 0; i--) {
                var candidate = segmentEntries.get(i);
                if ("tool".equals(candidate.getKind()) && callId.equals(candidate.getToolCallId())) {
                    target = candidate;
                    break;
                }
            }
        }
        if (target == null && (callId == null || callId.isBlank())) {
            for (int i = segmentEntries.size() - 1; i >= 0; i--) {
                var candidate = segmentEntries.get(i);
                if ("tool".equals(candidate.getKind())
                        && com.easyshell.server.ai.service.ChatRunSegments.isRiskApprovalTool(candidate.getToolName())
                        && candidate.getApprovalTaskId() == null) {
                    target = candidate;
                    break;
                }
            }
        }
        if (target != null) {
            target.setApprovalTaskId(waitRef);
            if (target.getToolResult() == null) target.setPartStatus("WAITING_APPROVAL");
        }
    }

    public synchronized void recordQuestionWait(String callId, String questionId) {
        if (cancelled || callId == null || questionId == null) return;
        for (int index = segmentEntries.size() - 1; index >= 0; index--) {
            var segment = segmentEntries.get(index);
            if ("tool".equals(segment.getKind()) && callId.equals(segment.getToolCallId())) {
                segment.setQuestionId(questionId);
                return;
            }
        }
    }

    public synchronized SegmentSnapshot snapshotSegment() {
        var copy = new ArrayList<com.easyshell.server.ai.model.vo.AiChatSegmentVO>(segmentEntries.size());
        for (var seg : segmentEntries) {
            if ("text".equals(seg.getKind()) && (seg.getText() == null || seg.getText().isBlank())) continue;
            copy.add(com.easyshell.server.ai.model.vo.AiChatSegmentVO.builder()
                    .kind(seg.getKind())
                    .text(seg.getText())
                    .toolCallId(seg.getToolCallId())
                    .toolName(seg.getToolName())
                    .toolArgs(seg.getToolArgs())
                    .toolResult(seg.getToolResult())
                    .approvalTaskId(seg.getApprovalTaskId())
                    .questionId(seg.getQuestionId())
                    .partStatus(partStatus(seg))
                    .build());
        }
        return new SegmentSnapshot(response, java.util.List.copyOf(copy), java.util.List.copyOf(trustedToolResults.values()));
    }
    private static String partStatus(com.easyshell.server.ai.model.vo.AiChatSegmentVO seg) {
        if (!"tool".equals(seg.getKind())) return null;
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
