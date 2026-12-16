package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.knowledge.KnowledgeSource;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.HumanTurnProof;
import com.easyshell.server.ai.service.HumanTurnProof.Proof;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** Only a direct primary submission can spend its one outbound lookup. All other paths are local. */
@Component
public class ExternalKnowledge implements KnowledgeSource {
    private static final long DEADLINE = Duration.ofMillis(3500).toNanos();
    private static final int MAX_ACTIVE = 256;
    private static final Pattern SELECTION = Pattern.compile("[A-Za-z0-9_.-]{1,64}:[1-9][0-9]{0,18}");
    private static final Set<String> FAILURES = Set.of(
            "EXTERNAL_TIMEOUT", "EXTERNAL_CANCELLED", "EXTERNAL_BUSY", "EXTERNAL_NOT_APPROVED",
            "EXTERNAL_DISABLED", "EXTERNAL_VERSION_CONFLICT", "EXTERNAL_UNAVAILABLE", "EXTERNAL_INVALID_RESPONSE",
            "EXTERNAL_RESPONSE_TOO_LARGE", "EXTERNAL_UNSUPPORTED_ENCODING", "EXTERNAL_REDIRECT", "EXTERNAL_HTTP_ERROR",
            "EXTERNAL_AUTH_FAILED", "EXTERNAL_FORBIDDEN", "EXTERNAL_RATE_LIMITED", "EXTERNAL_ADDRESS_DENIED",
            "EXTERNAL_DNS_FAILED", "EXTERNAL_TLS_FAILED", "EXTERNAL_NETWORK_ERROR", "EXTERNAL_INVALID_MAPPING",
            "EXTERNAL_INVALID_SECRET", "EXTERNAL_INVALID_ENDPOINT", "EXTERNAL_INACTIVE", "EXTERNAL_TRANSACTION_ACTIVE");

    private final ConnectorService connectors;
    private final HumanTurnProof proofs;
    private final LongSupplier clock;
    private final ExternalExcerpts excerpts;
    private final Map<String, Attempt> active = new HashMap<>();

    @Autowired
    public ExternalKnowledge(ConnectorService connectors, HumanTurnProof proofs, SensitiveDataFilter sensitive) {
        this(connectors, proofs, sensitive, System::nanoTime);
    }

    ExternalKnowledge(ConnectorService connectors, HumanTurnProof proofs, SensitiveDataFilter sensitive, LongSupplier clock) {
        this.connectors = connectors;
        this.proofs = proofs;
        this.clock = clock;
        this.excerpts = new ExternalExcerpts(clock, sensitive);
    }

    @Override
    public String kind() { return "external"; }

    @Override
    public List<Map<String, Object>> search(Long actor, String query, int limit, String connectorId) {
        throw new BusinessException(403, "EXTERNAL_DIRECT_TURN_REQUIRED");
    }

    @Override
    public boolean permitsReuse(Long actor, String ref, String connectorId) {
        return find(actor, ref, connectorId) != null;
    }

    @Override
    public Map<String, Object> read(Long actor, String ref, String direction, String cursor, String connectorId) {
        if (cursor != null || direction != null && !"CURRENT".equals(direction)) {
            throw new BusinessException(400, "EXTERNAL_INVALID_CURSOR");
        }
        var hit = find(actor, ref, connectorId);
        if (hit == null) throw new BusinessException(410, "EXTERNAL_REFERENCE_UNAVAILABLE");
        var data = new HashMap<>(hit.item().display(hit.selection(), false));
        data.put("status", "HIT");
        data.put("coverage", hit.item().complete() ? "COMPLETE" : "PARTIAL");
        return Map.copyOf(data);
    }

    private record Cached(String selection, ExternalExcerpts.Excerpt item) {}

    private Cached find(Long actor, String ref, String connectorId) {
        String key = ExternalExcerpts.key(ref);
        if (actor == null || actor <= 0 || key == null) return null;
        var page = excerpts.get(key, actor, connectorId);
        if (page == null) return null;
        var item = page.items().stream().filter(hit -> hit.ref().equals(ref)).findFirst().orElse(null);
        if (item == null) return null;
        if (!current(actor, page.selection())) {
            excerpts.remove(key);
            return null;
        }
        return page == excerpts.get(key, actor, connectorId) ? new Cached(page.selection(), item) : null;
    }

    // Keep the spent marker until the primary exits, independent of eviction, expiry and source rotation.
    // It retains neither the original question nor provider text. Never evict a live marker for capacity.
    private record Binding(long actor, String session, String run, String digest, long message,
                           String requested, List<String> terms) {}
    private record Attempt(Binding binding, String key, CompletableFuture<Receipt> result) {}
    private record Target(String selection, String query) {}
    private record Receipt(String selection, boolean hits, boolean partial, String failure) {
        static Receipt failed(String reason) { return new Receipt(null, false, false, reason); }
        static Receipt skipped() { return new Receipt(null, false, false, null); }
    }

