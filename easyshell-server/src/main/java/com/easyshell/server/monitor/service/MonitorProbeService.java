package com.easyshell.server.monitor.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.ops.AiOpsManagedProbeAccess;
import com.easyshell.server.ai.ops.AiOpsNativeMonitorAccess;
import com.easyshell.server.ai.service.ChatNotificationService;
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
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Service
public class MonitorProbeService {
    private static final Logger log = LoggerFactory.getLogger(MonitorProbeService.class);
    private static final Set<String> KINDS = Set.of("PING", "TCP", "HTTP", "BANDWIDTH", "SHELL");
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
    private final Set<Long> running = ConcurrentHashMap.newKeySet();

    public MonitorProbeService(MonitorProbeRepository probes, JdbcTemplate jdbc, ObjectMapper json,
                               MonitorProbeExecutor executor, TaskService tasks,
                               HostIdentityService identities, MonitorProbeHistory history,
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
        if (!probe.isManaged()) return true;
        if (MonitorObservation.NETWORK_KINDS.contains(probe.getKind())) {
            return nativeAccess != null && nativeAccess.permits(probe.getId(), probe.getVersion());
        }
        if (!customCollector(probe)) return true;
        if (managedAccess == null) return false;
        long id = probe.getId();
        long version = probe.getVersion();
        long actor = probe.getCreatedBy();
        String agent = probe.getTargetAgentId();
        long generation = probe.getTargetGeneration();
        boolean inScope = completing ? managedAccess.permitsAtSend(id, version, actor, agent, generation)
                : managedAccess.permits(id, version, actor, agent, generation);
        return inScope && (MonitorCustomReadOnlyScript.accepts(probe.getScriptContent())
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
        probe.setNextRunAt(LocalDateTime.now());
        return probes.save(probe);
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

    private MonitorProbe update(MonitorProbe probe, ProbeInput input) {
        apply(probe, input);
        probe.setAlertState(null);
        probe.setNextRunAt(LocalDateTime.now());
        return probes.saveAndFlush(probe);
    }

    @Transactional
    public void retireManaged(Long id) {
        retire(requireManaged(locked(id)));
    }

    private void retire(MonitorProbe probe) {
        if (probe.getRetiredAt() != null) return;
        probe.setRetiredAt(LocalDateTime.now());
        probe.setEnabled(false);
        probe.setNextRunAt(null);
        probe.setAlertState(null);
        probes.saveAndFlush(probe);
    }

    @Transactional
    public void delete(Long id) {
        MonitorProbe probe = locked(id);
        requireManual(probe);
        probes.delete(probe);
        jdbc.update("DELETE FROM monitor_metric_point WHERE probe_id=?", id);
        jdbc.update("DELETE FROM monitor_probe_run WHERE probe_id=?", id);
        jdbc.update("DELETE FROM monitor_probe_observation WHERE probe_id=?", id);
        jdbc.update("DELETE FROM monitor_probe_trend WHERE probe_id=?", id);
    }

    public void runNow(Long id) {
        runNow(id, null);
    }

    public void runNow(Long id, Long expectedVersion) {
        MonitorProbe probe = get(id);
        if (probe.getRetiredAt() != null) throw notFound();
        if (!scopeAllows(probe) || expectedVersion != null && !expectedVersion.equals(probe.getVersion())) {
            throw new BusinessException(409, "MONITOR_PLAN_SCOPE_CHANGED");
        }
        if (!submit(id, true, expectedVersion, null, false)) throw new BusinessException(429, "MONITOR_WORKERS_BUSY");
    }

    /** Queue only the first trial for this disabled revision. A durable, even unknown, start is never replayed. */
    public void runApprovedTrial(long id, long expectedVersion) {
        if (!submit(id, true, expectedVersion, null, true)) throw new BusinessException(429, "MONITOR_WORKERS_BUSY");
    }

    /** A verified job requests fresh data from the exact monitored revision used in its approval. */
    public void requestRetest(long probeId, long version, LocalDateTime after) {
        var retest = new Retest(version, after);
        if (retestDue(probeId, retest, LocalDateTime.now())) submit(probeId, true, version, retest, false);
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
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe WHERE retired_at IS NULL", Long.class);
        Long enabled = jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe WHERE enabled=TRUE", Long.class);
        Long failing = jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe WHERE enabled=TRUE "
                + "AND last_status IN ('FAILED','UNKNOWN','UNHEALTHY','STALE')", Long.class);
        Long healthy = jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe WHERE enabled=TRUE "
                + "AND last_status='HEALTHY'", Long.class);
        Long alerting = jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe WHERE enabled=TRUE "
                + "AND alert_state='FIRING'", Long.class);
        return new Summary(value(total), value(enabled), value(healthy), value(failing), value(alerting));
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

