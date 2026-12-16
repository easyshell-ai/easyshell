package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunStore;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final LinkedHashMap<String, Run> runs = new LinkedHashMap<>();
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
    private ChatRunStatsService stats;
    private MeterRegistry metrics;

    @org.springframework.beans.factory.annotation.Value("${easyshell.chat.run-settings-ttl-ms:600000}")
    private long recentDeliverySettingsTtlMs = 600_000;
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNotifications(ChatNotificationService notifications) { this.notifications = notifications; }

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

    /** CONTENT durability window: 250ms plus scheduler/DB latency; terminal and control facts flush immediately.
     * A crash can lose that trailing content window. Recovery never retries the interrupted execution.
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 250)
    public void flushPending() {
        List<Run> active;
        synchronized (this) { active = List.copyOf(runs.values()); }
        for (Run run : active) {
            try { run.persist(); }
            catch (RuntimeException unavailable) { run.storageFailed(unavailable); }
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
                                   String executionMode, String agentKey, Boolean enableTools) {
        public DeliverySettings {
            targetAgentIds = targetAgentIds == null ? null : java.util.List.copyOf(targetAgentIds);
        }
    }

    record DeliverySource(String runId, DeliverySettings settings) { }
    private record RecentDeliverySettings(DeliverySource source, long recordedAtNanos) { }

    public record Snapshot(String runId, String sessionId, String status, long oldestSequence,
                           long latestSequence, String content, boolean contentTruncated,
                           List<Event> events, String recoveryScope, Long assistantMessageId,
                           boolean finalized, List<JsonNode> presentationEvents, String error) {
        public Snapshot(String runId, String sessionId, String status, long oldestSequence,
                        long latestSequence, String content, boolean contentTruncated,
                        List<Event> events, String recoveryScope, Long assistantMessageId) {
            this(runId, sessionId, status, oldestSequence, latestSequence, content, contentTruncated,
                    events, recoveryScope, assistantMessageId,
                    !Set.of("RUNNING", "STOPPING", "FAILED").contains(status),
                    events.stream().map(Event::event).filter(e -> !e.path("type").asText().equals("CONTENT")
                            && !e.path("type").asText().equals("PLAN_SUMMARY")).toList(),
                    events.stream().map(Event::event).filter(e -> e.path("type").asText().equals("ERROR"))
                            .map(e -> e.path("content").asText()).reduce((a, b) -> b).orElse(null));
        }
        public Snapshot(String runId, String sessionId, String status, long oldestSequence,
                        long latestSequence, String content, boolean contentTruncated,
                        List<Event> events, String recoveryScope) {
            this(runId, sessionId, status, oldestSequence, latestSequence, content, contentTruncated,
                    events, recoveryScope, null);
        }
    }

    /** Bind the server-allocated assistant message ID before execution can persist that message. */
    public void bindAssistantMessage(String runId, Long messageId) {
        Run run;
        synchronized (this) { run = require(runId); }
        synchronized (run) {
            if (run.finished || messageId == null) throw new IllegalStateException("Cannot bind assistant message");
            if (run.assistantMessageId != null && !run.assistantMessageId.equals(messageId))
                throw new IllegalStateException("Assistant message already bound");
            run.assistantMessageId = messageId;
            run.markDirty();
        }
        run.persist();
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

    Snapshot startContinuation(AiChatContinuationService.Row claim, Flux<AgentEvent> source,
                               CompletableFuture<Void> finalized,
                               Supplier<OrchestrationRun> lifetime, Consumer<String> registered,
                               DeliverySettings deliverySettings, Predicate<String> bindSuccessor) {
        return start(claim.sessionId(), source, finalized, lifetime, registered, deliverySettings,
                claim.id(), Objects.requireNonNull(bindSuccessor));
    }

    private Snapshot start(String sessionId, Flux<AgentEvent> source, CompletableFuture<Void> finalized,
                           Supplier<OrchestrationRun> lifetime, Consumer<String> registered,
                           DeliverySettings deliverySettings, String continuationId, Predicate<String> bindSuccessor) {
        Run run;
        synchronized (this) {
            // Never evict an active run. Finished records are the only eviction candidates.
            while (runs.size() >= MAX_RUNS) {
                String candidate = runs.values().stream().filter(r -> r.finished)
                        .map(r -> r.id).findFirst().orElseThrow(() ->
                                new BusinessException(429, "Chat run capacity reached"));
                runs.remove(candidate);
            }
            run = new Run(sessionId, lifetime, deliverySettings);
            // Commit admission before subscribing to anything executable.
            if (bindSuccessor == null) {
                run.persist();
            } else {
                if (store == null) throw new IllegalStateException("Continuation admission requires durable storage");
                try {
                    if (!store.admit(run.durableRecord(), () -> bindSuccessor.test(run.id))) return null;
                    run.dirty = false;
                } catch (RuntimeException failure) {
                    // A lost commit acknowledgement can leave a successor, but no subscription was scheduled.
                    try { store.interruptAdmission(continuationId, run.id); }
                    catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
                    throw failure;
                }
            }
            runs.put(run.id, run);
            if (deliverySettings != null) {
                recentDeliverySettings.put(sessionId,
                        new RecentDeliverySettings(new DeliverySource(run.id, deliverySettings), System.nanoTime()));
            } else {
                recentDeliverySettings.remove(sessionId);
            }
        }
        try { registered.accept(run.id); }
        catch (RuntimeException error) { run.abortBeforeSubscription(); throw error; }
        finalized.whenComplete((ignored, error) -> {
                    OrchestrationRun execution = lifetime.get();
                    run.end(error != null || execution != null && execution.isFailed() ? "FAILED"
                            : run.stopping || execution != null && execution.isCancelled() ? "CANCELLED"
                            : execution != null && execution.isWaitingInput() ? "WAITING_INPUT" : "COMPLETED");
                });
        // Keep queued admission owned by this task. Cancelling a subscribeOn task can prevent
        // the service finalizer from ever being installed, leaving finalized unresolved.
        try {
            Schedulers.boundedElastic().schedule(() -> subscribe(run, source, finalized, lifetime));
        } catch (RuntimeException failure) {
            run.abortBeforeSubscription();
            throw failure;
        }
        return run.snapshot();
    }

    private void subscribe(Run run, Flux<AgentEvent> source, CompletableFuture<Void> finalized,
                           Supplier<OrchestrationRun> lifetime) {
        boolean earlyCancelled = false;
        synchronized (run) {
            if (run.stopping || run.finished) {
                run.sourceSettled = true;
                earlyCancelled = true;
            }
        }
        if (earlyCancelled) {
            run.notifyWakeup();
            finalized.complete(null);
            return;
        }
        Disposable subscription = source.subscribe(run::append, run::failed, () -> {
            synchronized (run) { run.sourceSettled = true; }
            run.notifyWakeup();
        });
        boolean cancel;
        synchronized (run) {
            run.execution = subscription;
            cancel = run.stopping || run.finished || run.failure != null;
        }
        if (cancel) {
            OrchestrationRun execution = lifetime.get();
            if (execution != null) execution.cancel();
            subscription.dispose();
            synchronized (run) { run.sourceSettled = true; }
            run.notifyWakeup();
        }
    }

    public synchronized boolean isActive(String runId) {
        Run run = runs.get(runId);
        return run != null && !run.finished;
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
                if (!run.finished) return new DeliverySource(run.id, run.deliverySettings);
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

    private Run activeRun(String sessionId) {
        synchronized (this) {
            Run active = null;
            for (Run run : runs.values()) if (run.sessionId.equals(sessionId) && !run.finished) active = run;
            return active;
        }
    }


    public synchronized String sessionId(String runId) { return require(runId).sessionId; }
    public synchronized Snapshot snapshot(String runId) { return require(runId).snapshot(); }
    /** Terminal run projections keyed by their bound assistant message. */
    public List<Snapshot> finalized(String sessionId, List<Long> assistantMessageIds) {
        if (store == null || assistantMessageIds == null || assistantMessageIds.isEmpty()) return List.of();
        var records = store.finalized(sessionId, assistantMessageIds);
        return records == null ? List.of() : records.stream().map(ChatRunRecord::snapshot).toList();
    }

    public synchronized Snapshot latest(String sessionId) {
        Run active = null;
        for (Run run : runs.values()) if (run.sessionId.equals(sessionId) && !run.finished) active = run;
        if (active != null) return active.snapshot();
        if (store != null) {
            var persisted = store.latest(sessionId);
            if (persisted.isEmpty()) return null;
            Run local = runs.get(persisted.get().snapshot().runId());
            return local == null ? new Run(persisted.get()).snapshot() : local.snapshot();
        }
        Run latest = null;
        for (Run run : runs.values()) if (run.sessionId.equals(sessionId)) latest = run;
        return latest == null ? null : latest.snapshot();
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
        Run run;
        synchronized (this) { run = require(runId); }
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
        Run run;
        synchronized (this) { run = require(runId); }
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
                            List<Event> batch = run.events.stream().filter(e -> e.sequence() > cursor[0]).toList();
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
        Run run;
        synchronized (this) { run = require(runId); }
        Disposable subscription;
        synchronized (run) {
            if (run.finished) return;
            run.stopping = true;
            if (!"FAILED".equals(run.status)) run.status = "STOPPING";
            run.markDirty();
            subscription = run.execution;
        }
        // Cancel the server-owned subscription, retaining the existing quiescence finalizer.
        if (subscription != null) {
            subscription.dispose();
            synchronized (run) { run.sourceSettled = true; }
        }
        run.notifyWakeup();
        OrchestrationRun execution = run.lifetime.get();
        if (execution != null) {
            execution.markStoppedByUser();
            execution.cancel();
        }
        run.persist();
    }

    private Run require(String id) {
        Run run = runs.get(id);
        if (run == null && store != null) run = store.find(id).map(Run::new).orElse(null);
        if (run == null) throw new BusinessException(410,
                "Run is unavailable; reload persisted session messages. Never resend to recover.");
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
        long sequence;
        int bytes;
        String content = "";
        String status = "RUNNING";
        boolean truncated;
        volatile boolean finished;
        volatile boolean stopping;
        Disposable execution;
        Throwable failure;
        Throwable sourceFailure;
        boolean dirty = true;
        long dirtyGeneration = 1;
        final Object persistLock = new Object();
        boolean sourceSettled;
        Long assistantMessageId;
        DeliveryState deliveryState = DeliveryState.OPEN;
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
            events.addAll(s.events().stream().filter(e -> e.sequence() > 0).toList());
            JsonNode projection = s.events().stream().filter(e -> e.sequence() == 0
                    && e.event().path("type").asText().equals("RECOVERY_SNAPSHOT"))
                    .map(Event::event).findFirst().orElse(null);
            if (projection != null) {
                projection.path("presentationEvents").forEach(presentation::addLast);
                error = projection.path("error").isTextual() ? projection.path("error").asText() : null;
            } else {
                presentation.addAll(s.presentationEvents());
                error = s.error();
            }
            finished = true; // A DB read is never an execution owner.
            sourceSettled = true;
            dirty = false;
        }

        void append(AgentEvent event) {
            boolean needsSyncPersist = false;
            synchronized (this) {
                if (finished) return;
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
                // STEER_APPLIED carries the original user text; STEER_ADMITTED carries original user text
                // in admittedSteers while its sealed assistant content/segments are filtered here.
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
                if (event.getType() == AgentEvent.Type.STEER_ADMITTED) {
                    // Pre-steer assistant output is now durable in ai_chat_message; keep run.content
                    // scoped strictly to the unsealed post-steer assistant tail.
                    content = "";
                    truncated = false;
                }
                if (event.getType() == AgentEvent.Type.ERROR) {
                    status = "FAILED";
                    error = frozen.path("content").asText("AI chat failed");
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
                            || event.getType() == AgentEvent.Type.PLATFORM_OPERATION_CONFIRMATION) {
                        displayObject.put("replyTextOffset", content.length());
                    }
                    String displayType = display.path("type").asText();
                    Set<String> diagnostics = Set.of("THINKING", "MODEL_REASONING", "ITERATION_START", "SUBTASK_PROGRESS", "REFLECTION");
                    // Replace superseded singleton state before applying the display budget.
                    Set<String> singletonTypes = Set.of("PLAN", "STEP_START", "REVIEW_COMPLETE", "ERROR", "MODEL_REASONING");
                    Set<String> sealedSegmentTypes = Set.of("TOOL_CALL", "TOOL_RESULT", "PLAN_SUMMARY", "PLATFORM_OPERATION_CONFIRMATION");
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
            if (needsSyncPersist) persistSafely();
            notifyWakeup();
        }

        void end(String terminal) {
            ChatRunEndedEvent ended = null;
            boolean endedNow = false;
            String finalStatus = null;
            int chunks = 0;
            int maxChars = 0;
            long maxGap = 0;
            Long firstTokenDelayMs = null;
            long totalElapsedMs = 0;
            synchronized (this) {
                if (finished) return;
                endedNow = true;
                status = "FAILED".equals(status) || "UNKNOWN".equals(status) ? status : terminal;
                if ("FAILED".equals(status) && error == null) error = "AI chat failed";
                finished = true;
                deliveryState = DeliveryState.CLOSED;
                finishedAtMs = System.currentTimeMillis();
                finalStatus = status;
                chunks = contentChunks;
                maxChars = maxContentChars;
                maxGap = maxContentGapMs;
                firstTokenDelayMs = firstTokenAtMs == null ? null : firstTokenAtMs - startedAtMs;
                totalElapsedMs = Math.max(0L, finishedAtMs - startedAtMs);
                markDirty();
                if (eventPublisher != null) {
                    ended = new ChatRunEndedEvent(sessionId, id, status, stopping,
                            "WAITING_INPUT".equals(status));
                }
            }
            if (endedNow) {
                persistSafely();
                notifyWakeup();
                if (chunks > 0) {
                    log.info("CHAT_STREAM_CADENCE runId={} status={} elapsedMs={} firstTokenMs={} contentChunks={} maxGapMs={} maxChunkChars={}",
                            id, finalStatus, totalElapsedMs, firstTokenDelayMs, chunks, maxGap, maxChars);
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
            }
            // Publish outside the run monitor: consumers take the session row lock, and steer
            // admission takes the session lock before the run monitor. Publishing inside would
            // invert that order.
            if (ended != null) {
                try { eventPublisher.publishEvent(ended); }
                catch (RuntimeException failure) { reportFailure("chat-run-ended-event", id, failure); }
            }
        }

        void abortBeforeSubscription() {
            synchronized (this) { sourceSettled = true; }
            end("FAILED");
        }

        void failed(Throwable error) {
            boolean needsPersist = false;
            synchronized (this) {
                // Source failure is not quiescence. Keep ownership/capacity and SSE alive until finalized.
                sourceFailure = error instanceof BusinessException ? error
                        : new BusinessException(500, "AI chat failed");
                sourceSettled = true;
                if (!finished) {
                    status = "FAILED";
                    this.error = filter.filter(sourceFailure.getMessage());
                    markDirty();
                    needsPersist = true;
                }
            }
            if (needsPersist) persistSafely();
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
            return new Snapshot(id, sessionId, status, oldest(), sequence, content, truncated,
                    List.copyOf(events), store == null ? "PROCESS_LOCAL" : "PERSISTENT", assistantMessageId,
                    finished, List.copyOf(presentation), error);
        }

        void persist() {
            if (store == null) return;
            // Serialize DB writes per run without holding the run monitor so slow DB I/O
            // never blocks live token ingress (append) or SSE event drains.
            synchronized (persistLock) {
                ChatRunRecord record;
                long capturedGeneration;
                synchronized (this) {
                    if (!dirty) return;
                    capturedGeneration = dirtyGeneration;
                    record = durableRecord();
                }
                store.save(record);
                synchronized (this) {
                    if (dirtyGeneration == capturedGeneration) dirty = false;
                }
            }
        }

        synchronized ChatRunRecord durableRecord() {
            // Keep the versioned display projection in the existing atomic events JSON envelope.
            // Sequence zero is metadata, never a replay event or a cursor.
            var projection = json.createObjectNode().put("type", "RECOVERY_SNAPSHOT");
            projection.set("presentationEvents", json.valueToTree(presentation));
            if (error != null) projection.put("error", error);
            var persistedEvents = new ArrayList<Event>();
            persistedEvents.add(new Event(0, projection));
            persistedEvents.addAll(events);
            return new ChatRunRecord(new Snapshot(id, sessionId, status, oldest(), sequence, content,
                    truncated, List.copyOf(persistedEvents), "PERSISTENT", assistantMessageId,
                    finished, List.copyOf(presentation), error), finished);
        }

        void persistSafely() {
            try { persist(); }
            catch (RuntimeException unavailable) { storageFailed(unavailable); }
        }

        void storageFailed(Throwable error) {
            reportFailure("chat-run-persist", id, error);
            Disposable subscription;
            synchronized (this) {
                failure = new BusinessException(503, "Chat recovery storage unavailable");
                status = "UNKNOWN";
                markDirty();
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
            if (cursor < 0 || cursor > sequence) throw new BusinessException(400, "Invalid event cursor");
            if (cursor < oldest() - 1) throw new BusinessException(409, "Event gap; reload run snapshot and persisted messages");
        }
    }
}
