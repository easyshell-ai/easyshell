package com.easyshell.server.service.facts;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

@Service
public class HostFactsService {
    /** Extra time to consume an already timely receipt; never extends receipt eligibility. */
    public static final Duration BATCH_COLLECTION_GRACE = Duration.ofSeconds(15);
    private static final Logger log = LoggerFactory.getLogger(HostFactsService.class);
    private static final List<String> CODES = List.of("OS", "PACKAGES", "SERVICES", "CONTAINERS");
    private static final List<String> CAPACITY_CODES = List.of("OS", "PACKAGES", "SERVICES", "CONTAINERS", HostFactsProbe.CAPACITY);
    private static final TypeReference<Map<String, String>> FACTS_TYPE = new TypeReference<>() {};
    private static final String SOURCE = "host_facts";
    private static final String INTERPRETER = "shell";
    private static final String DEADLINE_EXPIRED = "DEADLINE_EXPIRED";
    private static final String TIMELY_RECEIPT_PENDING = "TIMELY_RECEIPT_PENDING";
    private static final int TIMEOUT_SECONDS = 30;
    private static final int RESULT_WINDOW_SECONDS = 120;
    private static final int SWEEP_LIMIT = 32;
    private static final int READ_BATCH_SIZE = 250;

    private final HostFactsRepository facts;
    private final TaskService tasks;
    private final JobRepository jobs;
    private final TaskTargetSnapshotRepository targets;
    private final AgentRepository agents;
    private final HostIdentityService identities;
    private final HostAclService acl;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final Map<String, Duration> freshness;
    private final TransactionTemplate collection;