    public Map<String, Object> lookup(OrchestratorRequest request) {
        long started = clock.getAsLong();
        var run = request == null ? null : request.getRun();
        String requested = request == null ? null : request.getConnectorId();
        checkCancelled(run);
        if (!eligible(request, run, requested)) return denied(requested, "EXTERNAL_NOT_APPROVED", started);
        Proof proof;
        try {
            proof = proofs.require(request);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException unavailable) {
            checkCancelled(run);
            return denied(requested, "EXTERNAL_NOT_APPROVED", started);
        }
        checkCancelled(run);
        if (!matches(proof, request, run)) return denied(requested, "EXTERNAL_NOT_APPROVED", started);
        var terms = ExternalQuery.terms(proof.question(), requested == null);
        if (terms.isEmpty()) return denied(requested, "EXTERNAL_UNSAFE_QUERY", started);
        var binding = new Binding(proof.actor(), proof.sessionId(), proof.runId(), proof.submissionDigest(),
                proof.messageId(), requested, terms);
        Attempt attempt;
        boolean owner;
        synchronized (active) {
            var existing = active.get(proof.turnId());
            owner = existing == null;
            if (owner && active.size() >= MAX_ACTIVE) return denied(requested, "EXTERNAL_BUSY", started);
            attempt = owner ? new Attempt(binding, "external:" + UUID.randomUUID().toString().replace("-", ""),
                    new CompletableFuture<>()) : existing;
            if (owner) active.put(proof.turnId(), attempt);
        }
        if (!attempt.binding().equals(binding)) return denied(requested, "EXTERNAL_NOT_APPROVED", started);
        if (owner) {
            releaseOnExit(run, proof.turnId(), attempt);
            try {
                attempt.result().complete(fetch(request, run, proof, attempt, started));
            } catch (CancellationException cancelled) {
                attempt.result().cancel(false);
            } catch (RuntimeException failure) {
                attempt.result().complete(Receipt.failed(reason(failure)));
            }
        }
        checkCancelled(run);
        try {
            var receipt = attempt.result().get(DEADLINE - elapsed(started), TimeUnit.NANOSECONDS);
            var result = display(request, run, proof, attempt, receipt, started);
            checkCancelled(run);
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (TimeoutException timeout) {
            checkCancelled(run);
            return summary(List.of(), false, "EXTERNAL_TIMEOUT", started);
        } catch (ExecutionException failure) {
            return summary(List.of(), false, "EXTERNAL_UNAVAILABLE", started);
        }
    }

    private void releaseOnExit(OrchestrationRun run, String turn, Attempt attempt) {
        run.onCancel(() -> {
            attempt.result().cancel(false);
            excerpts.remove(attempt.key());
        });
        run.quiescence().whenComplete((ignored, failure) -> {
            synchronized (active) { active.remove(turn, attempt); }
        });
    }

    private Receipt fetch(OrchestratorRequest request, OrchestrationRun run, Proof proof, Attempt attempt, long started) {
        var binding = attempt.binding();
        boolean automatic = binding.requested() == null;
        Target target = select(binding);
        if (target == null) return automatic ? Receipt.skipped() : Receipt.failed("EXTERNAL_DISABLED");
        var open = new AtomicBoolean(true);
        BooleanSupplier approved = () -> {
            if (open.get() && approved(request, run, proof, binding, target.selection(), started)) return open.get();
            open.set(false);
            return false;
        };
        ConnectorFormat.Page response;
        try {
            if (!approved.getAsBoolean()) return withdrawn(started);
            response = connectors.search(proof.actor(), target.selection(), target.query(), ExternalExcerpts.LIMIT,
                    run, approved);
            checkCancelled(run);
            if (!approved.getAsBoolean()) return withdrawn(started);
        } finally {
            open.set(false);
        }
        if (response == null) return Receipt.failed("EXTERNAL_INVALID_RESPONSE");
        var page = excerpts.project(attempt.key(), proof.actor(), target.selection(), automatic, response);
        if (page.items().isEmpty() && !response.items().isEmpty()) return Receipt.failed("EXTERNAL_UNSAFE_RESPONSE");
        if (elapsed(started) >= DEADLINE) return withdrawn(started);
        if (!page.items().isEmpty() && !run.accept(() -> excerpts.save(attempt.key(), page))) {
            throw new CancellationException();
        }
        return new Receipt(target.selection(), !page.items().isEmpty(), page.partial(), null);
    }

    private Target select(Binding binding) {
        // An explicit selection must not depend on the size or sort order of the automatic candidate set.
        if (binding.requested() != null) {
            return current(binding.actor(), binding.requested())
                    ? new Target(binding.requested(), String.join(" ", binding.terms())) : null;
        }
        List<ConnectorService.Source> sources;
        try {
            sources = connectors.sources(binding.actor());
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException unavailable) {
            return null;
        }
        for (var source : sources.subList(0, Math.min(64, sources.size()))) {
            if (!source.automatic() || source.selection() == null || !SELECTION.matcher(source.selection()).matches()) continue;
            String query = ExternalQuery.matchingQuery(binding.terms(), source.terms());
            if (query != null) return new Target(source.selection(), query);
        }
        return null;
    }

    private Map<String, Object> display(OrchestratorRequest request, OrchestrationRun run, Proof proof,
                                        Attempt attempt, Receipt receipt, long started) {
        if (receipt.failure() != null) return summary(List.of(), false, receipt.failure(), started);
        if (receipt.selection() == null) return Map.of();
        if (!approved(request, run, proof, attempt.binding(), receipt.selection(), started)) {
            excerpts.remove(attempt.key());
            return summary(List.of(), false, withdrawn(started).failure(), started);
        }
        if (!receipt.hits()) return summary(List.of(), receipt.partial(), null, started);
        var page = excerpts.get(attempt.key(), proof.actor(), receipt.selection());
        if (page == null) return summary(List.of(), false, "EXTERNAL_REFERENCE_UNAVAILABLE", started);
        var items = page.items().stream().map(item -> item.display(page.selection(), true)).toList();
        return summary(items, receipt.partial(), null, started);
    }

    private boolean approved(OrchestratorRequest request, OrchestrationRun run, Proof proof, Binding binding,
                             String selection, long started) {
        try {
            return elapsed(started) < DEADLINE && eligible(request, run, binding.requested())
                    && proof.equals(proofs.require(request)) && current(proof.actor(), selection)
                    && eligible(request, run, binding.requested()) && matches(proof, request, run)
                    && elapsed(started) < DEADLINE;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean current(long actor, String selection) {
        try {
            return connectors.current(actor, selection);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean eligible(OrchestratorRequest request, OrchestrationRun run, String requested) {
        return run != null && request.getRun() == run && request.isSiteInteractive() && request.isEnableTools()
                && request.isRetrievalOnly() && !request.isReviewOnly() && request.getIncidentRef() == null
                && request.getResume() == null && request.getExecutionPlan() == null && !request.isPlanConfirmed()
                && request.getDelegationWait() == null && request.getExecutionMode() == ChatExecutionMode.BUILD
                && request.getSelectedSkill() == null && request.getSelectedMcpId() == null
                && request.getSelectedKnowledgeBaseId() == null && request.getKnowledgeContext() == null
                && Objects.equals(requested, request.getConnectorId())
                && (requested == null || SELECTION.matcher(requested).matches())
                && request.getUserMessage() != null && request.getUserMessage().length() <= 256
                && run.executionMode() == ChatExecutionMode.BUILD && !run.requiresParentLink()
                && !run.isFailed() && !run.isWaitingInput() && !run.quiescence().isDone()
                && !run.isStoppedByUser() && !run.isCancelled() && !Thread.currentThread().isInterrupted();
    }

    private static boolean matches(Proof proof, OrchestratorRequest request, OrchestrationRun run) {
        return proof != null && proof.actor() > 0 && Objects.equals(request.getUserId(), proof.actor())
                && proof.sessionId() != null && proof.sessionId().equals(request.getSessionId())
                && proof.sessionId().equals(run.sessionId()) && proof.runId() != null && proof.runId().equals(run.runId())
                && proof.turnId() != null && !proof.turnId().isBlank() && proof.messageId() > 0
                && proof.submissionDigest() != null && !proof.submissionDigest().isBlank()
                && proof.question() != null && proof.question().equals(request.getUserMessage());
    }

    private static void checkCancelled(OrchestrationRun run) {
        if (Thread.currentThread().isInterrupted() || run != null && (run.isCancelled() || run.isStoppedByUser())) {
            throw new CancellationException();
        }
    }

    private static String reason(RuntimeException failure) {
        if (failure instanceof BusinessException ex) {
            String code = ex.getErrorCode() == null ? ex.getMessage() : ex.getErrorCode();
            if (code != null && code.length() <= 64 && FAILURES.contains(code)) return code;
        }
        return "EXTERNAL_UNAVAILABLE";
    }

    private long elapsed(long started) { return clock.getAsLong() - started; }

    private Receipt withdrawn(long started) {
        return Receipt.failed(elapsed(started) >= DEADLINE ? "EXTERNAL_TIMEOUT" : "EXTERNAL_NOT_APPROVED");
    }

    private Map<String, Object> denied(String requested, String reason, long started) {
        return requested == null ? Map.of() : summary(List.of(), false, reason, started);
    }

    private Map<String, Object> summary(List<Map<String, Object>> items, boolean partial, String reason, long started) {
        long ms = TimeUnit.NANOSECONDS.toMillis(elapsed(started));
        String coverage = reason != null ? "UNAVAILABLE" : partial ? "PARTIAL" : "COMPLETE";
        String status = !items.isEmpty() ? "HIT" : partial || reason != null ? "UNAVAILABLE" : "NO_MATCH";
        var result = new HashMap<String, Object>();
        result.put("status", status);
        result.put("coverage", coverage);
        result.put("elapsedMs", ms);
        if (reason != null) result.put("reason", reason);
        var source = new HashMap<>(result);
        source.put("source", kind());
        result.put("sources", List.of(Map.copyOf(source)));
        result.put("items", items);
        return Map.copyOf(result);
    }
}