    @Scheduled(fixedDelay = 5000)
    public void tick() {
        for (Long id : probes.findDue(LocalDateTime.now(), PageRequest.of(0, WORKER_COUNT + QUEUE_CAPACITY))) {
            if (!submit(id, false, null, null, false)) break;
        }
    }

    private boolean submit(Long id, boolean manual, Long expectedVersion, Retest retest, boolean firstTrial) {
        if (!running.add(id)) return true;
        try {
            workers.execute(() -> {
                try {
                    Run run = transaction.execute(status -> startRun(id, manual, expectedVersion, retest, firstTrial));
                    if (run != null) execute(run);
                } catch (RuntimeException failure) {
                    log.warn("MONITOR_RUN_FAILED probe={}", id, failure);
                } finally {
                    running.remove(id);
                }
            });
            return true;
        } catch (RejectedExecutionException busy) {
            running.remove(id);
            return false;
        }
    }

    private record Run(long id, MonitorProbe probe) { }
    private record Retest(long version, LocalDateTime after) { }

    private void execute(Run run) {
        MonitorProbe probe = run.probe();
        long started = System.nanoTime();
        Outcome outcome;
        try {
            if (!scopeAllows(probe)) {
                outcome = scopeChanged();
            } else {
                outcome = "SHELL".equals(probe.getKind())
                        ? executeShell(probe) : executor.execute(probe);
            }
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("MONITOR_PROBE_FAILED probe={} kind={} exception={}", probe.getId(), probe.getKind(),
                    failure.getClass().getSimpleName());
            outcome = new Outcome("FAILED", failure.getClass().getSimpleName(), "EXECUTION_FAILED", Map.of());
        }
        if (!validMetrics(outcome.metrics())) outcome = new Outcome("FAILED", "Invalid metrics", "INVALID_METRICS", Map.of());
        LocalDateTime observedAt = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        try {
            persistCompletion(run, outcome, observedAt, duration);
        } catch (RuntimeException failure) {
            log.warn("MONITOR_COMPLETION_FAILED probe={} run={}", probe.getId(), run.id(), failure);
            persistCompletion(run, new Outcome("UNKNOWN", "Observation transaction failed", "COMPLETION_FAILED", Map.of()),
                    observedAt, duration);
        }
    }