    public HostFactsService(HostFactsRepository facts, TaskService tasks, JobRepository jobs,
                            TaskTargetSnapshotRepository targets, AgentRepository agents,
                            HostIdentityService identities, HostAclService acl, LiteUserAccess users,
                            ObjectMapper json, PlatformTransactionManager transactions,
                            @Value("${easyshell.host-facts.os-freshness-seconds:86400}") long osFreshness,
                            @Value("${easyshell.host-facts.packages-freshness-seconds:86400}") long packageFreshness,
                            @Value("${easyshell.host-facts.services-freshness-seconds:3600}") long serviceFreshness,
                            @Value("${easyshell.host-facts.containers-freshness-seconds:3600}") long containerFreshness) {
        this.facts = facts;
        this.tasks = tasks;
        this.jobs = jobs;
        this.targets = targets;
        this.agents = agents;
        this.identities = identities;
        this.acl = acl;
        this.users = users;
        this.json = json;
        this.freshness = Map.of("OS", freshness(osFreshness), "PACKAGES", freshness(packageFreshness),
                 "SERVICES", freshness(serviceFreshness), "CONTAINERS", freshness(containerFreshness),
                 HostFactsProbe.CAPACITY, freshness(osFreshness));
        this.collection = new TransactionTemplate(transactions);
        collection.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        collection.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** The task and its run binding commit together before TaskService sends to the Agent. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public HostFactsView.Run detect(String agentId, Long actor) {
        users.requireActive(actor);
        long expected = acl.activeGeneration(actor, agentId).orElseThrow(HostFactsService::hostNotFound);
        var identity = identities.lock(agentId);
        if (!identity.active() || identity.generation() != expected || !agents.existsById(agentId)
                || !acl.isActiveGeneration(actor, agentId, expected)) {
            throw hostNotFound();
        }
        if (!facts.lockActiveActorNowait(actor)) throw new BusinessException(403, "ACTOR_UNAVAILABLE");
        LocalDateTime started = now();
        var latest = facts.lockLatestRun(agentId, expected);
        var proof = latest == null ? null : facts.proof(latest.id(), false);
        if (protectedByBatch(latest, proof, started)) {
            if (latest.actorId() == actor && latest.awaitingResult()
                    && canShare(latest, proof,
                            new ObservationWindow(instant(latest.startedAt()), instant(latest.deadlineAt())), started, true)) {
                return latest.view();
            }
            throw new BusinessException(409, "RULE_BUSY", "Host facts are in use by a rule refresh");
        }
        return createRun(agentId, expected, actor, started, started.plusSeconds(RESULT_WINDOW_SECONDS)).view();
    }

    /**
     * Join the transaction that persists the batch target's {@code run_id}. A multi-host
     * caller must use READ COMMITTED and hold all sorted identity locks before acquiring the
     * executor account. The receipt always belongs to the original dispatching actor.
     */
    @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
    public BatchProbeRef bindBatchProbe(String agentId, long generation, long actor, Instant batchDeadline) {
        return bindBatchProbe(agentId, generation, actor, batchDeadline, () -> true);
    }

    @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
    public BatchProbeRef bindBatchProbe(String agentId, long generation, long actor, Instant batchDeadline,
                                        BooleanSupplier mayDispatch) {
        return bindBatchProbe(agentId, generation, actor, Instant.now(), batchDeadline, mayDispatch);
    }

    /** An offline target may adopt a suitable run without creating a task or checking connectivity. */
    @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
    public BatchProbeRef bindBatchProbe(String agentId, long generation, long actor, Instant queuedAt,
                                        Instant batchDeadline, BooleanSupplier mayDispatch) {
        return bindBatchProbe(agentId, generation, actor, queuedAt, batchDeadline, mayDispatch, false);
    }

    @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
    public BatchProbeRef bindBatchProbe(String agentId, long generation, long actor, Instant queuedAt,
                                        Instant batchDeadline, BooleanSupplier mayDispatch, boolean needsCapacity) {
        if (!facts.lockCurrentGeneration(agentId, generation) || !agents.existsById(agentId)) {
            throw hostNotFound();
        }
        if (!facts.lockActiveActorNowait(actor)) {
            throw new BusinessException(403, "RULE_EXECUTOR_UNAVAILABLE", "Rule executor is unavailable");
        }
        LocalDateTime started = now();
        LocalDateTime deadline = LocalDateTime.ofInstant(batchDeadline, ZoneId.systemDefault())
                .truncatedTo(ChronoUnit.MICROS);
        if (!deadline.isAfter(started)) throw new BusinessException(409, "FACTS_DEADLINE_EXPIRED");
        var latest = facts.lockLatestRun(agentId, generation);
        var proof = latest == null ? null : facts.proof(latest.id(), false);
        boolean protectedUse = protectedByBatch(latest, proof, started);
        if (latest != null && agentId.equals(latest.agentId())
                && (!needsCapacity || HostFactsProbe.VERSION_V3.equals(latest.version()))
                && canShare(latest, proof, new ObservationWindow(queuedAt, batchDeadline), started, protectedUse)
                && (latest.actorId() == actor || facts.lockActiveActorNowait(latest.actorId()))) {
            return reference(latest);
        }
        if (protectedUse) {
            // This is temporary contention, not a failed target. The caller rolls back and
            // retries without holding identity, actor or its own cluster parent.
            throw new CannotAcquireLockException("Host facts are in use by a rule refresh");
        }
        if (!mayDispatch.getAsBoolean()) return null;
        LocalDateTime defaultDeadline = started.plusSeconds(RESULT_WINDOW_SECONDS);
        return reference(createRun(agentId, generation, actor, started,
                  deadline.isBefore(defaultDeadline) ? deadline : defaultDeadline));
    }

    private boolean protectedByBatch(HostFactsRepository.Run latest, HostFactsRepository.Proof proof, LocalDateTime now) {
        if (latest == null) return false;
        LocalDateTime receivedAt = null;
        if (validBinding(latest, proof) && proof.successful() && proof.timelyResult(latest)) {
            // Protect a timely receipt awaiting collection only while its dispatch actor
            // can still supply it. Once collected, protect the exact recorded evidence.
            boolean acquired = latest.awaitingResult()
                    ? facts.isActiveActor(latest.actorId())
                    : !exactSectionsAt(latest, proof.receivedAt()).isEmpty();
            if (acquired) receivedAt = proof.receivedAt();
        }
        return facts.hasProtectedBatchUse(latest, now, receivedAt);
    }

    private boolean canShare(HostFactsRepository.Run run, HostFactsRepository.Proof proof, ObservationWindow window,
                             LocalDateTime now, boolean protectedUse) {
        if (!HostFactsProbe.hasCurrentServiceSchema(run.version()) || !validBinding(run, proof)) return false;
        if (!run.awaitingResult() && !(protectedUse && "COMPLETED".equals(run.status()))) return false;
        if (run.awaitingResult() && run.deadlineAt().isAfter(now) && proof.inFlight()) return true;
        if (!proof.successful() || !window.covers(run, proof)) return false;
        if (run.awaitingResult()) return true;
        // A protected result may have already been consumed while an overlapping batch was
        // waiting to bind. An unprotected historical result is never reused.
        return exactSectionsAt(run, proof.receivedAt()).stream()
                .anyMatch(row -> now.isBefore(row.observedAt().plus(freshness.get(row.code()))));
    }

    private List<HostFactsRepository.ExactSection> exactSectionsAt(HostFactsRepository.Run run,
                                                                   LocalDateTime receivedAt) {
        if (!"COMPLETED".equals(run.status()) || !receivedAt.equals(run.finishedAt())) return List.of();
        return facts.lockExactSections(run).stream().filter(row -> receivedAt.equals(row.observedAt())).toList();
    }

    private HostFactsRepository.Run createRun(String agentId, long expected, long actor,
                                                LocalDateTime started, LocalDateTime deadline) {
        var request = new TaskCreateRequest();
        request.setName("Host classification facts");
        request.setAgentIds(List.of(agentId));
        request.setScriptContent(HostFactsProbe.SCRIPT_V3);
        request.setScriptType(INTERPRETER);
        request.setTimeoutSeconds(TIMEOUT_SECONDS);
        var task = tasks.createAndDispatch(request, actor, DispatchAuthority.BUILTIN_READONLY_SCRIPT,
                HostFactsProbe.EVIDENCE_REF_V3);

        var snapshot = targets.findComplete(task.getId()).orElseThrow(HostFactsService::invalidBinding);
        var taskJobs = jobs.findByTaskId(task.getId());
        if (!snapshot.targets().equals(List.of(new TaskTargetSnapshot.Target(agentId, expected)))
                || taskJobs.size() != 1) {
            throw invalidBinding();
        }
        var job = taskJobs.get(0);
        if (!agentId.equals(job.getAgentId()) || !Objects.equals(expected, job.getTargetGeneration())) throw invalidBinding();
        jobs.flush();
        facts.markTaskSource(task.getId(), actor, SOURCE);
        var run = facts.insertRun(agentId, expected, actor, task.getId(), job.getId(),
                HostFactsProbe.VERSION_V3, started, deadline);
        CAPACITY_CODES.forEach(code -> facts.startSection(run, code));
        return run;
    }

    @Transactional(readOnly = true)
    public HostFactsView read(String agentId, Long actor, Long runId) {
        users.requireActive(actor);
        long generation = acl.activeGeneration(actor, agentId).orElseThrow(HostFactsService::hostNotFound);
        var view = readMany(Map.of(agentId, generation)).get(agentId);
        if (view == null) throw hostNotFound();
        var run = facts.findActorRun(agentId, generation, actor, runId);
        if (runId != null && run == null) throw new BusinessException(404, "FACTS_RUN_NOT_FOUND");
        return new HostFactsView(agentId, generation, run == null ? null : run.view(), view.sections().stream()
                .filter(section -> CODES.contains(section.code())).toList());
    }

    /** Only accepts generations resolved and authorized by the server-side caller. */
    @Transactional(readOnly = true)
    public Map<String, HostFactsView> readMany(Map<String, Long> activeTargets) {
        var views = new HashMap<String, HostFactsView>();
        Instant now = Instant.now();
        readCurrentSections(activeTargets).forEach((agentId, rows) -> views.put(agentId, toView(agentId, rows, now)));
        return Map.copyOf(views);
    }

    /** Current, complete and fresh evidence, with provenance for authorized preview callers. */
    @Transactional(readOnly = true)
    public Map<String, Map<String, ProbeEvidence>> readCurrentEvidence(Map<String, Long> activeTargets) {
        var result = new HashMap<String, Map<String, ProbeEvidence>>();
        Instant now = Instant.now();
        readCurrentSections(activeTargets).forEach((agentId, rows) -> {
            var sections = new HashMap<String, ProbeEvidence>();
            for (var row : rows) {
                if (!"COMPLETE".equals(row.state()) || row.completeRunId() == null
                        || !row.completeRunId().equals(row.attemptRunId())) continue;
                var evidence = freshEvidence(row.completeRunId(), row.probeVersion(), row.code(),
                        instant(row.observedAt()), row.facts(), now);
                if (evidence != null) sections.put(row.code(), evidence);
            }
            result.put(agentId, Map.copyOf(sections));
        });
        return Map.copyOf(result);
    }

    private Map<String, List<HostFactsRepository.CurrentSection>> readCurrentSections(Map<String, Long> activeTargets) {
        var rowsByAgent = new HashMap<String, List<HostFactsRepository.CurrentSection>>();
        var agentIds = new ArrayList<>(activeTargets.keySet());
        for (int start = 0; start < agentIds.size(); start += READ_BATCH_SIZE) {
            for (var row : facts.readCurrent(agentIds.subList(start, Math.min(start + READ_BATCH_SIZE, agentIds.size())))) {
                if (Objects.equals(activeTargets.get(row.agentId()), row.generation())) {
                    rowsByAgent.computeIfAbsent(row.agentId(), id -> new ArrayList<>()).add(row);
                }
            }
        }
        return rowsByAgent;
    }

    /** For polling or a caller's member transaction; no fallback to historical complete facts. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BatchProbeView readBatchProbe(String agentId, long generation, long runId,
                                         Instant queuedAt, Instant batchDeadline) {
        if (!facts.lockCurrentGenerationNowait(agentId, generation) || !agents.existsById(agentId)) return null;
        var run = facts.lockBatchRun(agentId, generation, runId);
        if (run == null || !agentId.equals(run.agentId()) || !HostFactsProbe.hasCurrentServiceSchema(run.version())) return null;
        var reference = reference(run);
        Instant cutoff = reference.deadlineAt().isBefore(batchDeadline) ? reference.deadlineAt() : batchDeadline;
        Instant now = Instant.now();
        if (run.awaitingResult() && !now.isBefore(cutoff)) {
            String reason = DEADLINE_EXPIRED;
            if (now.isBefore(batchDeadline.plus(BATCH_COLLECTION_GRACE))) {
                var proof = facts.proof(run.id(), false);
                if (validBinding(run, proof) && new ObservationWindow(queuedAt, batchDeadline).covers(run, proof)) {
                    reason = TIMELY_RECEIPT_PENDING;
                }
            }
            return new BatchProbeView(reference, "UNKNOWN", reason, Map.of());
        }
        var sections = new HashMap<String, ProbeEvidence>();
        if ("COMPLETED".equals(run.status())) {
            for (var row : facts.lockExactSections(run)) {
                Instant observed = instant(row.observedAt());
                if (observed == null || observed.isBefore(queuedAt) || observed.isBefore(reference.startedAt())
                        || observed.isAfter(cutoff) || !observed.equals(instant(run.finishedAt()))) continue;
                var evidence = freshEvidence(run.id(), run.version(), row.code(), observed, row.facts(), now);
                if (evidence != null) sections.put(row.code(), evidence);
            }
        }
        return new BatchProbeView(reference, run.status(), run.reason(), Map.copyOf(sections));
    }

    /** Adapter for the common rule evaluator. Missing coverage carries no values. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public HostFactsView readExactBatchEvidence(String agentId, long generation, long runId,
                                               Instant queuedAt, Instant batchDeadline) {
        var probe = readBatchProbe(agentId, generation, runId, queuedAt, batchDeadline);
        if (probe == null) return null;
        return new HostFactsView(agentId, generation, null, CAPACITY_CODES.stream().map(code -> {
            var evidence = probe.sections().get(code);
            return evidence == null
                    ? new HostFactsView.Section(code, "UNOBSERVED", null, probe.reference().startedAt(),
                        probe.reason() == null ? "EVIDENCE_UNAVAILABLE" : probe.reason(), Map.of())
                    : new HostFactsView.Section(code, "COMPLETE", evidence.observedAt(), probe.reference().startedAt(),
                        "OK", evidence.facts());
        }).toList());
    }

    @Scheduled(initialDelayString = "${easyshell.host-facts.sweep-delay-ms:5000}",
            fixedDelayString = "${easyshell.host-facts.sweep-delay-ms:5000}")
    public void collectReady() {
        for (var run : facts.readyRuns(now(), SWEEP_LIMIT)) {
            try {
                var prepared = prepare(run);
                collection.executeWithoutResult(transaction -> {
                    var identity = identities.lock(run.agentId());
                    collectLocked(run, prepared, identity.active() && identity.generation() == run.generation(), null);
                });
            } catch (CannotAcquireLockException busy) {
                log.debug("Deferred collection of host facts run {} due to a busy row lock", run.id());
            } catch (RuntimeException unavailable) {
                log.warn("Could not collect host facts run {}", run.id(), unavailable);
            }
        }
    }

    /**
     * Called before taking any cluster parent, target or identity lock. Read/parse first,
     * then run one short NOWAIT collection transaction. A timely receipt may be consumed
     * after the deadline; its admission still uses both original deadlines.
     */
    @Transactional(propagation = Propagation.NEVER)
    public BatchCollection collectBatchProbe(String agentId, long generation, long runId,
                                             Instant queuedAt, Instant batchDeadline) {
        var run = facts.findBatchRun(agentId, generation, runId);
        if (run == null || !agentId.equals(run.agentId()) || !HostFactsProbe.hasCurrentServiceSchema(run.version())) {
            return BatchCollection.NO_TIMELY_RECEIPT;
        }
        var window = new ObservationWindow(queuedAt, batchDeadline);
        var proof = facts.proof(run.id(), run.awaitingResult());
        if (!validBinding(run, proof) || !window.covers(run, proof)) return BatchCollection.NO_TIMELY_RECEIPT;
        if (!run.awaitingResult()) return BatchCollection.COLLECTED;
        var prepared = prepare(proof, run.version());
        try {
            return collection.execute(transaction -> {
                if (!facts.lockCurrentGenerationNowait(agentId, generation)) return BatchCollection.NO_TIMELY_RECEIPT;
                return collectLocked(run, prepared, true, window)
                        ? BatchCollection.COLLECTED : BatchCollection.NO_TIMELY_RECEIPT;
            });
        } catch (CannotAcquireLockException busy) {
            return BatchCollection.RETRY;
        }
    }

    private PreparedResult prepare(HostFactsRepository.Run run) {
        var proof = facts.proof(run.id(), true);
        return validBinding(run, proof) && proof.timelyResult(run) ? prepare(proof, run.version()) : null;
    }

    private PreparedResult prepare(HostFactsRepository.Proof proof, String version) {
        if (!proof.successful()) return null;
        String output = proof.output();
        if (output == null) return new PreparedResult(proof.attemptId(), Map.of());
        Map<String, HostFactsProbe.ProbeSection> parsed;
        try {
            parsed = HostFactsProbe.parse(version, output);
        } catch (IllegalArgumentException invalid) {
            return new PreparedResult(proof.attemptId(), Map.of());
        }
        var sections = new HashMap<String, PreparedSection>();
        parsed.forEach((code, section) -> sections.put(code, new PreparedSection(section.state(), section.reason(),
                section.facts().isEmpty() ? null : writeFacts(section.facts()))));
        return new PreparedResult(proof.attemptId(), Map.copyOf(sections));
    }

    private boolean collectLocked(HostFactsRepository.Run candidate, PreparedResult prepared,
                                  boolean identityCurrent, ObservationWindow window) {
        // Legacy terminal callbacks also lock identity before user. Never wait for an actor
        // while holding identity; retry the whole transaction on contention. A successful
        // current read holds the actor row through the fact writes and commit.
        boolean actorActive = facts.lockActiveActorNowait(candidate.actorId());
        var run = facts.lockRun(candidate.id());
        if (candidate.actorId() != run.actorId() || candidate.generation() != run.generation()
                || !candidate.agentId().equals(run.agentId()) || !candidate.version().equals(run.version())) return false;
        if (!run.awaitingResult()) return true;
        LocalDateTime now = now();
        if (!identityCurrent || !agents.existsById(run.agentId())) {
            facts.finishRun(run, "FAILED", "IDENTITY_CHANGED", now);
            return false;
        }
        if (!actorActive) {
            fail(run, "ACTOR_UNAVAILABLE", now);
            return true;
        }

        var proof = facts.proof(run.id(), false);
        if (window != null && (!validBinding(run, proof) || !window.covers(run, proof))) return false;
        if (!validBinding(run, proof)) {
            fail(run, "INVALID_BINDING", now);
        } else if (proof.timelyResult(run)) {
            collectResult(run, proof, prepared);
        } else if ("RESULT".equals(proof.sendState()) && proof.receivedAt() != null
                && !proof.receivedAt().isAfter(run.deadlineAt())) {
            fail(run, "INVALID_RECEIPT_TIME", now);
        } else if (proof.failedBeforeSend()) {
            fail(run, "NOT_SENT", proof.jobFinishedAt());
        } else if (!now.isBefore(run.deadlineAt()) && !DEADLINE_EXPIRED.equals(run.reason())) {
            markUnknown(run, DEADLINE_EXPIRED);
        } else if ("PENDING".equals(run.status()) && proof.jobStatus() == JobSendLedger.UNKNOWN) {
            markUnknown(run, "OUTCOME_UNKNOWN");
        }
        return true;
    }

    private void markUnknown(HostFactsRepository.Run run, String reason) {
        facts.finishRun(run, "UNKNOWN", reason, null);
        facts.setAttemptState(run, "UNOBSERVED", reason);
    }

    private void collectResult(HostFactsRepository.Run run, HostFactsRepository.Proof proof, PreparedResult prepared) {
        if (!proof.successful()) {
            fail(run, "PROBE_EXECUTION_FAILED", proof.receivedAt());
            return;
        }
        // A receipt may have committed after the pre-read. Revisit it on the next sweep.
        // A RESULT attempt is immutable; its ID binds the validated parse to this receipt.
        if (prepared == null || !Objects.equals(prepared.attemptId(), proof.attemptId())) return;
        if (prepared.sections().isEmpty()) {
            fail(run, "INVALID_PROBE_OUTPUT", proof.receivedAt());
            return;
        }
        prepared.sections().forEach((code, section) -> {
            // The write matches this run's attempt sequence, never a newer one.
            facts.setSection(run, code, section.state(), section.reason(), proof.receivedAt(), section.facts());
        });
        facts.finishRun(run, "COMPLETED", null, proof.receivedAt());
    }

    private void fail(HostFactsRepository.Run run, String reason, LocalDateTime finishedAt) {
        facts.finishRun(run, "FAILED", reason, finishedAt);
        facts.setAttemptState(run, "FAILED", reason);
    }

    private static boolean validBinding(HostFactsRepository.Run run, HostFactsRepository.Proof proof) {
        String script = HostFactsProbe.scriptForVersion(run.version());
        return script != null && proof != null && SOURCE.equals(proof.source())
                && INTERPRETER.equals(proof.interpreter()) && TIMEOUT_SECONDS == proof.timeoutSeconds()
                && script.equals(proof.script());
    }

    private ProbeEvidence freshEvidence(long runId, String version, String code, Instant observed, String values,
                                         Instant now) {
        if (observed == null || observed.isAfter(now) || HostFactsProbe.scriptForVersion(version) == null) return null;
        Instant freshUntil = observed.plus(freshness.get(code));
        if (!now.isBefore(freshUntil)) return null;
        var facts = readFacts(values);
        return facts.isEmpty() ? null : new ProbeEvidence(runId, version, observed, freshUntil, facts);
    }

    private static BatchProbeRef reference(HostFactsRepository.Run run) {
        return new BatchProbeRef(run.id(), run.taskId(), run.agentId(), run.generation(), run.version(),
                instant(run.startedAt()), instant(run.deadlineAt()));
    }

    private HostFactsView toView(String agentId, List<HostFactsRepository.CurrentSection> rows, Instant now) {
        var sections = new HashMap<String, HostFactsView.Section>();
        HostFactsView.Run latest = null;
        for (var row : rows) {
            if (row.latest() != null) latest = row.latest().view();
            if (row.code() == null) continue;
            Instant observed = instant(row.observedAt());
            String state = row.state();
            String reason = row.reason();
            if ("COMPLETE".equals(state) && !now.isBefore(observed.plus(freshness.get(row.code())))) {
                state = "STALE";
                reason = "EVIDENCE_STALE";
            }
            sections.put(row.code(), new HostFactsView.Section(row.code(), state, observed,
                    instant(row.lastAttemptAt()), reason, readFacts(row.facts())));
        }
        return new HostFactsView(agentId, rows.get(0).generation(), latest, CAPACITY_CODES.stream()
                .map(code -> sections.getOrDefault(code,
                        new HostFactsView.Section(code, "UNOBSERVED", null, null, "NEVER_OBSERVED", Map.of())))
                .toList());
    }

    private String writeFacts(Map<String, String> values) {
        try {
            return json.writeValueAsString(values);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Could not encode host facts", invalid);
        }
    }

    private Map<String, String> readFacts(String values) {
        if (values == null) return Map.of();
        try {
            return Map.copyOf(json.readValue(values, FACTS_TYPE));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Could not decode host facts", invalid);
        }
    }

    private static Duration freshness(long seconds) {
        if (seconds <= 0) throw new IllegalArgumentException("Host facts freshness must be positive");
        return Duration.ofSeconds(seconds);
    }

    private static Instant instant(LocalDateTime time) {
        return time == null ? null : time.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static LocalDateTime now() {
        return LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static BusinessException hostNotFound() { return new BusinessException(404, "HOST_NOT_FOUND"); }

    private static IllegalStateException invalidBinding() {
        return new IllegalStateException("Host facts require exactly one task target and job");
    }

    private record PreparedResult(String attemptId, Map<String, PreparedSection> sections) {}

    private record PreparedSection(String state, String reason, String facts) {}

    private record ObservationWindow(Instant queuedAt, Instant deadline) {
        boolean covers(HostFactsRepository.Run run, HostFactsRepository.Proof proof) {
            if (!proof.timelyResult(run)) return false;
            Instant observed = instant(proof.receivedAt());
            return !observed.isBefore(queuedAt) && !observed.isAfter(deadline);
        }
    }

    public enum BatchCollection { NO_TIMELY_RECEIPT, COLLECTED, RETRY }

    public record BatchProbeRef(long runId, String taskId, String agentId, long generation, String probeVersion,
                                Instant startedAt, Instant deadlineAt) {}

    public record BatchProbeView(BatchProbeRef reference, String status, String reason,
                                 Map<String, ProbeEvidence> sections) {}

    public record ProbeEvidence(long runId, String probeVersion, Instant observedAt, Instant freshUntil,
                                Map<String, String> facts) {}
}
