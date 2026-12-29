package com.easyshell.server.monitor.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.ops.AiOpsManagedProbeAccess;
import com.easyshell.server.ai.ops.AiOpsNativeMonitorAccess;
import com.easyshell.server.ai.ops.MonitorSourceFence;
import com.easyshell.server.ai.ops.OpsAdmissionBusy;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.NoticeEvent;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.repository.MonitorProbeRepository;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Outcome;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

@Service
public class MonitorProbeService {
    private static final Logger log = LoggerFactory.getLogger(MonitorProbeService.class);
    private static final List<String> KINDS = List.of("PING", "TCP", "HTTP", "BANDWIDTH", "SHELL");
    // One first-row seek per active kind on (kind, enabled, retired_at, next_run_at, id).
    // A null date is due now; a missing row leaves the scalar subquery null.
    private static final String LOOKAHEAD = "SELECT CURRENT_TIMESTAMP(6), " + String.join(", ",
            Collections.nCopies(KINDS.size(), """
                    (SELECT COALESCE(next_run_at, CURRENT_TIMESTAMP(6)) FROM monitor_probe
                     WHERE kind=? AND enabled=TRUE AND retired_at IS NULL ORDER BY next_run_at,id LIMIT 1)
                    """));
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._:\\-]{1,255}");
    private static final Pattern NUMBER = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
    private static final int WORKER_COUNT = 4;
    private static final int QUEUE_CAPACITY = 16;
    private static final TypeReference<Map<String, Metric>> METRICS_TYPE = new TypeReference<>() { };

    private final MonitorProbeRepository probes;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final MonitorProbeExecutor executor;
    private final TaskService tasks;
    private final HostIdentityService identities;
    private final ChatNotificationService notifications;
    private final ChannelMessageRouter channels;
    private final MonitorProbeHistory history;
    private final MonitorSourceGuard changes;
    private final MonitorRunAdmission admission;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate transaction;
    private AiOpsNativeMonitorAccess nativeAccess;
    private AiOpsManagedProbeAccess managedAccess;
    private MonitorProbeEvidenceVerifier evidenceVerifier;
    @PersistenceContext
    private EntityManager entityManager;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(WORKER_COUNT, WORKER_COUNT, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY), task -> {
                Thread thread = new Thread(task, "monitor-probe");
                thread.setDaemon(true);
                return thread;
            });
    private final MonitorRunWindow running = new MonitorRunWindow(this::enqueueNetworkFollowUp);
    private final AtomicLong nextWake = new AtomicLong();
    private final ThreadPoolExecutor shellWorkers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MonitorRunAdmission.SHELL_LIMIT), task -> {
                Thread thread = new Thread(task, "monitor-shell-dispatch");
                thread.setDaemon(true);
                return thread;
            });

    public MonitorProbeService(MonitorProbeRepository probes, JdbcTemplate jdbc, ObjectMapper json,
                               MonitorProbeExecutor executor, TaskService tasks,
                               HostIdentityService identities, MonitorProbeHistory history, MonitorSourceFence sourceFence,
                               ApplicationEventPublisher events, PlatformTransactionManager transactions,
                               @org.springframework.beans.factory.annotation.Autowired(required = false)
                               ChatNotificationService notifications,
                               @org.springframework.beans.factory.annotation.Autowired(required = false)
                               ChannelMessageRouter channels) {
        this.probes = probes;
        this.jdbc = jdbc;
        this.json = json;
        this.executor = executor;
        this.tasks = tasks;
        this.identities = identities;
        this.history = history;
        this.changes = new MonitorSourceGuard(jdbc, sourceFence);
        this.admission = new MonitorRunAdmission(jdbc, history, events);
        this.events = events;
        this.transaction = new TransactionTemplate(transactions);
        // The probe row serializes its own runs. In MySQL, locking a missing run
        // under REPEATABLE READ can also gap-lock inserts for a different probe.
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.notifications = notifications;
        this.channels = channels;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNativeAccess(AiOpsNativeMonitorAccess access) {
        this.nativeAccess = access;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setManagedAccess(AiOpsManagedProbeAccess access) {
        this.managedAccess = access;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEvidenceVerifier(MonitorProbeEvidenceVerifier evidenceVerifier) {
        this.evidenceVerifier = evidenceVerifier;
    }

    private boolean scopeAllows(MonitorProbe probe) {
        return scopeAllows(probe, false);
    }

    private boolean scopeAllows(MonitorProbe probe, boolean completing) {
        if ("SHELL".equals(probe.getKind()) && jdbc.queryForList(
                "SELECT id FROM sys_user WHERE id=? AND status=1", Long.class, probe.getCreatedBy()).isEmpty()) return false;
        if (!probe.isManaged()) return true;
        if (MonitorObservation.NETWORK_KINDS.contains(probe.getKind())) {
            return nativeAccess != null && nativeAccess.permits(probe.getId(), probe.getVersion());
        }
        if (managedAccess == null) return false;
        long id = probe.getId();
        long version = probe.getVersion();
        long actor = probe.getCreatedBy();
        String agent = probe.getTargetAgentId();
        long generation = probe.getTargetGeneration();
        boolean inScope = completing ? managedAccess.permitsAtSend(id, version, actor, agent, generation)
                : managedAccess.permits(id, version, actor, agent, generation);
        return inScope && (MonitorReadOnlyProbeScripts.contains(probe.getScriptContent())
                || MonitorCustomReadOnlyScript.accepts(probe.getScriptContent())
                || evidenceVerifier != null && evidenceVerifier.permitsCollector(probe));
    }

    private static boolean customCollector(MonitorProbe probe) {
        return probe.isManaged() && "SHELL".equals(probe.getKind())
                && !MonitorReadOnlyProbeScripts.contains(probe.getScriptContent());
    }

    public record ProbeInput(String name, String kind, Boolean enabled, String target,
                             String configJson, Integer intervalSeconds, Integer timeoutSeconds,
                             String targetAgentId, String scriptContent, String resultContractJson,
                             String alertJson, Boolean retentionEnabled, Integer retentionDays) {
        public ProbeInput(String name, String kind, Boolean enabled, String target,
                          String configJson, Integer intervalSeconds, Integer timeoutSeconds,
                          String targetAgentId, String scriptContent, String resultContractJson, String alertJson) {
            this(name, kind, enabled, target, configJson, intervalSeconds, timeoutSeconds,
                    targetAgentId, scriptContent, resultContractJson, alertJson, null, null);
        }
    }

    public record Summary(long total, long enabled, long healthy, long failing, long alerting) { }

    public record RetentionInput(Boolean retentionEnabled, Integer retentionDays) { }

    public record RunView(long id, String status, String startedAt, String finishedAt,
                          Long durationMs, String errorCode, String message, String resultJson) { }

    public record PointView(long runId, String metricKey, Double value, String text, String unit, String recordedAt) { }

    public record TrendView(long probeVersion, String metricKey, LocalDateTime bucketStart, String unit,
                            long sampleCount, double min, double max, double mean, double last, LocalDateTime lastAt) { }

    public List<MonitorProbe> list() {
        return probes.findAllByRetiredAtIsNullOrderByIdDesc();
    }

    public MonitorProbe get(Long id) {
        return probes.findById(id).orElseThrow(() -> new BusinessException(404, "MONITOR_PROBE_NOT_FOUND"));
    }

    @Transactional
    public MonitorProbe create(Long userId, ProbeInput input) {
        return create(userId, input, false);
    }

    @Transactional
    public MonitorProbe createManaged(Long userId, ProbeInput input) {
        return create(userId, input, true);
    }

    private MonitorProbe create(Long userId, ProbeInput input, boolean managed) {
        MonitorProbe probe = new MonitorProbe();
        probe.setCreatedBy(userId);
        probe.setManaged(managed);
        probe.setRetentionEnabled(true);
        apply(probe, input);
        MonitorProbe saved = probes.save(probe);
        if (probe.isEnabled()) wakeAfterCommit();
        return saved;
    }

    @Transactional
    public MonitorProbe update(Long id, ProbeInput input) {
        MonitorProbe probe = activeLocked(id);
        requireManual(probe);
        return update(probe, input);
    }

    @Transactional
    public MonitorProbe updateManaged(Long id, ProbeInput input) {
        return update(requireManaged(activeLocked(id)), input);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void setEnabled(long actor, long id, long version, boolean enabled) {
        var probe = activeLocked(id);
        if (!changes.switchCollection(probe, actor, version, enabled)) return;
        // The version change invalidates old dispatch evidence and stale completion writes. Never
        // promote a revision-pinned legacy network grant, or release a possibly executed remote job.
        probe.setEnabled(enabled);
        probe.setNextRunAt(enabled ? databaseTime() : null);
        probes.saveAndFlush(probe);
        if (enabled) wakeAfterCommit();
    }

    private MonitorProbe update(MonitorProbe probe, ProbeInput input) {
        var before = MonitorSourceGuard.Sampling.of(probe);
        boolean enabled = probe.isEnabled();
        String alert = probe.getAlertJson();
        apply(probe, input);
        boolean configuration = changes.checkUpdate(probe, before, enabled, alert);
        if (!configuration && !probe.isManaged()) {
            // Like retention, a display edit must not revoke a queued job or a legacy network association.
            jdbc.update("""
                    UPDATE monitor_probe SET name=?,retention_enabled=?,retention_days=?,updated_at=CURRENT_TIMESTAMP(6)
                    WHERE id=?
                    """, probe.getName(), probe.isRetentionEnabled(), probe.getRetentionDays(), probe.getId());
            entityManager.refresh(probe);
            return probe;
        }
        if (configuration) probe.setAlertState(null);
        probe.setNextRunAt(databaseTime());
        MonitorProbe saved = probes.saveAndFlush(probe);
        if (probe.isEnabled()) wakeAfterCommit();
        return saved;
    }

    @Transactional
    public void retireManaged(Long id) {
        retire(requireManaged(locked(id)));
    }

    @Transactional
    public void suspendManaged(Long id) {
        stop(requireManaged(activeLocked(id)));
    }

    private void retire(MonitorProbe probe) {
        if (probe.getRetiredAt() != null) return;
        probe.setRetiredAt(LocalDateTime.now());
        stop(probe);
    }

    private void stop(MonitorProbe probe) {
        changes.requireUnshared(probe);
        probe.setEnabled(false);
        probe.setNextRunAt(null);
        probe.setAlertState(null);
        probes.saveAndFlush(probe);
    }

    @Transactional
    public void delete(Long id) {
        MonitorProbe probe = locked(id);
        requireManual(probe);
        retire(probe);
    }

    public void runNow(Long id) {
        runNow(id, null);
    }

    public void runNow(Long id, Long expectedVersion) {
        runNow(id, expectedVersion, null);
    }

    public void runNow(Long id, Long expectedVersion, String requestKey) {
        String key = MonitorRunAdmission.manualKey(requestKey);
        transaction.executeWithoutResult(status -> requestRun(activeLocked(id), expectedVersion, key));
    }

    private void requestRun(MonitorProbe probe, Long expectedVersion, String key) {
        long id = probe.getId();
        if (!probe.isEnabled() && !probe.isManaged()) throw new BusinessException(409, "MONITOR_PROBE_DISABLED");
        if (!scopeAllows(probe) || expectedVersion != null && !expectedVersion.equals(probe.getVersion())) {
            throw new BusinessException(409, "MONITOR_PLAN_SCOPE_CHANGED");
        }
        if (!KINDS.contains(probe.getKind())) throw new BusinessException(409, "MONITOR_PASSIVE_SOURCE");
        boolean shell = "SHELL".equals(probe.getKind());
        if (!shell && key == null) {
            if (!submit(id, true, probe.getVersion(), null, false, false)) throw workersBusy();
            return;
        }
        var window = admission.inspect(probe, key);
        if (window.replay()) return;
        if (admission.busy(probe, window)) throw new BusinessException(429, "MONITOR_PROBE_BUSY");
        Long runId = admission.claim(probe, window, true, false, null, key);
        if (runId == null) throw workersBusy();
        long version = probe.getVersion();
        if (!shell && !running.add(id)) throw new BusinessException(429, "MONITOR_PROBE_BUSY");
        try {
            // Queue rejection rolls back the admission and key. The worker crosses the source mutex
            // before reading the claim, so even a failed commit cannot hand work to a remote agent.
            (shell ? shellWorkers : workers).execute(() -> executeClaim(id, runId, version, shell));
        } catch (RejectedExecutionException busy) {
            if (!shell) running.remove(id);
            throw workersBusy();
        }
    }

    private static BusinessException workersBusy() {
        return new BusinessException(429, "MONITOR_WORKERS_BUSY");
    }

    private void executeClaim(long id, long runId, long version, boolean shell) {
        boolean deferred = false;
        try {
            Run run = transaction.execute(status -> {
                var current = probes.findLocked(id).orElse(null);
                if (current == null || jdbc.queryForList("""
                        SELECT id FROM monitor_probe_run WHERE id=? AND probe_id=? AND probe_version=?
                          AND status='RUNNING' AND (dispatch_state IS NULL OR dispatch_state='UNBOUND')
                        """, Long.class, runId, id, version).isEmpty()) return null;
                if (current.getVersion() != version || current.getRetiredAt() != null
                        || !current.isEnabled() && !current.isManaged()) {
                    if (jdbc.update("""
                            UPDATE monitor_probe_run SET status='UNKNOWN',error_code='PROBE_CHANGED',
                                finished_at=CURRENT_TIMESTAMP(6),lease_until=NULL
                            WHERE id=? AND status='RUNNING' AND dispatch_state IS NULL
                            """, runId) == 1) history.trimRaw(id);
                    return null;
                }
                return new Run(runId, current, null);
            });
            if (run != null) deferred = execute(run);
        } catch (RuntimeException failure) {
            log.warn("MONITOR_RUN_FAILED probe={} run={}", id, runId, failure);
        } finally {
            if (!shell && !deferred) running.remove(id);
        }
    }

    /** Queue only the first trial for this disabled revision. A durable, even unknown, start is never replayed. */
    public void runApprovedTrial(long id, long expectedVersion) {
        if (!submit(id, true, expectedVersion, null, true, true)) throw new BusinessException(429, "MONITOR_WORKERS_BUSY");
    }

    /** A verified job requests fresh data from the exact monitored revision used in its approval. */
    public void requestRetest(long probeId, long version, LocalDateTime after) {
        var retest = new Retest(version, after);
        if (!retestDue(probeId, retest, databaseTime())) return;
        var kinds = jdbc.queryForList("""
                SELECT kind FROM monitor_probe WHERE id=? AND version=? AND enabled=TRUE AND retired_at IS NULL
                """, String.class, probeId, version);
        if (!kinds.isEmpty() && KINDS.contains(kinds.get(0))) {
            submit(probeId, true, version, retest, false, "SHELL".equals(kinds.get(0)));
        }
    }

    @Transactional
    public MonitorProbe updateRetention(Long id, RetentionInput input) {
        if (input == null || (input.retentionEnabled() == null && input.retentionDays() == null)) {
            throw new BusinessException(400, "MONITOR_RETENTION_REQUIRED");
        }
        MonitorProbe probe = activeLocked(id);
        boolean enabled = input.retentionEnabled() == null ? probe.isRetentionEnabled() : input.retentionEnabled();
        int days = checkedRetentionDays(input.retentionDays(), probe.getRetentionDays());
        jdbc.update("UPDATE monitor_probe SET retention_enabled=?,retention_days=?,updated_at=NOW(6) WHERE id=?",
                enabled, days, id);
        // Retention never changes the sample-producing configuration or its version.
        entityManager.refresh(probe);
        return probe;
    }

    private MonitorProbe activeLocked(Long id) {
        MonitorProbe probe = locked(id);
        if (probe.getRetiredAt() != null) throw notFound();
        return probe;
    }

    private MonitorProbe locked(Long id) {
        return probes.findLocked(id).orElseThrow(MonitorProbeService::notFound);
    }

    private static MonitorProbe requireManaged(MonitorProbe probe) {
        if (!probe.isManaged()) throw new BusinessException(409, "MONITOR_PROBE_NOT_MANAGED");
        return probe;
    }

    private static void requireManual(MonitorProbe probe) {
        if (probe.isManaged()) throw new BusinessException(409, "MONITOR_PROBE_MANAGED_BY_RULE");
    }

    private static BusinessException notFound() {
        return new BusinessException(404, "MONITOR_PROBE_NOT_FOUND");
    }

    public Summary summary() {
        return jdbc.queryForObject("""
                SELECT COUNT(*),
                       COUNT(CASE WHEN enabled=TRUE THEN 1 END),
                       COUNT(CASE WHEN enabled=TRUE AND last_status='HEALTHY' THEN 1 END),
                       COUNT(CASE WHEN enabled=TRUE AND last_status IN ('FAILED','UNKNOWN','UNHEALTHY','STALE') THEN 1 END),
                       COUNT(CASE WHEN enabled=TRUE AND alert_state='FIRING' THEN 1 END)
                FROM monitor_probe WHERE retired_at IS NULL
                """, (rs, row) -> new Summary(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
    }

    public List<RunView> runs(Long id, int limit) {
        get(id);
        int safe = Math.min(Math.max(limit, 1), 100);
        return jdbc.query("SELECT id,status,started_at,finished_at,duration_ms,error_code,message,result_json "
                        + "FROM monitor_probe_run WHERE probe_id=? ORDER BY id DESC LIMIT ?",
                (rs, n) -> new RunView(rs.getLong(1), rs.getString(2), time(rs.getTimestamp(3)),
                        time(rs.getTimestamp(4)), rs.getObject(5, Long.class), rs.getString(6),
                        rs.getString(7), rs.getString(8)), id, safe);
    }

    public List<PointView> series(Long id, String metric, LocalDateTime from, LocalDateTime to) {
        get(id);
        String key = metric == null || metric.isBlank() ? null : metric;
        return jdbc.query("SELECT run_id,metric_key,value_double,value_text,unit,recorded_at "
                        + "FROM monitor_metric_point WHERE probe_id=? AND (? IS NULL OR metric_key=?) "
                        + "AND recorded_at>=? AND recorded_at<=? ORDER BY recorded_at ASC LIMIT 5000",
                (rs, n) -> new PointView(rs.getLong(1), rs.getString(2),
                        rs.getObject(3, Double.class), rs.getString(4), rs.getString(5),
                        rs.getTimestamp(6).toInstant().toString()),
                id, key, key, Timestamp.valueOf(from), Timestamp.valueOf(to));
    }

    public List<TrendView> trends(Long id, String metric, LocalDateTime from, LocalDateTime to) {
        get(id);
        return history.trends(id, metric, from, to);
    }

    @Transactional(readOnly = true)
    public Optional<MonitorObservation> latestObservation(Long id) {
        MonitorProbe probe = get(id);
        if (!probe.isEnabled() || probe.getRetiredAt() != null || !scopeAllows(probe)
                || ("SHELL".equals(probe.getKind()) && !activeGenerationMatches(probe))) return Optional.empty();
        return jdbc.query("SELECT run_id,observed_at,metrics_json FROM monitor_probe_observation "
                        + "WHERE probe_id=? AND probe_version=?",
                (rs, row) -> observation(probe, rs.getLong(1), rs.getObject(2, LocalDateTime.class),
                        readMetrics(rs.getString(3)), true), id, probe.getVersion()).stream().findFirst();
    }

    private LocalDateTime databaseTime() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", LocalDateTime.class);
    }

    private void wakeAfterCommit() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            nextWake.set(0);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                nextWake.set(0);
            }
        });
    }

    @Scheduled(fixedDelay = 1000)
    void scheduledTick() {
        long wake = nextWake.get();
        if (wake == 0 || System.nanoTime() - wake >= 0) tick();
    }

    private record Lookahead(LocalDateTime now, boolean network, boolean shell, long delaySeconds) { }

    public void tick() {
        long start = System.nanoTime();
        nextWake.set(start);
        var plan = jdbc.queryForObject(LOOKAHEAD, (rs, row) -> {
            LocalDateTime now = rs.getObject(1, LocalDateTime.class);
            boolean network = false;
            boolean shell = false;
            long delay = 5;
            for (int i = 0; i < KINDS.size(); i++) {
                LocalDateTime next = rs.getObject(i + 2, LocalDateTime.class);
                if (next == null) continue;
                if (next.isAfter(now)) delay = Math.min(delay, ChronoUnit.SECONDS.between(now, next));
                else if ("SHELL".equals(KINDS.get(i))) shell = true;
                else network = true;
            }
            return new Lookahead(now, network, shell, Math.max(1, delay));
        }, KINDS.toArray());
        if (!plan.network() && !plan.shell()) {
            // Do not overwrite a post-commit wake or a newer poll that raced this snapshot.
            nextWake.compareAndSet(start, start + TimeUnit.SECONDS.toNanos(plan.delaySeconds()));
            return;
        }
        if (plan.network()) {
            schedule(plan.now(), false, WORKER_COUNT + workers.getQueue().remainingCapacity() - workers.getActiveCount());
        }
        if (plan.shell()) {
            int space = shellWorkers.getQueue().remainingCapacity();
            if (space > 0) schedule(plan.now(), true, Math.min(admission.available(), space));
        }
    }

    private void schedule(LocalDateTime now, boolean shell, int capacity) {
        if (capacity < 1) return;
        var due = probes.findDue(now, shell, MonitorRunAdmission.TARGET_LIMIT, PageRequest.of(0, capacity));
        for (Long id : due) {
            if (!submit(id, false, null, null, false, shell)) break;
        }
    }

    private boolean submit(Long id, boolean manual, Long expectedVersion, Retest retest, boolean firstTrial, boolean shell) {
        Long requested = manual && !shell && retest == null && !firstTrial ? expectedVersion : null;
        if (!running.add(id, shell, requested)) return true;
        if (enqueue(id, manual, expectedVersion, retest, firstTrial, shell, false)) return true;
        running.remove(id);
        return false;
    }

    private boolean enqueueNetworkFollowUp(Long id, Long version) {
        if (workers.isShutdown()) return false;
        if (enqueue(id, true, version, null, false, false, true)) return true;
        log.warn("MONITOR_FOLLOW_UP_BUSY probe={}", id);
        return false;
    }

    private boolean enqueue(Long id, boolean manual, Long expectedVersion, Retest retest, boolean firstTrial,
                            boolean shell, boolean followUp) {
        try {
            (shell ? shellWorkers : workers).execute(() -> {
                boolean deferred = false;
                try {
                    running.starting(id);
                    Run run = transaction.execute(status -> {
                        if (followUp && (workers.isShutdown() || jdbc.queryForList("""
                                SELECT p.id FROM monitor_probe p JOIN sys_user u ON u.id=p.created_by
                                WHERE p.id=? AND p.version=? AND p.retired_at IS NULL AND u.status=1
                                """, Long.class, id, expectedVersion).isEmpty())) return null;
                        return startRun(id, manual, expectedVersion, retest, firstTrial, shell);
                    });
                    if (run != null) deferred = execute(run);
                } catch (RuntimeException failure) {
                    log.warn("MONITOR_RUN_FAILED probe={}", id, failure);
                } finally {
                    if (!deferred) running.remove(id);
                }
            });
            return true;
        } catch (RejectedExecutionException busy) {
            return false;
        }
    }

    private record Run(long id, MonitorProbe probe, MonitorShellReconciler.Receipt receipt) { }
    private record Retest(long version, LocalDateTime after) { }

    /** True when asynchronous completion owns the running marker. */
    private boolean execute(Run run) {
        MonitorProbe probe = run.probe();
        long started = System.nanoTime();
        Outcome outcome;
        try {
            if (!scopeAllows(probe)) {
                outcome = scopeChanged();
            } else if ("SHELL".equals(probe.getKind())) {
                outcome = dispatchShell(run);
                if (outcome == null) return false;
            } else {
                outcome = MonitorProbeExecutor.executeForWorker(executor, probe, reading -> {
                    try {
                        finishRun(run, reading.outcome(), reading.observedAt(), reading.durationMs());
                    } catch (RuntimeException failure) {
                        log.warn("MONITOR_RUN_FAILED probe={}", probe.getId(), failure);
                    }
                }, () -> running.remove(probe.getId()));
                if (outcome == null) return true;
            }
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("MONITOR_PROBE_FAILED probe={} kind={} exception={}", probe.getId(), probe.getKind(),
                    failure.getClass().getSimpleName());
            // A lost commit acknowledgement must not race the durable binding or be interpreted as non-execution.
            if ("SHELL".equals(probe.getKind())) return false;
            outcome = new Outcome("FAILED", failure.getClass().getSimpleName(), "EXECUTION_FAILED", Map.of());
        }
        LocalDateTime observedAt = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        finishRun(run, outcome, observedAt, duration);
        return false;
    }

    private void finishRun(Run run, Outcome outcome, LocalDateTime observedAt, long duration) {
        try {
            persistCompletion(run, outcome, observedAt, duration);
        } catch (RuntimeException failure) {
            log.warn("MONITOR_COMPLETION_FAILED probe={} run={}", run.probe().getId(), run.id(), failure);
            persistCompletion(run, new Outcome("UNKNOWN", "Observation transaction failed", "COMPLETION_FAILED", Map.of()),
                    observedAt, duration);
        }
    }

    private Run startRun(Long id, boolean manual, Long expectedVersion, Retest retest, boolean firstTrial, boolean shell) {
        MonitorProbe probe = probes.findLocked(id).orElse(null);
        if (probe == null || probe.getRetiredAt() != null || !KINDS.contains(probe.getKind())
                || !probe.isEnabled() && !probe.isManaged()
                || shell != "SHELL".equals(probe.getKind()) || !manual && !probe.isEnabled()) return null;
        if (expectedVersion != null && !expectedVersion.equals(probe.getVersion())) return null;
        var window = admission.inspect(probe, null);
        LocalDateTime now = window.now();
        if (!manual && probe.getNextRunAt() != null && probe.getNextRunAt().isAfter(now)) return null;
        if (admission.busy(probe, window)) return null;
        if (!scopeAllows(probe)) {
            if (!manual) admission.backoff(probe, now);
            return null;
        }
        if (firstTrial && (probe.isEnabled() || !customCollector(probe) || !jdbc.queryForList("""
                SELECT id FROM monitor_probe_run WHERE probe_id=? AND probe_version=? LIMIT 1
                """, Long.class, id, expectedVersion).isEmpty())) return null;
        if (retest != null && (!probe.isEnabled() || probe.getVersion() != retest.version() || !retestDue(id, retest, now))) {
            return null;
        }

        Long runId = admission.claim(probe, window, manual, firstTrial, retest == null ? null : retest.after(), null);
        return runId == null ? null : new Run(runId, probe, null);
    }

    private boolean retestDue(long probeId, Retest retest, LocalDateTime now) {
        if (!now.isAfter(retest.after())) return false;
        // Checked again under the probe lock, so neither a restart nor a second Server
        // can reset the retry budget. Regular sampling also counts.
        var started = jdbc.query("""
                SELECT started_at FROM monitor_probe_run
                WHERE probe_id=? AND probe_version=? AND started_at>?
                ORDER BY id DESC LIMIT 3
                """, (rs, row) -> rs.getObject(1, LocalDateTime.class), probeId, retest.version(), retest.after());
        return started.size() < 3 && (started.isEmpty() || !started.get(0).plusMinutes(1).isAfter(now));
    }

    void settleShell(MonitorShellReconciler.Receipt receipt, Outcome failure) {
        var sampled = probes.findById(receipt.probeId()).orElse(null);
        if (sampled == null) return;
        var run = new Run(receipt.id(), sampled, receipt);
        var at = receipt.finishedAt() == null ? receipt.now() : receipt.finishedAt();
        long duration = Math.max(0, Duration.between(receipt.started(), at).toMillis());
        try {
            persistCompletion(run, failure, at, duration);
        } catch (OpsAdmissionBusy busy) {
            // The immutable receipt can be rechecked after releasing the probe and identity locks.
            throw busy;
        } catch (RuntimeException error) {
            // Legacy synchronous observers retain their rollback contract. A new consumer must retry instead.
            if (!"LEGACY".equals(sampled.getTriggerMode()) || !jdbc.queryForList(
                    "SELECT id FROM monitor_trigger WHERE probe_id=? AND retired=FALSE LIMIT 1",
                    Long.class, sampled.getId()).isEmpty()) throw error;
            log.warn("MONITOR_COMPLETION_FAILED probe={} run={}", sampled.getId(), run.id(), error);
            persistCompletion(run, MonitorShellReconciler.invalid("COMPLETION_FAILED"), at, duration);
        }
    }

    private void persistCompletion(Run run, Outcome outcome, LocalDateTime observedAt, long duration) {
        for (int attempt = 1; ; attempt++) {
            try {
                Alert alert = transaction.execute(status -> complete(run, outcome, observedAt, duration));
                if (alert != null) notifyAlert(alert, run.id());
                return;
            } catch (ConcurrencyFailureException conflict) {
                if (attempt == 3) throw conflict;
            }
        }
    }

    private Alert complete(Run run, Outcome outcome, LocalDateTime observedAt, long duration) {
        MonitorProbe sampled = run.probe();
        var receipt = run.receipt();
        boolean shell = receipt != null || "SHELL".equals(sampled.getKind());
        // Task dispatch also locks the target identity before the probe row.
        if (receipt != null && outcome == null) {
            var identity = identities.lock(receipt.agent());
            if (!identity.active() || identity.generation() != receipt.generation()) {
                outcome = new Outcome("UNKNOWN", "Target generation changed", "TARGET_GENERATION_CHANGED", Map.of());
            }
        }
        MonitorProbe current = probes.findLocked(sampled.getId()).orElse(null);
        if (current == null) return null;
        if (shell) {
            // A task may have committed while the unbound expiry scan (or a dispatch exception) was in flight.
            boolean unbound = receipt == null || receipt.unbound();
            String condition = unbound
                    ? "dispatch_state='UNBOUND' AND bound_task_id IS NULL AND NOT EXISTS "
                    + "(SELECT 1 FROM monitor_probe_dispatch d WHERE d.run_id=monitor_probe_run.id)"
                    : "dispatch_state IN ('BOUND','UNKNOWN') AND bound_task_id=?";
            Object[] args = unbound ? new Object[]{run.id()} : new Object[]{run.id(), receipt.taskId()};
            if (jdbc.queryForList("SELECT id FROM monitor_probe_run WHERE id=? AND status='RUNNING' AND " + condition,
                    Long.class, args).isEmpty()) return null;
        }
        boolean currentVersion = current.getRetiredAt() == null && current.getVersion().equals(sampled.getVersion())
                && current.getCollectionRevision() == sampled.getCollectionRevision()
                && (receipt == null || receipt.matches(current));
        if (!currentVersion) {
            outcome = new Outcome("UNKNOWN", "Probe changed while sampling", "PROBE_CHANGED", Map.of());
        } else if (!scopeAllows(current, true)) {
            outcome = scopeChanged();
        } else if (outcome == null) {
            outcome = parseShellOutput(current, receipt.output());
        }
        if (!validMetrics(outcome.metrics())) outcome = new Outcome("FAILED", "Invalid metrics", "INVALID_METRICS", Map.of());
        boolean measured = !outcome.metrics().isEmpty() && ("HEALTHY".equals(outcome.status())
                || (MonitorObservation.NETWORK_KINDS.contains(sampled.getKind()) && "UNHEALTHY".equals(outcome.status())));
        boolean trusted = measured && current.isEnabled()
                && (!shell || (current.isManaged() && MonitorReadOnlyProbeScripts.contains(current.getScriptContent())));
        boolean customWakeup = measured && current.isEnabled() && customCollector(current);

        String result = writeMetrics(outcome.metrics());
        if (jdbc.update("UPDATE monitor_probe_run SET status=?,finished_at=?,duration_ms=?,error_code=?,message=?,"
                        + "result_json=?,trusted=?,reading_valid=?,lease_until=NULL,next_check_at=NULL,"
                        + "dispatch_state=CASE WHEN dispatch_state IS NULL THEN NULL ELSE 'SETTLED' END "
                        + "WHERE id=? AND status='RUNNING'",
                outcome.status(), observedAt, duration, truncate(outcome.errorCode(), 64), truncate(outcome.message(), 1024),
                result, trusted, measured, run.id()) != 1) return null;
        long probeId = current.getId();
        history.recordMetrics(probeId, current.getVersion(), run.id(), observedAt, outcome.metrics(), measured);
        if (currentVersion && current.isEnabled()) {
            events.publishEvent(new MonitorRunCompleted(probeId, current.getVersion(), run.id(), measured));
        }
        history.trimRaw(probeId);
        if (!currentVersion) return null;

        // The list summarizes the last measurement separately from the latest attempt.
        jdbc.update("""
                UPDATE monitor_probe SET last_run_at=?,last_status=?,updated_at=?,
                    sample_at=CASE WHEN ? THEN ? ELSE sample_at END,
                    sample_revision=CASE WHEN ? THEN collection_revision ELSE sample_revision END,
                    sample_trusted=CASE WHEN ? THEN ? ELSE sample_trusted END
                WHERE id=?
                """, observedAt, outcome.status(), observedAt, measured, observedAt, measured, measured, trusted, probeId);
        // Managed draft trials supply measurements for validation, without notifying or waking AI.
        boolean legacy = !"ACTIVE".equals(current.getTriggerMode());
        Alert alert = legacy && measured && (!current.isManaged() || current.isEnabled()) ? applyAlert(current, outcome) : null;
        if (trusted) {
            jdbc.update("INSERT INTO monitor_probe_observation(probe_id,probe_version,run_id,observed_at,metrics_json) "
                            + "VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE probe_version=?,run_id=?,observed_at=?,metrics_json=?",
                    probeId, current.getVersion(), run.id(), observedAt, result, current.getVersion(), run.id(), observedAt, result);
        }
        // Custom Shell is useful for investigation, but its readings are never repair evidence.
        if (legacy && (trusted || customWakeup)) {
            events.publishEvent(observation(current, run.id(), observedAt, outcome.metrics(), trusted));
        }
        return alert;
    }

    private static Outcome scopeChanged() {
        return new Outcome("UNKNOWN", "The plan no longer authorizes this monitor revision",
                "PLAN_SCOPE_CHANGED", Map.of());
    }

    private MonitorObservation observation(MonitorProbe probe, long runId, LocalDateTime at,
                                           Map<String, Metric> metrics, boolean trusted) {
        return new MonitorObservation(probe.getId(), probe.getVersion(), runId, probe.getKind(),
                executor.observationTarget(probe), probe.getTargetAgentId(), probe.getTargetGeneration(), at,
                probe.getAlertJson(), metrics, trusted);
    }

    private static boolean validMetrics(Map<String, Metric> metrics) {
        return metrics != null && metrics.size() <= MonitorProbeHistory.MAX_METRICS_PER_RUN
                && metrics.entrySet().stream().allMatch(entry -> {
            Metric metric = entry.getValue();
            return metric != null && metric.key() != null && metric.key().equals(entry.getKey())
                    && !metric.key().isBlank() && metric.key().length() <= 64 && metric.value() != null
                    && Double.isFinite(metric.value())
                    && (metric.unit() == null || metric.unit().length() <= 32);
        });
    }

    private String writeMetrics(Map<String, Metric> metrics) {
        try {
            return json.writeValueAsString(metrics);
        } catch (Exception invalid) {
            throw new IllegalStateException("Cannot encode monitor metrics", invalid);
        }
    }

    private Map<String, Metric> readMetrics(String metrics) {
        try {
            return json.readValue(metrics, METRICS_TYPE);
        } catch (Exception invalid) {
            throw new IllegalStateException("Cannot decode recorded monitor metrics", invalid);
        }
    }

    private void apply(MonitorProbe probe, ProbeInput input) {
        if (input == null) throw new BusinessException(400, "MONITOR_PROBE_REQUIRED");
        String name = input.name() == null ? "" : input.name().trim();
        if (name.isEmpty() || name.length() > 128) throw new BusinessException(400, "MONITOR_NAME_INVALID");
        String kind = input.kind() == null ? "" : input.kind().trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(kind)) throw new BusinessException(400, "MONITOR_KIND_INVALID");
        String target = input.target() == null ? "" : input.target().trim();
        if ("SHELL".equals(kind) && target.isEmpty() && input.targetAgentId() != null) {
            target = input.targetAgentId().trim();
        }
        if (target.isEmpty() || target.length() > 512) throw new BusinessException(400, "MONITOR_TARGET_INVALID");
        if (("HTTP".equals(kind) || "BANDWIDTH".equals(kind))
                && !target.matches("(?i)^https?://.+")) {
            throw new BusinessException(400, "MONITOR_URL_INVALID");
        }
        if (("PING".equals(kind) || "TCP".equals(kind)) && !HOST.matcher(target).matches()) {
            throw new BusinessException(400, "MONITOR_HOST_INVALID");
        }
        if ("SHELL".equals(kind)) {
            String agentId = input.targetAgentId() == null ? "" : input.targetAgentId().trim();
            if (agentId.isEmpty()) throw new BusinessException(400, "MONITOR_AGENT_REQUIRED");
            long generation = identities.activeGeneration(agentId)
                    .orElseThrow(() -> new BusinessException(400, "MONITOR_AGENT_NOT_ACTIVE"));
            if (input.scriptContent() == null || input.scriptContent().isBlank()) {
                throw new BusinessException(400, "MONITOR_SCRIPT_REQUIRED");
            }
            if (input.scriptContent().length() > 65535) throw new BusinessException(400, "MONITOR_SCRIPT_TOO_LARGE");
            if (probe.isManaged()) managedMetric(input.scriptContent(), input.resultContractJson());
            probe.setTargetAgentId(agentId);
            probe.setTargetGeneration(generation);
            probe.setScriptContent(input.scriptContent());
            probe.setResultContractJson(input.resultContractJson());
            target = agentId;
        } else {
            probe.setTargetAgentId(null);
            probe.setTargetGeneration(null);
            probe.setScriptContent(null);
            probe.setResultContractJson(null);
        }
        probe.setAlertJson(input.alertJson());
        int interval = input.intervalSeconds() == null ? 60 : input.intervalSeconds();
        int timeout = input.timeoutSeconds() == null ? 10 : input.timeoutSeconds();
        if (interval < 5 || interval > 86400) throw new BusinessException(400, "MONITOR_INTERVAL_INVALID");
        if (timeout < 1 || timeout > 120) throw new BusinessException(400, "MONITOR_TIMEOUT_INVALID");
        String config = input.configJson();
        if (config != null && config.length() > 65535) throw new BusinessException(400, "MONITOR_CONFIG_TOO_LARGE");
        for (String value : new String[]{input.resultContractJson(), input.alertJson()}) {
            if (value != null && value.length() > 65535) throw new BusinessException(400, "MONITOR_CONFIG_TOO_LARGE");
        }
        probe.setName(name);
        probe.setKind(kind);
        probe.setEnabled(input.enabled() == null || input.enabled());
        probe.setTarget(target);
        probe.setConfigJson(config);
        probe.setIntervalSeconds(interval);
        probe.setTimeoutSeconds(timeout);
        if ("HTTP".equals(kind) || "BANDWIDTH".equals(kind)) {
            validateHttpTarget(target);
            validateHttpTarget(executor.observationTarget(probe));
        }
        if (input.retentionEnabled() != null) probe.setRetentionEnabled(input.retentionEnabled());
        probe.setRetentionDays(checkedRetentionDays(input.retentionDays(), probe.getRetentionDays()));
    }

    private static void validateHttpTarget(String value) {
        try {
            if (MonitorProbeExecutor.validHttpTarget(URI.create(value))) return;
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "MONITOR_URL_INVALID");
        }
        throw new BusinessException(400, "MONITOR_URL_FORBIDDEN");
    }

    private static int checkedRetentionDays(Integer days, int fallback) {
        if (days == null) return fallback;
        if (days < 1 || days > 365) throw new BusinessException(400, "MONITOR_RETENTION_DAYS_INVALID");
        return days;
    }

    private boolean activeGenerationMatches(MonitorProbe probe) {
        var currentGeneration = identities.activeGeneration(probe.getTargetAgentId());
        return currentGeneration.isPresent() && Objects.equals(currentGeneration.getAsLong(), probe.getTargetGeneration());
    }

    private Outcome dispatchShell(Run run) {
        MonitorProbe probe = run.probe();
        if (!activeGenerationMatches(probe)) {
            return new Outcome("FAILED", "Target generation changed; re-authorize the probe",
                    "TARGET_GENERATION_CHANGED", Map.of());
        }
        TaskCreateRequest request = new TaskCreateRequest();
        request.setName(truncate("[monitor] " + probe.getName(), 128));
        request.setScriptContent(probe.getScriptContent());
        request.setScriptType("shell");
        request.setAgentIds(List.of(probe.getTargetAgentId()));
        request.setTimeoutSeconds(Math.max(5, probe.getTimeoutSeconds()));
        String evidence = MonitorProbeEvidenceVerifier.reference(probe, run.id());
        try {
            tasks.createAndDispatch(request, probe.getCreatedBy(), DispatchAuthority.MONITOR_PROBE, evidence);
            return null;
        } catch (BusinessException blocked) {
            return new Outcome("FAILED",
                    blocked.getMessage(), "DISPATCH_BLOCKED", Map.of());
        }
    }

    private Outcome parseShellOutput(MonitorProbe probe, String raw) {
        String output = raw == null ? "" : raw.trim();
        if (probe.isManaged()) {
            if (output.length() > 128 || !NUMBER.matcher(output).matches()) {
                return new Outcome("FAILED", "Collector result must be a single number", "INVALID_RESULT", Map.of());
            }
            MetricSpec spec = managedMetric(probe.getScriptContent(), probe.getResultContractJson());
            return new Outcome("HEALTHY", "Collector executed", null,
                    Map.of(spec.key(), new Metric(spec.key(), Double.parseDouble(output), spec.unit())));
        }
        Map<String, Metric> metrics = new LinkedHashMap<>();
        try {
            JsonNode contract = json.readTree(probe.getResultContractJson() == null ? "{}" : probe.getResultContractJson());
            JsonNode documented = contract.path("metrics");
            JsonNode parsed = json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(output);
            if (documented.isArray() && !documented.isEmpty()) {
                for (JsonNode item : documented) {
                    String key = item.path("key").asText("");
                    String path = item.path("jsonPath").asText("");
                    JsonNode value = parsed;
                    for (String part : path.replaceFirst("^\\$\\.?", "").split("\\.")) {
                        if (!part.isBlank()) value = value == null ? null : value.path(part);
                    }
                    if (!key.isBlank() && value != null && value.isNumber()) {
                        metrics.put(key, new Metric(key, value.asDouble(),
                                item.path("unit").asText("")));
                    }
                }
            } else {
                if (parsed != null && parsed.isObject()) {
                    parsed.fields().forEachRemaining(entry -> {
                        if (entry.getValue().isNumber()) {
                            metrics.put(entry.getKey(), new Metric(
                                    entry.getKey(), entry.getValue().asDouble(), ""));
                        }
                    });
                } else {
                    double value = Double.parseDouble(output);
                    metrics.put("value", new Metric("value", value, ""));
                }
            }
        } catch (Exception invalid) {
            return new Outcome("FAILED", "Shell result is not valid JSON/number",
                    "INVALID_RESULT", Map.of());
        }
        if (metrics.isEmpty()) {
            return new Outcome("UNHEALTHY", "Shell returned no declared numeric metrics",
                    "MISSING_METRIC", Map.of());
        }
        return new Outcome("HEALTHY", "Shell monitor executed", null, metrics);
    }

    private record MetricSpec(String key, String unit) { }

    private MetricSpec managedMetric(String script, String contract) {
        String unit = MonitorReadOnlyProbeScripts.unitForScript(script).orElse(null);
        if (unit == null) {
            try {
                return customMetric(contract);
            } catch (BusinessException invalidContract) {
                if (MonitorCustomReadOnlyScript.accepts(script)) throw invalidContract;
                throw new BusinessException(400, "MONITOR_COLLECTOR_REQUIRED");
            }
        }
        MetricSpec defaultMetric = new MetricSpec("value", unit);
        if (contract == null || contract.isBlank()) return defaultMetric;
        try {
            JsonNode metrics = json.readTree(contract).path("metrics");
            if (metrics.isMissingNode() || (metrics.isArray() && metrics.isEmpty())) return defaultMetric;
            if (metrics.isArray() && metrics.size() == 1) {
                JsonNode metric = metrics.get(0);
                String key = metric.path("key").asText("");
                String declaredUnit = metric.path("unit").asText("");
                String path = metric.path("jsonPath").asText("");
                if (!key.isBlank() && key.length() <= 64 && (declaredUnit.isEmpty() || declaredUnit.equals(unit))
                        && (path.isEmpty() || path.equals("$"))) {
                    return new MetricSpec(key, unit);
                }
            }
        } catch (Exception invalid) {
            // The collector contract must describe one scalar metric.
        }
        throw new BusinessException(400, "MONITOR_COLLECTOR_CONTRACT_INVALID");
    }

    private MetricSpec customMetric(String contract) {
        try {
            JsonNode metrics = json.readTree(contract).path("metrics");
            if (metrics.isArray() && metrics.size() == 1) {
                JsonNode metric = metrics.get(0);
                String key = metric.path("key").asText("");
                String unit = metric.path("unit").asText("");
                if ("value".equals(key) && unit.length() <= 32 && "$".equals(metric.path("jsonPath").asText())) {
                    return new MetricSpec(key, unit);
                }
            }
        } catch (Exception invalid) {
            // A custom collector must declare the shape of its only numeric value.
        }
        throw new BusinessException(400, "MONITOR_COLLECTOR_CONTRACT_INVALID");
    }

    private record Alert(MonitorProbe probe, String title, String body, NoticeEvent event) { }

    private Alert applyAlert(MonitorProbe probe, Outcome outcome) {
        if (probe.getAlertJson() == null || probe.getAlertJson().isBlank()) return null;
        String metricKey;
        String comparator;
        double threshold;
        try {
            JsonNode alert = json.readTree(probe.getAlertJson());
            metricKey = alert.path("metric").asText("");
            comparator = alert.path("comparator").asText("GT").toUpperCase(Locale.ROOT);
            threshold = alert.path("threshold").asDouble(Double.NaN);
        } catch (Exception invalid) {
            return null;
        }
        var metric = outcome.metrics().get(metricKey);
        if (metric == null || !Double.isFinite(threshold)) return null;
        boolean breach;
        switch (comparator) {
            case "GT" -> breach = metric.value() > threshold;
            case "GTE" -> breach = metric.value() >= threshold;
            case "LT" -> breach = metric.value() < threshold;
            case "LTE" -> breach = metric.value() <= threshold;
            case "EQ" -> breach = Double.compare(metric.value(), threshold) == 0;
            default -> { return null; }
        }
        boolean wasFiring = "FIRING".equals(probe.getAlertState());
        if (breach == wasFiring) return null;
        jdbc.update("UPDATE monitor_probe SET alert_state=? WHERE id=?", breach ? "FIRING" : "RESOLVED", probe.getId());
        var event = NoticeEvent.monitor(!breach, probe.getName(), metricKey, comparator, threshold, metric.value());
        return breach
                ? new Alert(probe, "Monitor alert: " + probe.getName(),
                        metricKey + " " + comparator + " " + threshold + "; current value: " + metric.value(), event)
                : new Alert(probe, "Monitor recovered: " + probe.getName(),
                        metricKey + " is back within the threshold; current value: " + metric.value(), event);
    }

    private void notifyAlert(Alert alert, long runId) {
        MonitorProbe probe = alert.probe();
        if (notifications != null) {
            try {
                notifications.monitorAlert(probe.getCreatedBy(), probe.getId(), alert.title(), alert.body(),
                        "monitor:" + probe.getId() + ":" + runId, alert.event());
            } catch (RuntimeException failure) {
                log.warn("MONITOR_ALERT_NOTIFY_FAILED probe={} exception={}", probe.getId(),
                        failure.getClass().getSimpleName());
            }
        }
        if (channels == null || probe.getAlertJson() == null) return;
        try {
            JsonNode channelsNode = json.readTree(probe.getAlertJson()).path("notifyChannels");
            if (!channelsNode.isArray()) return;
            Set<String> attempted = new HashSet<>();
            for (JsonNode channel : channelsNode) {
                String channelKey = ChannelMessageRouter.normalizeChannelKey(channel.asText());
                if (channelKey.isEmpty() || !attempted.add(channelKey)) continue;
                try {
                    channels.pushMessage(channelKey, alert.title() + "\n" + alert.body());
                } catch (RuntimeException failure) {
                    log.warn("MONITOR_ALERT_CHANNEL_FAILED probe={} exception={}",
                            probe.getId(), failure.getClass().getSimpleName());
                }
            }
        } catch (Exception invalid) {
            log.debug("MONITOR_ALERT_CHANNELS_INVALID probe={}", probe.getId());
        }
    }

    private static String time(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
        shellWorkers.shutdownNow();
    }
}