    private Run startRun(Long id, boolean manual, Long expectedVersion, Retest retest, boolean firstTrial) {
        MonitorProbe probe = probes.findLocked(id).orElse(null);
        LocalDateTime now = LocalDateTime.now();
        if (probe == null || probe.getRetiredAt() != null || (!manual && (!probe.isEnabled()
                || (probe.getNextRunAt() != null && probe.getNextRunAt().isAfter(now))))) return null;
        if (!scopeAllows(probe) || expectedVersion != null && !expectedVersion.equals(probe.getVersion())) return null;
        if (firstTrial && (probe.isEnabled() || !customCollector(probe) || !jdbc.queryForList("""
                SELECT id FROM monitor_probe_run WHERE probe_id=? AND probe_version=? LIMIT 1
                """, Long.class, id, expectedVersion).isEmpty())) return null;
        if (retest != null && (!probe.isEnabled() || probe.getVersion() != retest.version() || !retestDue(id, retest, now))) {
            return null;
        }

        jdbc.update("UPDATE monitor_probe_run SET status='UNKNOWN',finished_at=?,error_code='RUN_LEASE_EXPIRED',lease_until=NULL "
                + "WHERE probe_id=? AND status='RUNNING' AND (lease_until IS NULL OR lease_until<=?)", now, id, now);
        if (!jdbc.queryForList("SELECT id FROM monitor_probe_run WHERE probe_id=? AND status='RUNNING' LIMIT 1", Long.class, id)
                .isEmpty()) return null;

        if (!manual) {
            jdbc.update("UPDATE monitor_probe SET next_run_at=? WHERE id=?", now.plusSeconds(probe.getIntervalSeconds()), id);
        }
        long timeout = ("TCP".equals(probe.getKind()) ? 10L : 1L) * probe.getTimeoutSeconds() + 60;
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO monitor_probe_run(probe_id,probe_version,status,started_at,lease_until) "
                            + "VALUES(?,?,'RUNNING',?,?)",
                    new String[]{"id"});
            ps.setLong(1, id);
            ps.setLong(2, probe.getVersion());
            ps.setObject(3, now);
            ps.setObject(4, now.plusSeconds(timeout));
            return ps;
        }, key);
        return new Run(Objects.requireNonNull(key.getKey()).longValue(), probe);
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

    private void persistCompletion(Run run, Outcome outcome, LocalDateTime observedAt, long duration) {
        for (int attempt = 1; ; attempt++) {
            try {
                Alert alert = transaction.execute(status -> complete(run, outcome, observedAt, duration));
                if (alert != null) notifyAlert(alert.probe(), alert.title(), alert.body(), run.id());
                return;
            } catch (ConcurrencyFailureException conflict) {
                if (attempt == 3) throw conflict;
            }
        }
    }

    private Alert complete(Run run, Outcome outcome, LocalDateTime observedAt, long duration) {
        MonitorProbe sampled = run.probe();
        boolean shell = "SHELL".equals(sampled.getKind());
        boolean measured = !outcome.metrics().isEmpty() && ("HEALTHY".equals(outcome.status())
                || (MonitorObservation.NETWORK_KINDS.contains(sampled.getKind()) && "UNHEALTHY".equals(outcome.status())));
        // Task dispatch also locks the target identity before the probe row.
        if (shell && measured && sampled.isManaged()) {
            var identity = identities.lock(sampled.getTargetAgentId());
            if (!identity.active() || !Objects.equals(identity.generation(), sampled.getTargetGeneration())) {
                outcome = new Outcome("UNKNOWN", "Target generation changed", "TARGET_GENERATION_CHANGED", Map.of());
                measured = false;
            }
        }
        MonitorProbe current = probes.findLocked(sampled.getId()).orElse(null);
        if (current == null) return null;
        boolean currentVersion = current.getRetiredAt() == null && current.getVersion().equals(sampled.getVersion());
        if (!currentVersion) {
            outcome = new Outcome("UNKNOWN", "Probe changed while sampling", "PROBE_CHANGED", Map.of());
            measured = false;
        } else if (!scopeAllows(current, true)) {
            outcome = scopeChanged();
            measured = false;
        }
        boolean trusted = measured && current.isEnabled()
                && (!shell || (current.isManaged() && MonitorReadOnlyProbeScripts.contains(current.getScriptContent())));
        boolean customWakeup = measured && current.isEnabled() && customCollector(current);

        String result = writeMetrics(outcome.metrics());
        if (jdbc.update("UPDATE monitor_probe_run SET status=?,finished_at=?,duration_ms=?,error_code=?,message=?,"
                        + "result_json=?,trusted=?,lease_until=NULL WHERE id=? AND status='RUNNING'",
                outcome.status(), observedAt, duration, truncate(outcome.errorCode(), 64), truncate(outcome.message(), 1024),
                result, trusted, run.id()) != 1) return null;
        long probeId = current.getId();
        for (Metric metric : outcome.metrics().values()) {
            jdbc.update("INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit,recorded_at) "
                            + "VALUES(?,?,?,?,?,?)", probeId, run.id(), metric.key(), metric.value(), metric.unit(), observedAt);
            if (measured) history.recordTrend(probeId, current.getVersion(), observedAt, metric);
        }
        history.trimRaw(probeId);
        if (!currentVersion) return null;

        jdbc.update("UPDATE monitor_probe SET last_run_at=?,last_status=?,updated_at=? WHERE id=?",
                observedAt, outcome.status(), observedAt, probeId);
        // Managed draft trials supply measurements for validation, without notifying or waking AI.
        Alert alert = measured && (!current.isManaged() || current.isEnabled()) ? applyAlert(current, outcome) : null;
        if (trusted) {
            jdbc.update("INSERT INTO monitor_probe_observation(probe_id,probe_version,run_id,observed_at,metrics_json) "
                            + "VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE probe_version=?,run_id=?,observed_at=?,metrics_json=?",
                    probeId, current.getVersion(), run.id(), observedAt, result, current.getVersion(), run.id(), observedAt, result);
        }
        // Custom Shell is useful for investigation, but its readings are never repair evidence.
        if (trusted || customWakeup) {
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

    private Outcome executeShell(MonitorProbe probe) throws Exception {
        if (!activeGenerationMatches(probe)) {
            return new Outcome("FAILED", "Target generation changed; re-authorize the probe",
                    "TARGET_GENERATION_CHANGED", Map.of());
        }
        TaskCreateRequest request = new TaskCreateRequest();
        request.setName("[monitor] " + probe.getName());
        request.setScriptContent(probe.getScriptContent());
        request.setScriptType("shell");
        request.setAgentIds(List.of(probe.getTargetAgentId()));
        request.setTimeoutSeconds(Math.max(5, probe.getTimeoutSeconds()));
        String evidence = MonitorProbeEvidenceVerifier.reference(probe);
        String taskId;
        try {
            var task = tasks.createAndDispatch(request, probe.getCreatedBy(),
                    DispatchAuthority.MONITOR_PROBE, evidence);
            taskId = task.getId();
        } catch (BusinessException blocked) {
            return new Outcome("FAILED",
                    blocked.getMessage(), "DISPATCH_BLOCKED", Map.of());
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(request.getTimeoutSeconds() + 15L);
        List<com.easyshell.server.model.entity.Job> jobs = List.of();
        while (System.nanoTime() < deadline) {
            var detail = tasks.getTaskDetail(taskId);
            jobs = detail.getJobs() == null ? List.of() : detail.getJobs();
            if (detail.getTask() != null && detail.getTask().getStatus() != null
                    && detail.getTask().getStatus() >= 2
                    && jobs.stream().allMatch(job -> job.getStatus() != null && job.getStatus() >= 2)) {
                break;
            }
            Thread.sleep(1000);
        }
        if (jobs.size() != 1) {
            return new Outcome("UNKNOWN", "Monitor task did not return one result",
                    "TASK_TIMEOUT", Map.of());
        }
        var job = jobs.get(0);
        if (!probe.getTargetAgentId().equals(job.getAgentId())
                || !Objects.equals(probe.getTargetGeneration(), job.getTargetGeneration())) {
            return new Outcome("UNKNOWN", "Monitor result was not for the expected target", "JOB_TARGET_CHANGED", Map.of());
        }
        if (!Objects.equals(job.getStatus(), 2)) {
            String status = job.getStatus() == null || Set.of(0, 1, 4, 6).contains(job.getStatus()) ? "UNKNOWN" : "FAILED";
            return new Outcome(status, "Monitor task ended with status " + job.getStatus(),
                    "TASK_" + job.getStatus(), Map.of());
        }
        return parseShellOutput(probe, job);
    }

    private Outcome parseShellOutput(MonitorProbe probe, com.easyshell.server.model.entity.Job job) {
        String output = job.getOutput() == null ? "" : job.getOutput().trim();
        if (probe.isManaged()) {
            if (!Objects.equals(job.getExitCode(), 0)) {
                return new Outcome("FAILED", "Collector did not report exit code zero", "EXIT_CODE", Map.of());
            }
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
            if (documented.isArray() && !documented.isEmpty()) {
                for (JsonNode item : documented) {
                    String key = item.path("key").asText("");
                    String path = item.path("jsonPath").asText("");
                    JsonNode value = json.readTree(output);
                    for (String part : path.replaceFirst("^\\$\\.?", "").split("\\.")) {
                        if (!part.isBlank()) value = value == null ? null : value.path(part);
                    }
                    if (!key.isBlank() && value != null && value.isNumber()) {
                        metrics.put(key, new Metric(key, value.asDouble(),
                                item.path("unit").asText("")));
                    }
                }
            } else {
                JsonNode parsed = json.readTree(output);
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
        boolean healthy = job.getExitCode() == null || job.getExitCode() == 0;
        return new Outcome(healthy ? "HEALTHY" : "UNHEALTHY",
                "Shell monitor executed", healthy ? null : "EXIT_CODE", metrics);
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

    private record Alert(MonitorProbe probe, String title, String body) { }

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
        return breach
                ? new Alert(probe, "Monitor alert: " + probe.getName(),
                        metricKey + " " + comparator + " " + threshold + "; current value: " + metric.value())
                : new Alert(probe, "Monitor recovered: " + probe.getName(),
                        metricKey + " is back within the threshold; current value: " + metric.value());
    }

    private void notifyAlert(MonitorProbe probe, String title, String body, long runId) {
        if (notifications != null) {
            try {
                notifications.monitorAlert(probe.getCreatedBy(), probe.getId(), title, body,
                        "monitor:" + probe.getId() + ":" + runId);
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
                    channels.pushMessage(channelKey, title + "\n" + body);
                } catch (RuntimeException failure) {
                    log.warn("MONITOR_ALERT_CHANNEL_FAILED probe={} exception={}",
                            probe.getId(), failure.getClass().getSimpleName());
                }
            }
        } catch (Exception invalid) {
            log.debug("MONITOR_ALERT_CHANNELS_INVALID probe={}", probe.getId());
        }
    }

    private static long value(Long value) {
        return value == null ? 0 : value;
    }

    private static String time(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime().toString();
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
