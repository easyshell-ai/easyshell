package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunStore;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Persistent recovery facts. No execution is ever reconstructed from a read request. */
@Component
public class AiChatRuns {
    private static final Logger log = LoggerFactory.getLogger(AiChatRuns.class);
    private static final int MAX_RUNS = 256;
    private static final int MAX_EVENTS = 512;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CONTENT = 1024 * 1024;
    private static final int MAX_RECENT_DELIVERY_SETTINGS = 1_000;
    private static final Duration WAKEUP_FALLBACK_INTERVAL = Duration.ofSeconds(1);
    private enum WriteMode { REQUIRED, CONTROL, BACKGROUND }
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    // The registry monitor protects membership only. Never acquire a run lock, call a
    // registration callback or touch storage while holding it (callers may own session rows).
    private final LinkedHashMap<String, Run> runs = new LinkedHashMap<>();
    private final Map<String, String> admissions = new HashMap<>();
    // A run can be published, completed and evicted during a single durable lookup.
    // Keep its identity under the registry monitor only while this session has readers.
    private static final class LatestWatch {
        int readers;
        Run published;
    }
    private record LatestRead(String sessionId, LatestWatch watch, Run before) {
        Run publication() { return watch.published == before ? null : watch.published; }
    }
    private final Map<String, LatestWatch> latestWatches = new HashMap<>();
    // If even orphan fencing fails, retain the existing reservation and only the
    // identifiers needed to retry it. No source, runtime or registration is retained.
    private record Orphan(String sessionId, String runId, String continuationId, AtomicBoolean scheduled) {}
    private final Map<String, Orphan> orphans = new HashMap<>();
    private final ThreadPoolExecutor flushWorkers = flushWorkers();
    /** Most recent top-level run settings per session; bounded LRU and aged out after the TTL. */
    private final LinkedHashMap<String, RecentDeliverySettings> recentDeliverySettings =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, RecentDeliverySettings> eldest) {
                    return size() > MAX_RECENT_DELIVERY_SETTINGS;
                }
            };
    private final ChatRunStore store;
    private final com.easyshell.server.ai.security.SensitiveDataFilter filter = new com.easyshell.server.ai.security.SensitiveDataFilter();
    private ChatNotificationService notifications;
    private AiChatContinuationService continuations;
    private ChatRunStatsService stats;
    private MeterRegistry metrics;

    @org.springframework.beans.factory.annotation.Value("${easyshell.chat.run-settings-ttl-ms:600000}")
    private long recentDeliverySettingsTtlMs = 600_000;
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNotifications(ChatNotificationService notifications) { this.notifications = notifications; }

    @org.springframework.beans.factory.annotation.Autowired
    void setContinuations(@org.springframework.context.annotation.Lazy AiChatContinuationService continuations) {
        this.continuations = continuations;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setStats(ChatRunStatsService stats) { this.stats = stats; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMetrics(MeterRegistry metrics) { this.metrics = metrics; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEventPublisher(org.springframework.context.ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    /** Compatibility for isolated legacy unit tests only; Spring must use the required store constructor. */
    public AiChatRuns() { this.store = null; }

    @org.springframework.beans.factory.annotation.Autowired
    public AiChatRuns(ChatRunStore store) {
        this.store = Objects.requireNonNull(store);
        store.interruptActive();
    }

    private static ThreadPoolExecutor flushWorkers() {
        var workers = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_RUNS),
                task -> {
                    var thread = new Thread(task, "chat-run-flush");
                    thread.setDaemon(true);
                    return thread;
                });
        workers.allowCoreThreadTimeOut(true);
        return workers;
    }

    @PreDestroy
    void shutdownFlushWorkers() { flushWorkers.shutdown(); }

    /** CONTENT durability window: 250ms plus scheduler/DB latency; terminal and control facts flush immediately.
     * A crash can lose that trailing content window. Recovery never retries the interrupted execution.
     * Do not tie up the shared scheduler or queue a second write behind a stalled run.
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 250)
    void scheduleFlushes() { submitFlushes(); }

    /** Explicit callers can wait for the writes they submitted. */
    public void flushPending() {
        CompletableFuture.allOf(submitFlushes().toArray(CompletableFuture[]::new)).join();
    }

    private List<CompletableFuture<Void>> submitFlushes() {
        if (store == null) return List.of();
        List<Run> registered;
        List<Orphan> pending;
        synchronized (this) {
            registered = List.copyOf(runs.values());
            pending = List.copyOf(orphans.values());
        }
        var writes = new ArrayList<CompletableFuture<Void>>();
        for (Orphan orphan : pending) {
            writes.add(submitFlush(orphan.scheduled(), () -> retryInterruption(orphan)));
        }
        for (Run run : registered) {
            if (run.dirty && !run.persistLock.isLocked()) {
                writes.add(submitFlush(run.flushScheduled, () -> run.persist(WriteMode.BACKGROUND)));
            }
        }
        return writes;
    }

    private CompletableFuture<Void> submitFlush(AtomicBoolean scheduled, Runnable task) {
        if (!scheduled.compareAndSet(false, true)) return CompletableFuture.completedFuture(null);
        try {
            return CompletableFuture.runAsync(() -> {
                try { task.run(); }
                finally { scheduled.set(false); }
            }, flushWorkers);
        } catch (RejectedExecutionException busy) {
            // Keep the dirty generation eligible for the next tick.
            scheduled.set(false);
            return CompletableFuture.completedFuture(null);
        }
    }

    private void retryInterruption(Orphan orphan) {
        try {
            store.interruptAdmission(orphan.continuationId(), orphan.runId());
            synchronized (this) {
                orphans.remove(orphan.sessionId(), orphan);
                admissions.remove(orphan.sessionId(), orphan.runId());
            }
        } catch (RuntimeException failure) {
            log.warn("Chat run admission fence pending: run={} exceptionClass={}", orphan.runId(),
                    failure.getClass().getSimpleName());
        }
    }

    public record Event(long sequence, JsonNode event) {
        public Event {
            // Also runs when Jackson restores sequence zero and the replay ring from pre-upgrade rows.
            ChatMessageServerSegments.protectTrace(event);
        }
    }

    /** In-process steer admission state for one top-level run. */
    public enum DeliveryState { OPEN, CLOSING, CLOSED }

    /** Frozen settings used to complete an old-client steer body before it can ever become queue. */
    public record DeliverySettings(String provider, String model, java.util.List<String> targetAgentIds,
                                   String executionMode, String agentKey, Boolean enableTools, boolean draftReceipt) {
        public DeliverySettings(String provider, String model, java.util.List<String> targetAgentIds,
                                String executionMode, String agentKey, Boolean enableTools) {
            this(provider, model, targetAgentIds, executionMode, agentKey, enableTools, false);
        }

        public static DeliverySettings forDraftReceipt() {
            return new DeliverySettings(null, null, null, null, null, false, true);
        }

        public DeliverySettings {
            targetAgentIds = targetAgentIds == null ? null : java.util.List.copyOf(targetAgentIds);
        }
    }

    /** A receipt advances the latest-run fence but never changes the settings owner or extends the TTL. */
    record DeliverySource(String runId, DeliverySettings settings, String latestRunId) {
        DeliverySource(String runId, DeliverySettings settings) { this(runId, settings, runId); }
    }
    private record RecentDeliverySettings(DeliverySource source, long recordedAtNanos) { }

    public record Snapshot(String runId, String sessionId, String status, long oldestSequence,
                           long latestSequence, String content, boolean contentTruncated,
                           List<Event> events, String recoveryScope, Long assistantMessageId,
                           boolean finalized, List<JsonNode> presentationEvents, String error, String errorCode) {
        public Snapshot(String runId, String sessionId, String status, long oldestSequence,
                        long latestSequence, String content, boolean contentTruncated,
                        List<Event> events, String recoveryScope, Long assistantMessageId,
                        boolean finalized, List<JsonNode> presentationEvents, String error) {
            this(runId, sessionId, status, oldestSequence, latestSequence, content, contentTruncated,
                    events, recoveryScope, assistantMessageId, finalized, presentationEvents, error, null);
        }

        public Snapshot(String runId, String sessionId, String status, long oldestSequence,
                        long latestSequence, String content, boolean contentTruncated,
                        List<Event> events, String recoveryScope, Long assistantMessageId) {
            this(runId, sessionId, status, oldestSequence, latestSequence, content, contentTruncated,
                    events, recoveryScope, assistantMessageId, Display.restore(events));
        }

        private Snapshot(String runId, String sessionId, String status, long oldestSequence,
                         long latestSequence, String content, boolean contentTruncated,
                         List<Event> events, String recoveryScope, Long assistantMessageId, Display display) {
            this(runId, sessionId, status, oldestSequence, latestSequence, content, contentTruncated,
                    events, recoveryScope, assistantMessageId, !Set.of("RUNNING", "STOPPING", "FAILED").contains(status),
                    display.events(), display.error(), display.errorCode());
        }
        public Snapshot(String runId, String sessionId, String status, long oldestSequence,
                        long latestSequence, String content, boolean contentTruncated,
                        List<Event> events, String recoveryScope) {
            this(runId, sessionId, status, oldestSequence, latestSequence, content, contentTruncated,
                    events, recoveryScope, null);
        }
    }

    /** Sequence zero carries the complete projection even after the replay ring evicts the original failure. */
    private record Display(List<JsonNode> events, String error, String errorCode) {
        static Display restore(List<Event> stored) {
            var events = new java.util.ArrayList<JsonNode>();
            String error = null;
            String code = null;
            for (Event entry : stored) {
                var event = entry.event();
                String type = event.path("type").asText();
                if (entry.sequence() == 0 && "RECOVERY_SNAPSHOT".equals(type)) {
                    event.path("presentationEvents").forEach(events::add);
                    return new Display(List.copyOf(events), event.path("error").textValue(), event.path("errorCode").textValue());
                }
                if ("ERROR".equals(type)) {
                    error = event.path("content").textValue();
                    code = event.path("errorCode").textValue();
                }
                if (!"CONTENT".equals(type) && !"PLAN_SUMMARY".equals(type)) events.add(event);
            }
            return new Display(List.copyOf(events), error, code);
        }
    }

    @FunctionalInterface
    interface TerminalAction {
        /** Join the snapshot transaction. Return only the wakeup to run after acknowledgement. */
        Runnable record(Snapshot terminal, String response);
    }

    /** A synchronous audit rejection inside the writer, distinct from an uncertain store commit. */
    private static final class DelegatedAuditRejected extends RuntimeException {
        DelegatedAuditRejected(RuntimeException cause) { super(cause); }
    }

    static void auditDelegated(Runnable audit) {
        try {
            audit.run();
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException unavailable) {
            throw unavailable;
        } catch (RuntimeException rejected) {
            throw new DelegatedAuditRejected(rejected);
        }
    }

    /**
     * Claim service finalization during registration, including rejection before subscription.
     * Only the registry completes the returned stage, after the sealed generation is acknowledged.
     */
    CompletionStage<Snapshot> ownFinalization(String runId, TerminalAction action) {
        return observeFinalization(runId, action, true);
    }

    /** An ordinary or resumed source installs its service finalizer only on subscription. */
    CompletionStage<Snapshot> observeFinalization(String runId, TerminalAction action) {
        return observeFinalization(runId, action, false);
    }

    private CompletionStage<Snapshot> observeFinalization(String runId, TerminalAction action, boolean preinstalled) {
        Run run = require(runId);
        synchronized (run) {
            if (run.acknowledgement != null || run.sealed()) throw new IllegalStateException("Run already owned");
            if (action != null && store == null) throw new IllegalStateException("Terminal action requires durable storage");
            run.preinstalled = preinstalled;
            run.terminalAction = action;
            run.acknowledgement = new CompletableFuture<>();
            return run.acknowledgement.minimalCompletionStage();
        }
    }

    /** Recheck a stop that raced the source factory, before admitting any service work. */
    boolean mayStart(String runId, OrchestrationRun execution) {
        Run run = require(runId);
        boolean byUser;
        synchronized (run) {
            if (!run.stopping && !run.sealed() && run.failure == null) return true;
            byUser = run.stoppedByUser;
        }
        if (byUser) execution.markStoppedByUser();
        execution.cancel();
        return false;
    }

    enum Outcome {
        COMPLETED("success"), WAITING_INPUT("waiting_input"), FAILED("failed"), CANCELLED("cancelled"), UNKNOWN("unknown");

        final String auditStatus;
        Outcome(String auditStatus) { this.auditStatus = auditStatus; }

        static Outcome of(OrchestrationRun execution) {
            if (execution == null) return COMPLETED;
            if (execution.isFailed()) return FAILED;
            if (execution.isCancelled()) return CANCELLED;
            return execution.isWaitingInput() ? WAITING_INPUT : COMPLETED;
        }
    }

    /** Arbitrate stop before writing the message, without holding the run monitor during storage. */
    Outcome sealOutcome(String runId) {
        return require(runId).sealOutcome();
    }

    /** Freeze the service-owned write; the store invokes it only for an uncommitted attempt. */
    void stageDelegatedMessage(String runId, Supplier<Long> writeMessage) {
        Run run = require(runId);
        if (store == null) {
            bindAssistantMessage(runId, writeMessage.get());
            return;
        }
        synchronized (run) {
            if ((!run.preinstalled && run.terminalAction == null)
                    || run.outcome == null || run.quiesced() || run.delegatedMessage != null
                    || run.assistantMessageId != null) throw new IllegalStateException("Invalid delegated message owner");
            run.delegatedMessage = Objects.requireNonNull(writeMessage);
        }
    }

    /** A sealed writer binds the ID into its terminal generation, without an intermediate save. */
    public void bindAssistantMessage(String runId, Long messageId) {
        Run run = require(runId);
        synchronized (run) {
            if (run.quiesced() || run.delegatedMessage != null || messageId == null) {
                throw new IllegalStateException("Cannot bind assistant message");
            }
            if (run.assistantMessageId != null && !run.assistantMessageId.equals(messageId))
                throw new IllegalStateException("Assistant message already bound");
            run.assistantMessageId = messageId;
            run.markDirty();
            if (run.sealed()) return;
        }
        run.persist(WriteMode.REQUIRED);
    }

    public Snapshot start(String sessionId, Flux<AgentEvent> source, CompletableFuture<Void> finalized,
                          Supplier<OrchestrationRun> lifetime) {
        return start(sessionId, source, finalized, lifetime, ignored -> {});
    }

    /** Registration callback runs before source subscription, allowing service-owned message correlation. */
    public Snapshot start(String sessionId, Flux<AgentEvent> source, CompletableFuture<Void> finalized,
                          Supplier<OrchestrationRun> lifetime, Consumer<String> registered) {
        return start(sessionId, source, finalized, lifetime, registered, null);
    }

    /** Top-level runs carry the settings an old-client steer request must inherit. */
    public Snapshot start(String sessionId, Flux<AgentEvent> source, CompletableFuture<Void> finalized,
                          Supplier<OrchestrationRun> lifetime, Consumer<String> registered,
                          DeliverySettings deliverySettings) {
        return start(sessionId, source, finalized, lifetime, registered, deliverySettings, null, null);
    }

    /** Register durable ownership in the snapshot transaction, then install runtime state after commit. */
    public Snapshot startAdmitted(String sessionId, Flux<AgentEvent> source, CompletableFuture<Void> finalized,
                                  Supplier<OrchestrationRun> lifetime, Consumer<String> register,
                                  DeliverySettings settings, Consumer<String> registered) {
        Objects.requireNonNull(register);
        Objects.requireNonNull(registered);
        return start(sessionId, source, finalized, lifetime, registered, settings, null, id -> {
            register.accept(id);
            return true;
        });
    }

    Snapshot startContinuation(AiChatContinuationService.Row claim, Flux<AgentEvent> source,
                               CompletableFuture<Void> finalized,
                               Supplier<OrchestrationRun> lifetime, Consumer<String> registered,
                               DeliverySettings deliverySettings, Predicate<String> bindSuccessor) {
        return start(claim.sessionId(), source, finalized, lifetime, registered, deliverySettings,
                claim.id(), Objects.requireNonNull(bindSuccessor));
    }

    private Snapshot start(String sessionId, Flux<AgentEvent> source, CompletableFuture<Void> finalized,
                           Supplier<OrchestrationRun> lifetime, Consumer<String> registered,
                           DeliverySettings deliverySettings, String continuationId, Predicate<String> register) {
        Run run = new Run(sessionId, lifetime, deliverySettings);
        reserve(run);
        try {
            if (!admit(run, continuationId, register)) {
                if (continuationId != null) return null;
                throw new IllegalStateException("Chat run admission was not committed");
            }
            publish(run);
            try { registered.accept(run.id); }
            catch (RuntimeException | Error error) {
                run.abortBeforeSubscription(register == null ? "FAILED" : "INTERRUPTED", finalized);
                throw error;
            }
        } finally {
            synchronized (this) {
                if (!orphans.containsKey(sessionId)) admissions.remove(sessionId, run.id);
            }
        }
        // A finalizer racing a rejected submission must not certify an unstarted run.
        // Either the task starting or a successful schedule return proves acceptance.
        var accepted = new CompletableFuture<Void>();
        finalized.whenComplete((ignored, error) -> {
            // Parent cancellation can settle a child during registration. The admitting caller
            // must still be able to observe its receipt timeout if storage subsequently stalls.
            boolean deferWrite = run.acknowledgement != null && !accepted.isDone();
            accepted.thenRun(() -> run.serviceFinalized(error, deferWrite));
        });
        // Keep queued admission owned by this task. Cancelling a subscribeOn task can prevent
        // the service finalizer from ever being installed, leaving finalized unresolved.
        try {
            scheduleSubscription(() -> {
                accepted.complete(null);
                if (!accepted.isCompletedExceptionally()) subscribe(run, source, finalized, lifetime);
            });
            accepted.complete(null);
        } catch (RuntimeException | Error failure) {
            if (accepted.completeExceptionally(failure)) run.abortBeforeSubscription("INTERRUPTED", finalized);
            throw failure;
        }
        return run.snapshot();
    }

    void scheduleSubscription(Runnable task) {
        Schedulers.boundedElastic().schedule(task);
    }

    /** Raised exclusively before the store is entered. Session preparation may already have occurred. */
    static final class ReservationUnavailable extends BusinessException {
        private ReservationUnavailable(int code, String message) { super(code, message); }
    }

    private synchronized void reserve(Run run) {
        if (admissions.containsKey(run.sessionId) || runs.values().stream().anyMatch(
                r -> r.sessionId.equals(run.sessionId) && r.sealed() && !r.finished)) {
            throw new ReservationUnavailable(409, "Session already has a run starting or finalizing");
        }
        // Published runs remain reserved through registration, but count only once.
        long pending = admissions.values().stream().filter(id -> !runs.containsKey(id)).count();
        if (runs.size() + pending >= MAX_RUNS) {
            String candidate = runs.values().stream()
                    .filter(r -> r.finished && (store == null || !r.dirty)
                            && !r.id.equals(admissions.get(r.sessionId)))
                    .map(r -> r.id).findFirst().orElseThrow(() ->
                            new ReservationUnavailable(429, "Chat run capacity reached"));
            runs.remove(candidate);
        }
        admissions.put(run.sessionId, run.id);
    }

    private boolean admit(Run run, String continuationId, Predicate<String> register) {
        if (store == null) {
            if (continuationId != null) throw new IllegalStateException("Continuation admission requires durable storage");
            return register == null || register.test(run.id); // Process-local legacy tests only.
        }
        try {
            if (register == null) {
                run.persist(WriteMode.REQUIRED);
            } else {
                if (!store.admit(run.durableRecord(), () -> register.test(run.id))) return false;
                run.dirty = false;
            }
            return true;
        } catch (RuntimeException | Error failure) {
            // A lost acknowledgement is indistinguishable from a rollback. Fence only the
            // exact row, if present. ChatTurnService.reconcile consumes that durable fact.
            try { store.interruptAdmission(continuationId, run.id); }
            catch (RuntimeException cleanupFailure) {
                synchronized (this) {
                    orphans.put(run.sessionId, new Orphan(run.sessionId, run.id, continuationId, new AtomicBoolean()));
                }
                if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private synchronized void publish(Run run) {
        runs.put(run.id, run);
        LatestWatch watch = latestWatches.get(run.sessionId);
        if (watch != null) watch.published = run;
        if (run.draftReceipt()) {
            recentDeliverySettings.computeIfPresent(run.sessionId, (key, recent) -> new RecentDeliverySettings(
                    new DeliverySource(recent.source().runId(), recent.source().settings(), run.id), recent.recordedAtNanos()));
        } else if (run.deliverySettings != null) {
            recentDeliverySettings.put(run.sessionId,
                    new RecentDeliverySettings(new DeliverySource(run.id, run.deliverySettings), System.nanoTime()));
        } else {
            recentDeliverySettings.remove(run.sessionId);
        }
    }

    private void subscribe(Run run, Flux<AgentEvent> source, CompletableFuture<Void> finalized,
                           Supplier<OrchestrationRun> lifetime) {
        boolean earlyCancelled = false;
        synchronized (run) {
            if (finalized.isDone() || run.stopping || run.sealed() || run.failure != null) {
                run.sourceSettled = true;
                earlyCancelled = true;
            }
        }
        if (earlyCancelled) {
            run.notifyWakeup();
            // Ordinary and resumed sources install their lifetime only on subscription.
            // A pre-installed owner may still be saving the cancelled child and its audit.
            if (!run.preinstalled && lifetime.get() == null) finalized.complete(null);
            return;
        }
        Disposable subscription = source.subscribe(run::append, run::failed, () -> {
            synchronized (run) { run.sourceSettled = true; }
            run.notifyWakeup();
        });
        boolean cancel;
        synchronized (run) {
            run.execution = subscription;
            cancel = run.stopping || run.sealed() || run.failure != null;
        }
        if (cancel) {
            OrchestrationRun execution = lifetime.get();
            if (execution != null && !run.sealed()) execution.cancel();
            subscription.dispose();
            synchronized (run) { run.sourceSettled = true; }
            run.notifyWakeup();
        }
    }

    public synchronized boolean isActive(String runId) {
        Run run = runs.get(runId);
        return run != null && !run.finished;
    }

    synchronized boolean isDraftReceipt(String runId) {
        Run run = runs.get(runId);
        return run != null && run.draftReceipt();
    }

    /** True only while the top-level run can still consume a steer at its next model call. */
    public boolean acceptsSteer(String sessionId) {
        Run run = activeRun(sessionId);
        if (run == null) return false;
        synchronized (run) {
            return !run.finished && run.deliveryState == DeliveryState.OPEN;
        }
    }

    /**
     * Atomically closes steer admission once. Callers hold the session row lock in the
     * same transaction that claims the remaining steer rows.
     */
    public boolean tryBeginClosing(String sessionId) {
        Run run = activeRun(sessionId);
        if (run == null) return false;
        synchronized (run) {
            if (run.finished || run.deliveryState != DeliveryState.OPEN) return false;
            run.deliveryState = DeliveryState.CLOSING;
            return true;
        }
    }

    public DeliverySettings deliverySettings(String sessionId) {
        var source = deliverySource(sessionId);
        return source == null ? null : source.settings();
    }

    public DeliverySettings deliverySettings(String sessionId, String expectedRunId) {
        if (sessionId == null || sessionId.isBlank() || expectedRunId == null || expectedRunId.isBlank()) return null;
        var source = deliverySource(sessionId);
        return source != null && expectedRunId.equals(source.runId()) ? source.settings() : null;
    }

    /** Retain the actual source run so a later owner check cannot bless another actor's preferences. */
    DeliverySource deliverySource(String sessionId) {
        Run run = activeRun(sessionId);
        if (run != null) {
            synchronized (run) {
                // The live top-level run is authoritative while it can still accept steers.
                if (!run.finished && !run.draftReceipt()) return new DeliverySource(run.id, run.deliverySettings);
            }
        }
        synchronized (this) {
            RecentDeliverySettings recent = recentDeliverySettings.get(sessionId);
            if (recent == null) return null;
            long ttlNanos = Math.max(0L, recentDeliverySettingsTtlMs) * 1_000_000L;
            if (System.nanoTime() - recent.recordedAtNanos() > ttlNanos) {
                recentDeliverySettings.remove(sessionId);
                return null;
            }
            return recent.source();
        }
    }

    public String activeRunId(String sessionId) {
        Run run = activeRun(sessionId);
        return run == null ? null : run.id;
    }

    public synchronized Set<String> activeSessionIds(Set<String> requested) {
        var active = new HashSet<String>();
        for (var run : runs.values()) {
            if (!run.finished && requested.contains(run.sessionId)) active.add(run.sessionId);
        }
        return active;
    }

    private synchronized Run activeRun(String sessionId) {
        Run active = null;
        for (Run run : runs.values()) if (run.sessionId.equals(sessionId) && !run.finished) active = run;
        return active;
    }

    private Run lastRegistered(String sessionId) {
        Run last = null;
        for (Run run : runs.values()) if (run.sessionId.equals(sessionId)) last = run;
        return last;
    }

    public String sessionId(String runId) { return require(runId).sessionId; }
    public Snapshot snapshot(String runId) { return require(runId).snapshot(); }
    /** Terminal run projections keyed by their bound assistant message. */
    public List<Snapshot> finalized(String sessionId, List<Long> assistantMessageIds) {
        if (store == null || assistantMessageIds == null || assistantMessageIds.isEmpty()) return List.of();
        var records = store.finalized(sessionId, assistantMessageIds);
        return records == null ? List.of() : records.stream().map(ChatRunRecord::snapshot).toList();
    }

    // Under the registry monitor. Overlapping readers share publications but not their starting point.
    private LatestRead watchLatest(String sessionId) {
        LatestWatch watch = latestWatches.computeIfAbsent(sessionId, ignored -> new LatestWatch());
        watch.readers++;
        return new LatestRead(sessionId, watch, watch.published);
    }

    private void releaseLatest(LatestRead read) {
        if (--read.watch().readers == 0) latestWatches.remove(read.sessionId());
    }

    public Snapshot latest(String sessionId) {
        Run local;
        LatestRead read;
        synchronized (this) {
            local = activeRun(sessionId);
            if (local == null && store == null) local = lastRegistered(sessionId);
            read = local == null && store != null ? watchLatest(sessionId) : null;
        }
        if (read == null) return local == null ? null : local.snapshot();

        ChatRunRecord persisted;
        try {
            persisted = store.latest(sessionId).orElse(null);
            synchronized (this) {
                local = activeRun(sessionId);
                if (local == null) local = read.publication();
                if (local == null && persisted != null) local = registered(persisted.snapshot().runId());
            }
        } finally {
            synchronized (this) { releaseLatest(read); }
        }
        if (local != null) {
            if (local.waitingForInput()) {
                if (persisted == null || !local.id.equals(persisted.snapshot().runId())) {
                    persisted = store.find(local.id).orElse(null);
                }
                local.applyWaitRepair(persisted);
            }
            return local.snapshot();
        }
        return persisted == null ? null : new Run(persisted).snapshot();
    }

    /** Exclude unfinished and unsuccessful conversations without reading replay payloads. */
    public Set<String> nonIdleSessions(List<String> sessionIds) {
        if (sessionIds.isEmpty()) return Set.of();
        var requested = new LinkedHashSet<>(sessionIds);
        var excluded = new HashSet<String>();
        var reads = new ArrayList<LatestRead>(requested.size());
        synchronized (this) {
            excludeLocal(requested, excluded, List.of());
            if (store == null) return excluded;
            requested.removeAll(excluded);
            if (requested.isEmpty()) return excluded;
            for (String id : requested) reads.add(watchLatest(id));
        }
        try {
            excluded.addAll(store.nonIdleSessions(List.copyOf(requested)));
            synchronized (this) { excludeLocal(requested, excluded, reads); }
        } finally {
            synchronized (this) { reads.forEach(this::releaseLatest); }
        }
        return excluded;
    }

    private void excludeLocal(Set<String> requested, Set<String> excluded, List<LatestRead> reads) {
        var latest = new HashMap<String, Run>();
        for (String id : requested) if (admissions.containsKey(id)) excluded.add(id);
        for (Run run : runs.values()) {
            if (!requested.contains(run.sessionId)) continue;
            if (!run.finished) excluded.add(run.sessionId);
            latest.put(run.sessionId, run);
        }
        // Preserve the newest publication even if capacity pressure already evicted it.
        for (LatestRead read : reads) {
            Run published = read.publication();
            if (published != null) latest.put(read.sessionId(), published);
        }
        latest.forEach((id, run) -> {
            if (!"COMPLETED".equals(run.status)) excluded.add(id);
        });
    }

    /**
     * Event-driven wakeup drains the bounded ring without per-subscriber queues:
     * slow consumers coalesce pending wakeups and never backpressure the execution thread.
     */
    public Flux<Event> events(String runId, long after) {
        return eventsWithWakeup(runId, after, WAKEUP_FALLBACK_INTERVAL, null);
    }

    /** Wakeup-driven drain with optional fallback instrumentation for tests and benchmarks. */
    Flux<Event> eventsWithWakeup(String runId, long after, Duration fallbackInterval, AtomicLong fallbackRecoveries) {
        Run run = require(runId);
        synchronized (run) { run.checkCursor(after); }
        Flux<Long> signals = Flux.<Long>create(sink -> {
            Runnable listener = () -> sink.next(0L);
            run.wakeupListeners.add(listener);
            Disposable fallback = fallbackInterval == null ? null
                    : Schedulers.parallel().schedulePeriodically(
                            () -> sink.next(1L),
                            fallbackInterval.toMillis(),
                            fallbackInterval.toMillis(),
                            TimeUnit.MILLISECONDS);
            sink.onDispose(() -> {
                run.wakeupListeners.remove(listener);
                if (fallback != null) fallback.dispose();
            });
            // Register listener before triggering the initial drain so concurrent writes are never missed.
            sink.next(0L);
        }, FluxSink.OverflowStrategy.LATEST)
                .publishOn(Schedulers.boundedElastic(), 1);
        return drainEvents(run, after, signals, fallbackRecoveries, true);
    }

    /** Explicit poll signals keep delivery/finalization races controllable in isolated tests. */
    Flux<Event> events(String runId, long after, Flux<Long> replayPolls, Flux<Long> terminalPolls) {
        Run run = require(runId);
        synchronized (run) { run.checkCursor(after); }
        return drainEvents(run, after, Flux.merge(replayPolls, terminalPolls), null, false);
    }

    private Flux<Event> drainEvents(Run run, long after, Flux<Long> triggers,
                                    AtomicLong fallbackRecoveries, boolean coalesceLatest) {
        return Flux.defer(() -> {
            long[] cursor = {after};
            // A private sentinel travels through the same serialized drain as events.
            // No independent completion publisher may cancel a partially delivered batch.
            Event drained = new Event(-1, null);
            Flux<Long> boundedTriggers = coalesceLatest
                    ? triggers.onBackpressureLatest()
                    : triggers.onBackpressureDrop();
            return boundedTriggers
                    .concatMap(tick -> {
                        boolean isFallback = tick == 1L;
                        synchronized (run) {
                            run.checkCursor(cursor[0]);
                            long visible = run.visibleSequence();
                            List<Event> batch = run.events.stream()
                                    .filter(e -> e.sequence() > cursor[0] && e.sequence() <= visible).toList();
                            if (isFallback && fallbackRecoveries != null && !batch.isEmpty()) {
                                fallbackRecoveries.incrementAndGet();
                            }
                            return Flux.fromIterable(batch)
                                    .doOnNext(event -> {
                                        synchronized (run) { cursor[0] = event.sequence(); }
                                    })
                                    // concatWith subscribes only after the entire batch has
                                    // drained under downstream demand, including DONE.
                                    .concatWith(Flux.defer(() -> {
                                        synchronized (run) {
                                            boolean done = run.finished && run.sourceSettled && cursor[0] == run.sequence;
                                            if (done && isFallback && fallbackRecoveries != null && batch.isEmpty()) {
                                                fallbackRecoveries.incrementAndGet();
                                            }
                                            return done ? Flux.just(drained) : Flux.empty();
                                        }
                                    }));
                        }
                    }, 1)
                    .takeUntil(event -> event == drained)
                    .filter(event -> event != drained)
                    .concatWith(Flux.defer(() -> {
                        synchronized (run) {
                            return run.sourceFailure == null ? Flux.empty() : Flux.error(run.sourceFailure);
                        }
                    }));
        });
    }

    public void stop(String runId) {
        requestStop(require(runId), true);
    }

    void stopInternally(String runId) {
        Run run = registered(runId);
        if (run != null) requestStop(run, false);
    }

    private void requestStop(Run run, boolean byUser) {
        Disposable subscription;
        synchronized (run) {
            if (run.sealed() || run.stopping || run.failure != null) return;
            run.stopping = true;
            run.stoppedByUser = byUser;
            if (!"FAILED".equals(run.status)) run.status = "STOPPING";
            run.markDirty();
            subscription = run.execution;
        }
        OrchestrationRun execution = run.lifetime.get();
        if (execution != null && byUser) execution.markStoppedByUser();
        // Cancel the server-owned subscription, retaining the existing quiescence finalizer.
        if (subscription != null) {
            subscription.dispose();
            synchronized (run) { run.sourceSettled = true; }
        }
        run.notifyWakeup();
        if (execution != null) execution.cancel();
        if (!run.sealed()) run.persist(byUser ? WriteMode.REQUIRED : WriteMode.CONTROL);
    }

    private Run require(String id) {
        Run run = registered(id);
        if (store != null && (run == null || run.waitingForInput())) {
            var persisted = store.find(id);
            if (run == null) run = registered(id);
            if (run == null) run = persisted.map(Run::new).orElse(null);
            else run.applyWaitRepair(persisted.orElse(null));
        }
        if (run == null) throw new BusinessException(410,
                "Run is unavailable; reload persisted session messages. Never resend to recover.");
        return run;
    }

    private synchronized Run registered(String id) {
        Run run = runs.get(id);
        // A transaction can be visible before its commit acknowledgement. Never restore
        // such a row as a detached, finalized UNKNOWN run or wait on its transaction.
        if (run == null && admissions.containsValue(id)) {
            throw new BusinessException(503, "Chat run admission in progress");
        }
        return run;
    }

    private final class Run {
        final String id;
        final String sessionId;
        final Supplier<OrchestrationRun> lifetime;
        final DeliverySettings deliverySettings;
        final ArrayDeque<Event> events = new ArrayDeque<>();
        final ArrayDeque<Integer> sizes = new ArrayDeque<>();
        final ArrayDeque<JsonNode> presentation = new ArrayDeque<>();
        int presentationBytes;
        String error;
        String errorCode;
        long sequence;
        long doneSequence;
        int bytes;
        String content = "";
        volatile String status = "RUNNING";
        boolean truncated;
        // Seal the decision before service I/O. Quiescence then seals the entire record.
        // Only acknowledgement releases ownership and permits terminal publication.
        volatile Outcome outcome;
        boolean preinstalled;
        TerminalAction terminalAction;
        Supplier<Long> delegatedMessage;
        String terminalResponse = "";
        CompletableFuture<Snapshot> acknowledgement;
        volatile String terminalStatus;
        volatile boolean finished;
        volatile boolean stopping;
        boolean stoppedByUser;
        Disposable execution;
        Throwable failure;
        Throwable sourceFailure;
        volatile boolean dirty = true;
        long dirtyGeneration = 1;
        final ReentrantLock persistLock = new ReentrantLock();
        final AtomicBoolean flushScheduled = new AtomicBoolean();
        boolean sourceSettled;
        Long assistantMessageId;
        DeliveryState deliveryState = DeliveryState.CLOSED;
        final long startedAtMs = System.currentTimeMillis();
        Long firstTokenAtMs;
        long finishedAtMs;
        long toolTimeMs;
        int steps;
        int contentChunks;
        int maxContentChars;
        long lastContentAtNanos;
        long maxContentGapMs;
        final java.util.Map<String, Long> toolStarts = new java.util.HashMap<>();
        final Set<Runnable> wakeupListeners = ConcurrentHashMap.newKeySet();

        boolean quiesced() { return terminalStatus != null; }
        boolean sealed() { return outcome != null || quiesced(); }
        boolean draftReceipt() { return deliverySettings != null && deliverySettings.draftReceipt(); }

        boolean waitingForInput() { return finished && "WAITING_INPUT".equals(status); }

        private boolean repairedWait(ChatRunRecord persisted) {
            return persisted != null && persisted.finished() && id.equals(persisted.snapshot().runId())
                    && sessionId.equals(persisted.snapshot().sessionId())
                    && ("FAILED".equals(persisted.snapshot().status()) || "CANCELLED".equals(persisted.snapshot().status()));
        }

        synchronized void applyWaitRepair(ChatRunRecord persisted) {
            // Repair or configuration withdrawal may close a previously committed wait. A stale
            // concurrent read of WAITING_INPUT must never reverse that durable transition.
            if (waitingForInput() && repairedWait(persisted)) {
                status = terminalStatus = persisted.snapshot().status();
            }
        }

        void markDirty() {
            dirty = true;
            dirtyGeneration++;
        }

        void notifyWakeup() {
            for (Runnable listener : wakeupListeners) {
                try { listener.run(); } catch (RuntimeException ignored) { }
            }
        }

        Run(String sessionId, Supplier<OrchestrationRun> lifetime, DeliverySettings deliverySettings) {
            this.id = UUID.randomUUID().toString();
            this.sessionId = sessionId;
            this.lifetime = lifetime;
            this.deliverySettings = deliverySettings;
            if (!draftReceipt()) deliveryState = DeliveryState.OPEN;
        }

        Run(ChatRunRecord record) {
            Snapshot s = record.snapshot();
            id = s.runId();
            sessionId = s.sessionId();
            lifetime = () -> null;
            deliverySettings = null;
            status = record.finished() ? s.status() : "UNKNOWN";
            sequence = s.latestSequence();
            content = s.content();
            truncated = s.contentTruncated();
            assistantMessageId = s.assistantMessageId();
            errorCode = s.errorCode();
            events.addAll(s.events().stream().filter(e -> e.sequence() > 0).toList());
            presentation.addAll(s.presentationEvents());
            error = s.error();
            terminalStatus = status; // A DB read is never an execution owner.
            finished = record.finished();
            if (!finished) failure = new BusinessException(503, "Chat run has no local execution owner");
            sourceSettled = true;
            dirty = false;
        }

        void append(AgentEvent event) {
            boolean needsSyncPersist = false;
            synchronized (this) {
                if (sealed() || failure != null) return;
                if (event.getType() == AgentEvent.Type.CONTENT && event.getContent() != null
                        && !event.getContent().isEmpty()) {
                    long nowMs = System.currentTimeMillis();
                    long nowNanos = System.nanoTime();
                    if (firstTokenAtMs == null) firstTokenAtMs = nowMs;
                    if (lastContentAtNanos != 0L) {
                        long gapMs = TimeUnit.NANOSECONDS.toMillis(nowNanos - lastContentAtNanos);
                        if (gapMs > maxContentGapMs) maxContentGapMs = gapMs;
                    }
                    lastContentAtNanos = nowNanos;
                    contentChunks++;
                    int chars = event.getContent().length();
                    if (chars > maxContentChars) maxContentChars = chars;
                }
                if (event.getType() == AgentEvent.Type.ITERATION_START) steps++;
                String toolKey = event.getCallId() != null ? event.getCallId() : event.getToolName();
                if (event.getType() == AgentEvent.Type.TOOL_CALL && toolKey != null) {
                    toolStarts.put(toolKey, System.currentTimeMillis());
                } else if (event.getType() == AgentEvent.Type.TOOL_RESULT && toolKey != null) {
                    Long start = toolStarts.remove(toolKey);
                    if (start != null) toolTimeMs += Math.max(0, System.currentTimeMillis() - start);
                }
                // Steers contain either the original human input or a prefiltered report body.
                // Filter the sealed assistant segment independently.
                JsonNode frozen;
                if (event.getType() == AgentEvent.Type.STEER_APPLIED) {
                    frozen = json.valueToTree(json.convertValue(event, Object.class));
                } else if (event.getType() == AgentEvent.Type.STEER_ADMITTED) {
                    var node = (com.fasterxml.jackson.databind.node.ObjectNode)
                            json.valueToTree(json.convertValue(event, Object.class));
                    if (node.has("content") && node.get("content").isTextual()) {
                        node.put("content", filter.filter(node.get("content").asText()));
                    }
                    if (node.has("segments") && node.get("segments").isArray()) {
                        node.set("segments", json.valueToTree(filter.filterJson(
                                json.convertValue(event.getSegments(), Object.class))));
                    }
                    frozen = node;
                } else {
                    frozen = json.valueToTree(filter.filterJson(json.convertValue(event, Object.class)));
                }
                int size = frozen.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                long next = ++sequence;
                // DONE is a terminal delivery signal. Do not expose it on a stream or
                // recovery cursor that might still be interrupted by a process restart.
                if (store != null && doneSequence == 0 && event.getType() == AgentEvent.Type.DONE) {
                    doneSequence = next;
                }
                if (event.getType() == AgentEvent.Type.STEER_ADMITTED) {
                    // Pre-steer assistant output is now durable in ai_chat_message; keep run.content
                    // scoped strictly to the unsealed post-steer assistant tail.
                    content = "";
                    truncated = false;
                }
                if (event.getType() == AgentEvent.Type.ERROR) {
                    status = "FAILED";
                    errorCode = frozen.path("errorCode").textValue();
                    error = frozen.path("content").textValue();
                }
                if ((event.getType() == AgentEvent.Type.CONTENT || event.getType() == AgentEvent.Type.PLAN_SUMMARY)
                        && event.getContent() != null) {
                    String text = frozen.path("content").asText("");
                    int remaining = MAX_CONTENT - content.length();
                    content += text.substring(0, Math.min(remaining, text.length()));
                    truncated |= text.length() > remaining;
                }
                if (event.getType() != AgentEvent.Type.CONTENT && event.getType() != AgentEvent.Type.DONE) {
                    JsonNode display = frozen.deepCopy();
                    var displayObject = (com.fasterxml.jackson.databind.node.ObjectNode) display;
                    if (event.getType() == AgentEvent.Type.PLAN_SUMMARY) displayObject.remove("content");
                    if (event.getType() == AgentEvent.Type.TOOL_CALL
                            || event.getType() == AgentEvent.Type.FACTS
                            || event.getType() == AgentEvent.Type.PLATFORM_OPERATION_CONFIRMATION) {
                        displayObject.put("replyTextOffset", content.length());
                    }
                    String displayType = display.path("type").asText();
                    Set<String> diagnostics = Set.of("THINKING", "MODEL_REASONING", "ITERATION_START", "SUBTASK_PROGRESS", "REFLECTION");
                    // Replace superseded singleton state before applying the display budget.
                    Set<String> singletonTypes = Set.of("PLAN", "STEP_START", "REVIEW_COMPLETE", "ERROR", "MODEL_REASONING");
                    Set<String> sealedSegmentTypes = Set.of("TOOL_CALL", "TOOL_RESULT", "FACTS", "PLAN_SUMMARY", "PLATFORM_OPERATION_CONFIRMATION");
                    var iterator = presentation.iterator();
                    while (iterator.hasNext()) {
                        JsonNode prior = iterator.next();
                        String priorType = prior.path("type").asText();
                        boolean replaceSingleton = singletonTypes.contains(displayType) && displayType.equals(priorType);
                        boolean pruneSealedTools = "STEER_ADMITTED".equals(displayType) && sealedSegmentTypes.contains(priorType);
                        if (replaceSingleton || pruneSealedTools) {
                            presentationBytes -= prior.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                            iterator.remove();
                        }
                    }
                    int displaySize = display.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                    boolean keep = displaySize <= MAX_BYTES;
                    // Token/thinking traffic must not evict the current plan, approval or tool state.
                    while (keep && !presentation.isEmpty() && (presentation.size() >= MAX_EVENTS || presentationBytes + displaySize > MAX_BYTES)) {
                        JsonNode candidate = presentation.stream().filter(e -> diagnostics.contains(e.path("type").asText()))
                                .findFirst().orElse(null);
                        if (candidate == null && diagnostics.contains(displayType)) { keep = false; break; }
                        if (candidate == null) candidate = presentation.getFirst();
                        presentation.remove(candidate);
                        presentationBytes -= candidate.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                    }
                    if (keep) { presentation.addLast(display); presentationBytes += displaySize; }
                }
                while (!events.isEmpty() && (events.size() >= MAX_EVENTS || bytes + size > MAX_BYTES)) {
                    events.removeFirst();
                    bytes -= sizes.removeFirst();
                }
                // Oversized events advance the watermark and force a snapshot reset; never silently skip.
                if (size <= MAX_BYTES) {
                    events.addLast(new Event(next, frozen));
                    sizes.addLast(size);
                    bytes += size;
                }
                markDirty();
                needsSyncPersist = event.getType() != AgentEvent.Type.CONTENT && event.getType() != AgentEvent.Type.THINKING;
            }
            if (needsSyncPersist) persist(WriteMode.CONTROL);
            notifyWakeup();
        }

        Outcome sealOutcome() {
            if (outcome != null) return outcome;
            // Never nest the orchestration and registry run monitors.
            Outcome execution = Outcome.of(lifetime.get());
            synchronized (this) {
                if (outcome == null) {
                    outcome = "UNKNOWN".equals(status) || execution == Outcome.UNKNOWN ? Outcome.UNKNOWN
                            : execution == Outcome.FAILED || "FAILED".equals(status) ? Outcome.FAILED
                            : stopping ? Outcome.CANCELLED : execution;
                    deliveryState = DeliveryState.CLOSED;
                }
                return outcome;
            }
        }

        void serviceFinalized(Throwable error, boolean deferWrite) {
            Outcome terminal = sealOutcome();
            if (error != null && terminal != Outcome.UNKNOWN) terminal = Outcome.FAILED;
            if (terminal == Outcome.UNKNOWN) terminalAction = null;
            OrchestrationRun execution = lifetime.get();
            // The display projection can be truncated or differ from the response. Freeze the
            // latter once, outside the persistence lock, so every attempt records the same body.
            if (terminalAction != null && execution != null) terminalResponse = execution.response();
            if (continuations != null && execution != null
                    && (terminal == Outcome.UNKNOWN || terminal == Outcome.CANCELLED || terminal == Outcome.FAILED
                        || execution.isWaitingInput() && delegatedMessage != null)) {
                // A stop or failed message/audit can supersede a wait the engine already published.
                TerminalAction report = terminalAction;
                terminalAction = (snapshot, response) -> {
                    Runnable resolve = continuations.closeFailedWait(sessionId, id);
                    Runnable wake = report == null ? null : report.record(snapshot, response);
                    if (resolve == null) return wake;
                    return () -> {
                        resolve.run();
                        if (wake != null) wake.run();
                    };
                };
            }
            end(terminal.name(), deferWrite);
        }

        void end(String terminal, boolean deferWrite) {
            synchronized (this) {
                if (quiesced()) return;
                terminalStatus = "UNKNOWN".equals(status) || "UNKNOWN".equals(terminal) ? "UNKNOWN"
                        : "FAILED".equals(status) ? status : terminal;
                if ("FAILED".equals(terminalStatus) && error == null && errorCode == null) {
                    errorCode = AgentEvent.Failure.CHAT_RUN_FAILED.name();
                }
                deliveryState = DeliveryState.CLOSED;
                finishedAtMs = System.currentTimeMillis();
                markDirty();
                if (store == null) commitTerminal();
            }
            if (store == null) publishTerminal(status, null);
            else if (deferWrite) submitFlush(flushScheduled, () -> persist(WriteMode.BACKGROUND));
            else persist(WriteMode.CONTROL);
        }

        // Under the run monitor. Only the writer that clears the final dirty generation
        // takes ownership of publication, including a later successful background retry.
        private void commitTerminal() {
            status = terminalStatus;
            terminalAction = null;
            delegatedMessage = null;
            terminalResponse = null;
            dirty = false;
            finished = true;
        }

        private void publishTerminal(String finalStatus, Runnable wake) {
            // Neither the registry, the run monitor nor the write lock may be held here:
            // listeners take session row locks and may call back into recovery.
            if (acknowledgement != null) acknowledgement.complete(snapshot());
            wakeAfterCommit(id, wake);
            notifyWakeup();
            Long firstTokenDelayMs = firstTokenAtMs == null ? null : firstTokenAtMs - startedAtMs;
            if (contentChunks > 0) {
                log.info("CHAT_STREAM_CADENCE runId={} status={} elapsedMs={} firstTokenMs={} contentChunks={} maxGapMs={} maxChunkChars={}",
                        id, finalStatus, Math.max(0L, finishedAtMs - startedAtMs), firstTokenDelayMs,
                        contentChunks, maxContentGapMs, maxContentChars);
            }
            if (notifications != null) {
                try { notifications.runFinished(sessionId, id, finalStatus); }
                catch (RuntimeException failure) { reportFailure("chat-run-notification", id, failure); }
            }
            if (stats != null) {
                try {
                    OrchestrationRun execution = lifetime.get();
                    Long modelTimeMs = execution == null ? null : execution.modelTimeMs();
                    stats.record(id, sessionId, finalStatus, startedAtMs, finishedAtMs, firstTokenDelayMs,
                            modelTimeMs, toolTimeMs, steps);
                } catch (RuntimeException failure) { reportFailure("chat-run-stats", id, failure); }
            }
            if (eventPublisher != null) {
                try {
                    eventPublisher.publishEvent(new ChatRunEndedEvent(sessionId, id, finalStatus, stoppedByUser,
                            "WAITING_INPUT".equals(finalStatus), draftReceipt()));
                } catch (RuntimeException failure) { reportFailure("chat-run-ended-event", id, failure); }
            }
        }

        void abortBeforeSubscription(String terminal, CompletableFuture<Void> finalized) {
            synchronized (this) { sourceSettled = true; }
            if (!preinstalled) end(terminalAction == null ? terminal : "FAILED", false);
            else finalized.whenComplete((ignored, error) -> serviceFinalized(error, false));
        }

        void failed(Throwable error) {
            boolean needsPersist = false;
            synchronized (this) {
                // Source failure is not quiescence. Keep ownership/capacity and SSE alive until finalized.
                var cause = error instanceof BusinessException business ? business
                        : BusinessException.coded(500, AgentEvent.Failure.CHAT_RUN_FAILED.name());
                sourceFailure = cause;
                sourceSettled = true;
                if (!sealed() && failure == null) {
                    status = "FAILED";
                    this.error = null;
                    this.errorCode = cause.getErrorCode() != null ? cause.getErrorCode() : AgentEvent.Failure.CHAT_RUN_FAILED.name();
                    markDirty();
                    needsPersist = true;
                }
            }
            if (needsPersist) persist(WriteMode.CONTROL);
            notifyWakeup();
        }

        private void reportFailure(String stage, String runId, Throwable failure) {
            log.warn("AI run side effect failed: stage={} run={} exceptionClass={}",
                    stage, runId, failure.getClass().getSimpleName());
            if (metrics != null) {
                metrics.counter("easyshell.ai.run.side-effect.failures", "stage", stage).increment();
            }
        }

        synchronized Snapshot snapshot() {
            long visible = visibleSequence();
            return new Snapshot(id, sessionId, status, Math.min(oldest(), visible + 1), visible, content, truncated,
                    eventsThrough(visible), store == null ? "PROCESS_LOCAL" : "PERSISTENT", assistantMessageId,
                    finished, List.copyOf(presentation), error, errorCode);
        }

        long visibleSequence() { return !finished && doneSequence != 0 ? doneSequence - 1 : sequence; }

        private List<Event> eventsThrough(long visible) {
            return visible == sequence ? List.copyOf(events)
                    : events.stream().takeWhile(event -> event.sequence() <= visible).toList();
        }

        void persist(WriteMode mode) {
            if (store == null) return;
            // Serialize DB writes per run without holding the run monitor so slow DB I/O
            // never blocks live token ingress (append) or SSE event drains.
            if (mode == WriteMode.BACKGROUND) {
                if (!persistLock.tryLock()) return;
            } else {
                persistLock.lock();
            }
            RuntimeException unavailable = null;
            SavedGeneration committed = null;
            try {
                ChatRunRecord record;
                long capturedGeneration;
                synchronized (this) {
                    if (!dirty || sealed() && !quiesced()) return;
                    capturedGeneration = dirtyGeneration;
                    record = durableRecord();
                }
                SavedGeneration saved;
                try {
                    saved = saveGeneration(record);
                } catch (DelegatedAuditRejected rejected) {
                    // The writer threw before the terminal transaction could commit. Keep its
                    // unaudited message rolled back and persist only the failure and handoff.
                    reportFailure("chat-child-audit", id, rejected.getCause());
                    synchronized (this) {
                        if (!"UNKNOWN".equals(terminalStatus)) terminalStatus = "FAILED";
                        error = null;
                        errorCode = AgentEvent.Failure.CHILD_RESPONSE_AUDIT_FAILED.name();
                        delegatedMessage = null;
                        record = durableRecord();
                    }
                    saved = saveGeneration(record);
                }
                synchronized (this) {
                    if (dirtyGeneration == capturedGeneration) {
                        if (record.finished()) {
                            terminalStatus = saved.status();
                            assistantMessageId = saved.messageId();
                            commitTerminal();
                            committed = saved;
                        } else dirty = false;
                    }
                }
            } catch (RuntimeException error) {
                if (mode == WriteMode.REQUIRED) throw error;
                unavailable = error;
                synchronized (this) {
                    // Record the failure before another writer can commit. Never overwrite a
                    // finalizer's terminal result; its dirty generation can be retried.
                    if (!sealed()) {
                        failure = new BusinessException(503, "Chat recovery storage unavailable");
                        status = "UNKNOWN";
                        // Cancellation can race a late source signal or stop. None can prove the outcome.
                        deliveryState = DeliveryState.CLOSED;
                        markDirty();
                    }
                }
            } finally {
                persistLock.unlock();
            }
            if (committed != null) publishTerminal(committed.status(), committed.wake());
            // Cancellation may itself invoke the finalizer and write another generation.
            if (unavailable != null) storageFailed(unavailable);
        }

        private record SavedGeneration(String status, Long messageId, Runnable wake) {}

        private SavedGeneration saveGeneration(ChatRunRecord record) {
            String terminal = record.snapshot().status();
            try {
                Long messageId = record.snapshot().assistantMessageId();
                boolean recordOutcome = terminalAction != null && !"WAITING_INPUT".equals(terminal);
                if (record.finished() && (recordOutcome || delegatedMessage != null)) {
                    // A rolled-back attempt must not leak its outbox ID or wakeup into a retry.
                    var wake = new java.util.concurrent.atomic.AtomicReference<Runnable>();
                    Runnable action = () -> {
                        if (recordOutcome) wake.set(terminalAction.record(record.snapshot(), terminalResponse));
                    };
                    if (delegatedMessage == null) store.saveTerminal(record, action);
                    else messageId = store.saveDelegatedTerminal(record, delegatedMessage, action);
                    return new SavedGeneration(terminal, messageId, wake.get());
                }
                store.save(record);
                return new SavedGeneration(terminal, messageId, null);
            } catch (DelegatedAuditRejected rejected) {
                throw rejected;
            } catch (RuntimeException failure) {
                // A committed wait can be repaired between acknowledgement loss and retry.
                // The immutable row then legitimately differs from this sealed generation.
                if (record.finished() && "WAITING_INPUT".equals(terminal)) {
                    var saved = store.find(id).orElse(null);
                    if (repairedWait(saved)) {
                        return new SavedGeneration(saved.snapshot().status(), saved.snapshot().assistantMessageId(), null);
                    }
                }
                throw failure;
            }
        }

        synchronized ChatRunRecord durableRecord() {
            // Keep the versioned display projection in the existing atomic events JSON envelope.
            // Sequence zero is metadata, never a replay event or a cursor.
            var projection = json.createObjectNode().put("type", "RECOVERY_SNAPSHOT");
            projection.set("presentationEvents", json.valueToTree(presentation));
            if (error != null) projection.put("error", error);
            if (errorCode != null) projection.put("errorCode", errorCode);
            var persistedEvents = new ArrayList<Event>();
            persistedEvents.add(new Event(0, projection));
            long visible = quiesced() ? sequence : visibleSequence();
            persistedEvents.addAll(eventsThrough(visible));
            return new ChatRunRecord(new Snapshot(id, sessionId, quiesced() ? terminalStatus : status,
                    Math.min(oldest(), visible + 1), visible, content,
                    truncated, List.copyOf(persistedEvents), "PERSISTENT", assistantMessageId,
                    quiesced(), List.copyOf(presentation), error, errorCode), quiesced());
        }

        void storageFailed(Throwable error) {
            reportFailure("chat-run-persist", id, error);
            Disposable subscription;
            synchronized (this) {
                if (sealed()) return;
                subscription = execution;
            }
            if (subscription != null) subscription.dispose();
            OrchestrationRun execution = lifetime.get();
            if (execution != null) execution.cancel();
            notifyWakeup();
        }

        long oldest() { return events.isEmpty() ? sequence + 1 : events.getFirst().sequence(); }
        void checkCursor(long cursor) {
            if (failure != null) throw reactor.core.Exceptions.propagate(failure);
            if (cursor < 0 || cursor > visibleSequence()) throw new BusinessException(400, "Invalid event cursor");
            if (cursor < oldest() - 1) throw new BusinessException(409, "Event gap; reload run snapshot and persisted messages");
        }
    }

    static void wakeAfterCommit(String runId, Runnable wake) {
        if (wake == null) return;
        try {
            Schedulers.boundedElastic().schedule(() -> {
                try { wake.run(); }
                catch (RuntimeException failure) {
                    log.warn("Chat terminal wake failed: run={} exceptionClass={}", runId, failure.getClass().getName());
                }
            });
        } catch (RuntimeException failure) {
            // READY continuations and pending reports are also replayed by their durable workers.
            log.warn("Chat terminal wake deferred: run={} exceptionClass={}", runId, failure.getClass().getName());
        }
    }
}
