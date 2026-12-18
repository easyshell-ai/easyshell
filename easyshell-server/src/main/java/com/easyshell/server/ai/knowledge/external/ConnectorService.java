package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Automatic;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Available;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Preview;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Save;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.TrialResult;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.View;
import com.easyshell.server.ai.knowledge.external.ConnectorFormat.Hit;
import com.easyshell.server.ai.knowledge.external.ConnectorFormat.Mapping;
import com.easyshell.server.ai.knowledge.external.ConnectorFormat.Page;
import com.easyshell.server.ai.knowledge.external.ConnectorStore.Config;
import com.easyshell.server.ai.knowledge.external.ConnectorStore.Row;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class ConnectorService {
    public record Source(String selection, String name, List<String> terms, boolean automatic) { }

    private static final Pattern ID = Pattern.compile("[a-f0-9]{32}");
    private static final Pattern SELECTION = Pattern.compile("([a-f0-9]{32}):([1-9][0-9]{0,18})");
    private static final Pattern TERM = Pattern.compile("[\\p{L}0-9]{2,32}");
    // Only these fixed categories may cross into management responses, health history or audit records.
    private static final Set<String> ERRORS = Set.of(
            "EXTERNAL_ATTESTATION_REQUIRED", "EXTERNAL_INVALID_DESCRIPTION", "EXTERNAL_INVALID_AUTH",
            "EXTERNAL_INVALID_SECRET", "EXTERNAL_REBIND_REQUIRED", "EXTERNAL_TRIAL_REQUIRED",
            "EXTERNAL_INACTIVE", "EXTERNAL_NOT_FOUND", "EXTERNAL_VERSION_CONFLICT", "EXTERNAL_INVALID_TERMS",
            "EXTERNAL_DISABLED", "EXTERNAL_TRANSACTION_ACTIVE", "EXTERNAL_NOT_APPROVED", "EXTERNAL_CANCELLED",
            "EXTERNAL_INVALID_TYPE", "EXTERNAL_INVALID_DATASET", "EXTERNAL_INVALID_ENDPOINT", "EXTERNAL_INVALID_HEADERS",
            "EXTERNAL_INVALID_MAPPING", "EXTERNAL_INVALID_QUERY", "EXTERNAL_QUERY_TOO_LONG", "EXTERNAL_INVALID_LIMIT",
            "EXTERNAL_INVALID_REQUEST", "EXTERNAL_INVALID_RESPONSE", "EXTERNAL_RESPONSE_TOO_LARGE",
            "EXTERNAL_ADDRESS_DENIED", "EXTERNAL_DNS_FAILED", "EXTERNAL_TLS_FAILED", "EXTERNAL_NETWORK_ERROR",
            "EXTERNAL_AUTH_FAILED", "EXTERNAL_FORBIDDEN", "EXTERNAL_RATE_LIMITED", "EXTERNAL_TIMEOUT",
            "EXTERNAL_REDIRECT", "EXTERNAL_HTTP_ERROR", "EXTERNAL_UNSUPPORTED_ENCODING", "EXTERNAL_BUSY",
            "EXTERNAL_UNAVAILABLE");
    private static final int PREVIEW_LENGTH = 1000;

    private final ConnectorStore store;
    private final ConnectorTransport transport;
    private final CryptoUtils crypto;
    private final ObjectMapper json;
    private final SensitiveDataFilter sensitive;
    private final AuditLogService audit;
    private final TransactionTemplate tx;

    public ConnectorService(ConnectorStore store, ConnectorTransport transport, CryptoUtils crypto,
                            ObjectMapper json, SensitiveDataFilter sensitive, AuditLogService audit,
                            PlatformTransactionManager transactions) {
        this.store = store;
        this.transport = transport;
        this.crypto = crypto;
        this.json = json;
        this.sensitive = sensitive;
        this.audit = audit;
        tx = new TransactionTemplate(transactions);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public List<View> list(long actor) {
        requireActive(actor);
        return store.owned(actor).stream().map(ConnectorService::view).toList();
    }

    public List<Available> available(long actor) {
        requireActive(actor);
        return store.published(actor).stream()
                .map(c -> new Available(c.selection(), c.name(), c.description())).toList();
    }

    public List<Source> sources(long actor) {
        requireActive(actor);
        return store.published(actor).stream()
                .map(c -> new Source(c.selection(), c.name(), c.terms(), c.automatic())).toList();
    }

    /** A temporary provider cooldown must not revoke a previously authorized, local excerpt. */
    public boolean current(long actor, String selection) {
        Selection target = selection(selection);
        if (actor <= 0 || target.id() == null) return false;
        BooleanSupplier check = () -> store.current(actor, target.id(), target.version(), null, Long.MAX_VALUE);
        if (!TransactionSynchronizationManager.isActualTransactionActive()) return check.getAsBoolean();
        return Boolean.TRUE.equals(tx.execute(status -> check.getAsBoolean()));
    }

    public View create(long actor, Save body) {
        String id = UUID.randomUUID().toString().replace("-", "");
        return change(new Event(actor, "CREATE", id, 0), ignored -> {
            Config config = config(body);
            store.insert(id, actor, config, seal(id, actor, 1, config, body.secret()));
        });
    }

    public View update(long actor, String id, Save body) {
        long version = body == null || body.version() == null ? 0 : body.version();
        boolean rotate = body != null && body.secret() != null && !body.secret().isBlank();
        return change(new Event(actor, rotate ? "ROTATE" : "UPDATE", id, version), previous -> {
            Config config = config(body);
            String secret = body.secret();
            if (!"NONE".equals(config.auth()) && !rotate) {
                if (!audience(previous.config()).equals(audience(config))) {
                    throw BusinessException.coded(400, "EXTERNAL_REBIND_REQUIRED");
                }
                secret = open(previous);
            }
            store.replace(previous, config, seal(id, actor, version + 1, config, secret));
        });
    }

    public View enabled(long actor, String id, long version, boolean enabled) {
        return change(new Event(actor, enabled ? "ENABLE" : "DISABLE", id, version), previous -> {
            if (enabled && (previous.enabled() || !previous.attested() || !fresh(previous))) {
                throw BusinessException.coded(409, "EXTERNAL_TRIAL_REQUIRED");
            }
            String sealed;
            try {
                sealed = seal(id, actor, version + 1, previous.config(), open(previous));
            } catch (BusinessException invalid) {
                // Revocation must still succeed after key loss or a corrupted credential.
                if (enabled) throw invalid;
                sealed = null;
            }
            store.state(previous, sealed, enabled, List.of());
        });
    }

    public View automatic(long actor, String id, Automatic body) {
        boolean on = Boolean.TRUE.equals(body.automatic());
        return change(new Event(actor, on ? "AUTOMATIC_ON" : "AUTOMATIC_OFF", id, body.version()), previous -> {
            if (!previous.enabled() || !previous.attested()) throw disabled();
            List<String> terms = terms(body);
            String secret = open(previous);
            if (secret != null && terms.contains(secret.toLowerCase(Locale.ROOT))) throw invalidTerms();
            store.state(previous, seal(id, actor, body.version() + 1, previous.config(), secret), true, terms);
        });
    }

    private View change(Event event, Consumer<Row> mutation) {
        return audited(event, () -> tx.execute(status -> {
            requireActive(event.actor());
            Row previous = "CREATE".equals(event.action()) ? null : owned(event);
            mutation.accept(previous);
            Row saved = store.find(event.id(), false);
            log(event, saved.version(), "OK", 0, "success");
            return view(saved);
        }));
    }

    private void requireActive(long actor) {
        if (!store.active(actor)) throw BusinessException.coded(403, "EXTERNAL_INACTIVE");
    }

    private Row owned(Event event) {
        Row row = event.id() == null ? null : store.find(event.id(), true);
        if (row == null || event.actor() != row.owner()) throw BusinessException.coded(404, "EXTERNAL_NOT_FOUND");
        if (row.version() != event.version()) throw conflict();
        return row;
    }

    private static View view(Row row) {
        Config c = row.config();
        return new View(row.id(), row.version(), c.name(), c.description(), c.type(), c.endpoint(), c.datasetId(),
                c.auth(), row.sealed() != null, c.mapping(), row.enabled(), row.automatic(), row.terms(), fresh(row),
                StorageTime.iso(row.lastTrialAt()), row.latencyMs(), row.failure());
    }

    private static boolean fresh(Row row) {
        var now = StorageTime.now();
        return row.trialPassed() && row.lastTrialAt() != null && !row.lastTrialAt().isAfter(now)
                && row.lastTrialAt().isAfter(now.minusMinutes(30));
    }

    private Config config(Save body) {
        if (body == null || !body.sharedDataset() || !body.modelUse()) {
            throw BusinessException.coded(400, "EXTERNAL_ATTESTATION_REQUIRED");
        }
        String name = body.name() == null ? "" : body.name().strip();
        String description = body.description() == null ? "" : body.description().strip();
        if (name.isEmpty() || name.length() > 80 || description.length() > 500
                || name.codePoints().anyMatch(Character::isISOControl)
                || !name.equals(sensitive.filter(name)) || !description.equals(sensitive.filter(description))) {
            throw BusinessException.coded(400, "EXTERNAL_INVALID_DESCRIPTION");
        }
        if (!("NONE".equals(body.auth()) || "BEARER".equals(body.auth()) || "API_KEY".equals(body.auth()))
                || "DIFY".equals(body.type()) && !"BEARER".equals(body.auth())) {
            throw BusinessException.coded(400, "EXTERNAL_INVALID_AUTH");
        }
        String dataset = body.datasetId() == null || body.datasetId().isBlank() ? null : body.datasetId();
        Config config = new Config(name, description, body.type(), body.endpoint(), dataset, body.auth(), body.mapping());
        endpoint(config);
        ConnectorFormat.validate(config.type(), config.mapping());
        return config;
    }

    private static URI endpoint(Config c) {
        return ConnectorTransport.endpoint(ConnectorFormat.endpoint(c.type(), c.endpoint(), c.datasetId()));
    }

    private static List<String> terms(Automatic body) {
        if (body.automatic() == null) throw invalidTerms();
        if (!body.automatic()) return List.of();
        if (body.terms() == null || body.terms().isEmpty() || body.terms().size() > 16) throw invalidTerms();
        var result = new LinkedHashSet<String>();
        for (String term : body.terms()) {
            String normalized = term == null ? "" : term.strip().toLowerCase(Locale.ROOT);
            if (!TERM.matcher(normalized).matches() || !ExternalQuery.terms(normalized, true).equals(List.of(normalized))
                    || !result.add(normalized)) throw invalidTerms();
        }
        return List.copyOf(result);
    }

    // Static filters can identify the dataset just as surely as a Dify path segment.
    private record Audience(String type, String endpoint, String datasetId, String auth, Map<String, String> constants) { }
    private record Credential(String id, long owner, long version, Audience audience, String value) {
        @Override public String toString() { return "Credential[redacted]"; }
    }

    private static Audience audience(Config config) {
        return new Audience(config.type(), config.endpoint(), config.datasetId(), config.auth(),
                config.mapping() == null ? Map.of() : config.mapping().constants());
    }

    private String seal(String id, long owner, long version, Config config, String value) {
        if ("NONE".equals(config.auth())) {
            if (value != null && !value.isBlank()) throw invalidSecret();
            return null;
        }
        boolean bearer = "BEARER".equals(config.auth());
        if (value == null || value.length() > (bearer ? 2041 : 2048) || value.contains("${")
                || !value.matches(bearer ? "[A-Za-z0-9._~+/-]+=*" : "[!-~]+")
                || echo(config.name(), value) || echo(config.description(), value) || echo(config.endpoint(), value)
                || echo(config.datasetId(), value) || mappingEchoes(config.mapping(), value)) {
            throw invalidSecret();
        }
        try {
            var bound = new Credential(id, owner, version, audience(config), value);
            return crypto.encrypt(json.writeValueAsString(bound));
        } catch (JsonProcessingException | RuntimeException failure) {
            throw invalidSecret();
        }
    }

    private static boolean mappingEchoes(Mapping mapping, String secret) {
        if (mapping == null) return false;
        return Stream.of(mapping.query(), mapping.topK(), mapping.cursor(), mapping.items(), mapping.id(),
                        mapping.revision(), mapping.title(), mapping.content(), mapping.score(), mapping.complete(),
                        mapping.nextCursor()).anyMatch(path -> echo(path, secret))
                || mapping.constants().entrySet().stream().anyMatch(entry ->
                        echo(entry.getKey(), secret) || echo(entry.getValue(), secret));
    }

    private String open(Row row) {
        if ("NONE".equals(row.config().auth()) && row.sealed() == null) return null;
        if (row.sealed() == null || !row.sealed().startsWith("v2:")) throw invalidSecret();
        try {
            Credential bound = json.readValue(crypto.decrypt(row.sealed()), Credential.class);
            if (row.id().equals(bound.id()) && row.owner() == bound.owner() && row.version() == bound.version()
                    && audience(row.config()).equals(bound.audience()) && bound.value() != null) return bound.value();
        } catch (JsonProcessingException | RuntimeException failure) {
            // Crypto and JSON exceptions may include sensitive inputs.
        }
        throw invalidSecret();
    }

    public TrialResult test(long actor, String id, long version) {
        var result = execute(new Event(actor, "TEST", id, version), "connection test", 1, null, () -> true);
        return new TrialResult(result.view(), List.of(), false);
    }

    public TrialResult trial(long actor, String id, long version, String query) {
        var result = execute(new Event(actor, "TRY", id, version), query, 5, null, () -> true);
        Page page = result.page();
        return new TrialResult(result.view(), page.items().stream().map(this::preview).toList(),
                page.truncated() || page.nextCursor() != null);
    }

    private Preview preview(Hit hit) {
        String snippet = sensitive.filter(hit.content());
        if (snippet.length() > PREVIEW_LENGTH) {
            int cut = Character.isHighSurrogate(snippet.charAt(PREVIEW_LENGTH - 1)) ? PREVIEW_LENGTH - 1 : PREVIEW_LENGTH;
            snippet = snippet.substring(0, cut);
        }
        return new Preview(sensitive.filter(hit.title()), snippet, hit.complete() && snippet.equals(hit.content()));
    }

    /** Only ExternalKnowledge supplies the bound human turn, exact selection and live authorization. */
    public Page search(long actor, String selection, String query, int limit, OrchestrationRun run,
                       BooleanSupplier approved) {
        Selection target = selection(selection);
        return execute(new Event(actor, "SEARCH", target.id(), target.version()), query, limit, run, approved).page();
    }

    private record Result(View view, Page page) { }

    private Result execute(Event event, String query, int limit, OrchestrationRun run, BooleanSupplier approved) {
        return audited(event, () -> {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                throw BusinessException.coded(409, "EXTERNAL_TRANSACTION_ACTIVE");
            }
            if (event.search() && run == null) throw denied();
            check(run, approved);
            if (!event.search() && (query == null || query.isBlank() || query.length() > 250)) {
                throw BusinessException.coded(400, "EXTERNAL_INVALID_QUERY");
            }
            Row row = tx.execute(status -> admit(event));
            Long probe = event.search() ? null : row.probe() + 1;
            BooleanSupplier live = () -> !cancelled(run) && approved.getAsBoolean()
                    && store.current(event.actor(), row.id(), row.version(), probe, System.currentTimeMillis());
            Page page;
            try {
                page = exchange(row, query, limit, run, live);
            } catch (RuntimeException failure) {
                BusinessException error = safe(failure);
                if (!"EXTERNAL_CANCELLED".equals(error.getErrorCode()) && !"EXTERNAL_NOT_APPROVED".equals(error.getErrorCode())) {
                    tx.executeWithoutResult(status -> finish(event, probe, error.getErrorCode(), 0));
                }
                throw error;
            }
            View view = tx.execute(status -> finish(event, probe, null, page.items().size()));
            check(run, live);
            return new Result(view, page);
        });
    }

    private Row admit(Event event) {
        requireActive(event.actor());
        if (event.id() == null) throw disabled();
        Row row = event.search() ? store.find(event.id(), false) : owned(event);
        if (row == null || !row.attested() || row.version() != event.version()
                || event.search() && (!row.enabled() || !store.active(row.owner()))) throw disabled();
        if (row.retryAfterMs() > System.currentTimeMillis()) {
            if ("EXTERNAL_RATE_LIMITED".equals(row.failure())) throw BusinessException.coded(429, "EXTERNAL_RATE_LIMITED");
            throw BusinessException.coded(503, "EXTERNAL_UNAVAILABLE");
        }
        if (!event.search()) store.beginProbe(row, event.trial());
        log(event, row.version(), "ADMITTED", 0, "pending");
        return row;
    }

    private Page exchange(Row row, String query, int limit, OrchestrationRun run, BooleanSupplier live) {
        Config c = row.config();
        URI destination = endpoint(c);
        byte[] payload = ConnectorFormat.request(c.type(), c.mapping(), query, limit, null);
        String key = open(row);
        Map<String, String> headers = switch (c.auth()) {
            case "BEARER" -> Map.of("Authorization", "Bearer " + key);
            case "API_KEY" -> Map.of("X-API-Key", key);
            case "NONE" -> Map.of();
            default -> throw invalidSecret();
        };
        check(run, live);
        byte[] bytes = transport.post(destination, headers, payload, run, live);
        check(run, live);
        Page page = ConnectorFormat.parse(c.type(), c.mapping(), bytes, limit);
        // A misconfigured provider may reflect its request headers in any mapped result field.
        if (key != null && (echo(page.nextCursor(), key) || page.items().stream().anyMatch(hit ->
                echo(hit.id(), key) || echo(hit.revision(), key) || echo(hit.title(), key) || echo(hit.content(), key)))) {
            throw BusinessException.coded(502, "EXTERNAL_INVALID_RESPONSE");
        }
        return page;
    }

    private static boolean echo(String field, String secret) {
        return field != null && field.contains(secret);
    }

    /** Lock only for the commit, never while waiting for the provider or invoking the turn guard. */
    private View finish(Event event, Long probe, String failure, int hits) {
        Row current = store.find(event.id(), true);
        if (current == null || !store.current(event.actor(), event.id(), event.version(), probe, Long.MAX_VALUE)) {
            if (failure != null) return null;
            throw event.search() ? disabled() : conflict();
        }
        int failures = failure == null ? 0 : Math.min(3, current.failures() + 1);
        long retryAfter = current.retryAfterMs();
        if ("EXTERNAL_RATE_LIMITED".equals(failure)) {
            retryAfter = Math.max(retryAfter, System.currentTimeMillis() + 60_000);
        } else if (failures >= 3) {
            retryAfter = Math.max(retryAfter, System.currentTimeMillis() + 30_000);
        }
        boolean passed = event.search() ? current.trialPassed() : failure == null && (event.trial() || current.trialPassed());
        store.finish(current, event.elapsedMs(), failure, failures, retryAfter, passed,
                event.trial() ? StorageTime.now() : current.lastTrialAt());
        if (failure != null) return null;
        log(event, event.version(), "OK", hits, "success");
        return event.search() ? null : view(store.find(event.id(), false));
    }

    private static void check(OrchestrationRun run, BooleanSupplier approved) {
        if (cancelled(run)) throw BusinessException.coded(409, "EXTERNAL_CANCELLED");
        if (approved == null || !approved.getAsBoolean()) throw denied();
        if (cancelled(run)) throw BusinessException.coded(409, "EXTERNAL_CANCELLED");
    }

    private static boolean cancelled(OrchestrationRun run) {
        return Thread.currentThread().isInterrupted() || run != null && (run.isCancelled() || run.isStoppedByUser());
    }

    private record Event(long actor, String action, String id, long version, long start, String correlation) {
        Event(long actor, String action, String id, long version) {
            this(actor, action, id != null && ID.matcher(id).matches() ? id : null, version,
                    System.nanoTime(), UUID.randomUUID().toString());
        }

        boolean search() { return "SEARCH".equals(action); }
        boolean trial() { return "TRY".equals(action); }
        long elapsedMs() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
    }

    private record Selection(String id, long version) { }

    /** Syntax only; authorization and the current published revision are checked at lookup. */
    public static boolean validSelection(String value) {
        return selection(value).id() != null;
    }

    private static Selection selection(String selection) {
        var match = SELECTION.matcher(selection == null ? "" : selection);
        if (match.matches()) {
            try {
                return new Selection(match.group(1), Long.parseLong(match.group(2)));
            } catch (NumberFormatException overflow) {
                // Treat an out-of-range revision exactly like any other malformed selection.
            }
        }
        return new Selection(null, 0);
    }

    private <T> T audited(Event event, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (RuntimeException failure) {
            BusinessException error = safe(failure);
            try {
                tx.executeWithoutResult(status -> log(event, event.version(), error.getErrorCode(), 0, "failed"));
            } catch (RuntimeException unavailable) {
                throw BusinessException.coded(503, "EXTERNAL_UNAVAILABLE");
            }
            throw error;
        }
    }

    private void log(Event event, long version, String outcome, int hits, String result) {
        String detail = "operation=" + event.correlation() + " version=" + version + " elapsedMs=" + event.elapsedMs()
                + " hits=" + hits + " outcome=" + outcome;
        audit.logSync(event.actor(), null, "AI_KNOWLEDGE_CONNECTOR_" + event.action(),
                "knowledge_connector", event.id(), detail, null, result);
    }

    private static BusinessException safe(RuntimeException failure) {
        if (failure instanceof CancellationException) return BusinessException.coded(409, "EXTERNAL_CANCELLED");
        if (failure instanceof BusinessException error) {
            if (error.getCode() == 429) return BusinessException.coded(429, "EXTERNAL_RATE_LIMITED");
            if (error.getErrorCode() != null && ERRORS.contains(error.getErrorCode())) {
                return BusinessException.coded(error.getCode(), error.getErrorCode());
            }
        }
        return BusinessException.coded(503, "EXTERNAL_UNAVAILABLE");
    }

    private static BusinessException disabled() { return BusinessException.coded(409, "EXTERNAL_DISABLED"); }
    private static BusinessException denied() { return BusinessException.coded(409, "EXTERNAL_NOT_APPROVED"); }
    private static BusinessException conflict() { return BusinessException.coded(409, "EXTERNAL_VERSION_CONFLICT"); }
    private static BusinessException invalidSecret() { return BusinessException.coded(400, "EXTERNAL_INVALID_SECRET"); }
    private static BusinessException invalidTerms() { return BusinessException.coded(400, "EXTERNAL_INVALID_TERMS"); }
}
