package com.easyshell.server.monitor.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.repository.MonitorProbeRepository;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

@Service
public class MonitorProbeService {
    private static final Logger log = LoggerFactory.getLogger(MonitorProbeService.class);
    private static final Set<String> KINDS = Set.of("PING", "TCP", "HTTP", "BANDWIDTH", "SHELL");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._:\\-]{1,255}");

    private final MonitorProbeRepository probes;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final MonitorProbeExecutor executor;
    private final TaskService tasks;
    private final HostIdentityService identities;
    private final ChatNotificationService notifications;
    private final ChannelMessageRouter channels;
    private final ExecutorService workers = Executors.newFixedThreadPool(4, task -> {
        Thread thread = new Thread(task, "monitor-probe");
        thread.setDaemon(true);
        return thread;
    });
    private final Set<Long> running = ConcurrentHashMap.newKeySet();

    public MonitorProbeService(MonitorProbeRepository probes, JdbcTemplate jdbc, ObjectMapper json,
                               MonitorProbeExecutor executor, TaskService tasks,
                               HostIdentityService identities,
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
        this.notifications = notifications;
        this.channels = channels;
    }

    public record ProbeInput(String name, String kind, Boolean enabled, String target,
                             String configJson, Integer intervalSeconds, Integer timeoutSeconds,
                             String targetAgentId, String scriptContent, String resultContractJson,
                             String alertJson) { }

    public record Summary(long total, long enabled, long healthy, long failing, long alerting) { }

    public record RunView(long id, String status, String startedAt, String finishedAt,
                          Long durationMs, String errorCode, String message, String resultJson) { }

    public record PointView(long runId, String metricKey, Double value, String text, String unit, String recordedAt) { }

    public List<MonitorProbe> list() {
        return probes.findAllByOrderByIdDesc();
    }

    public MonitorProbe get(Long id) {
        return probes.findById(id).orElseThrow(() -> new BusinessException(404, "MONITOR_PROBE_NOT_FOUND"));
    }

    public MonitorProbe create(Long userId, ProbeInput input) {
        MonitorProbe probe = new MonitorProbe();
        probe.setCreatedBy(userId);
        apply(probe, input);
        probe.setNextRunAt(LocalDateTime.now());
        return probes.save(probe);
    }

    public MonitorProbe update(Long id, ProbeInput input) {
        MonitorProbe probe = get(id);
        apply(probe, input);
        probe.setAlertState(null);
        probe.setNextRunAt(LocalDateTime.now());
        return probes.save(probe);
    }

    public void delete(Long id) {
        MonitorProbe probe = get(id);
        probes.delete(probe);
        jdbc.update("DELETE FROM monitor_metric_point WHERE probe_id=?", id);
        jdbc.update("DELETE FROM monitor_probe_run WHERE probe_id=?", id);
    }

    public void runNow(Long id) {
        MonitorProbe probe = get(id);
        submit(probe);
    }

    public Summary summary() {
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe", Long.class);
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
                        time(rs.getTimestamp(6))),
                id, key, key, Timestamp.valueOf(from), Timestamp.valueOf(to));
    }

    @Scheduled(fixedDelay = 5000)
    @org.springframework.transaction.annotation.Transactional
    public void tick() {
        LocalDateTime now = LocalDateTime.now();
        List<MonitorProbe> due;
        try {
            due = probes.findDue(now, org.springframework.data.domain.PageRequest.of(0, 20));
        } catch (RuntimeException unavailable) {
            return;
        }
        for (MonitorProbe probe : due) {
            LocalDateTime next = now.plusSeconds(Math.max(5, probe.getIntervalSeconds()));
            if (probes.claim(probe.getId(), next, now) == 1) submit(probe);
        }
    }

    private void submit(MonitorProbe probe) {
        if (!KINDS.contains(probe.getKind()) || !running.add(probe.getId())) return;
        workers.submit(() -> {
            try {
                execute(probe);
            } finally {
                running.remove(probe.getId());
            }
        });
    }

    private void execute(MonitorProbe probe) {
        long started = System.currentTimeMillis();
        long runId = createRun(probe.getId());
        try {
            MonitorProbeExecutor.Outcome outcome = "SHELL".equals(probe.getKind())
                    ? executeShell(probe) : executor.execute(probe);
            for (var entry : outcome.metrics().entrySet()) {
                var metric = entry.getValue();
                jdbc.update("INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit) "
                                + "VALUES(?,?,?,?,?)",
                        probe.getId(), runId, metric.key(), metric.value(), metric.unit());
            }
            String result = json.writeValueAsString(outcome.metrics());
            finishRun(runId, outcome.status(), System.currentTimeMillis() - started,
                    outcome.errorCode(), outcome.message(), result);
            touchProbe(probe.getId(), outcome.status());
            applyAlert(probe, outcome);
        } catch (Exception failure) {
            log.warn("MONITOR_PROBE_FAILED probe={} kind={} exception={}", probe.getId(), probe.getKind(),
                    failure.getClass().getSimpleName());
            finishRun(runId, "FAILED", System.currentTimeMillis() - started,
                    "EXECUTION_FAILED", failure.getClass().getSimpleName(), null);
            touchProbe(probe.getId(), "FAILED");
        }
    }

    private long createRun(Long probeId) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO monitor_probe_run(probe_id,status,started_at) VALUES(?, 'RUNNING', NOW(6))",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, probeId);
            return ps;
        }, key);
        Number id = key.getKey();
        return id == null ? 0L : id.longValue();
    }

    private void finishRun(long runId, String status, long durationMs, String errorCode,
                           String message, String resultJson) {
        jdbc.update("UPDATE monitor_probe_run SET status=?,finished_at=NOW(6),duration_ms=?,"
                        + "error_code=?,message=?,result_json=? WHERE id=?",
                status, durationMs, truncate(errorCode, 64), truncate(message, 1024), resultJson, runId);
    }

    private void touchProbe(Long probeId, String status) {
        jdbc.update("UPDATE monitor_probe SET last_run_at=NOW(6),last_status=?,updated_at=NOW(6) WHERE id=?",
                truncate(status, 24), probeId);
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
        try {
            java.net.URI uri = java.net.URI.create(target);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(java.util.Locale.ROOT);
            if (("HTTP".equals(kind) || "BANDWIDTH".equals(kind))
                    && ("169.254.169.254".equals(host) || "metadata.google.internal".equals(host))) {
                throw new BusinessException(400, "MONITOR_URL_FORBIDDEN");
            }
        } catch (IllegalArgumentException ignored) {
            // Relative target is validated by the kind-specific checks above.
        }
        probe.setName(name);
        probe.setKind(kind);
        probe.setEnabled(input.enabled() == null || input.enabled());
        probe.setTarget(target);
        probe.setConfigJson(config);
        probe.setIntervalSeconds(interval);
        probe.setTimeoutSeconds(timeout);
    }

    private MonitorProbeExecutor.Outcome executeShell(MonitorProbe probe) throws Exception {
        var currentGeneration = identities.activeGeneration(probe.getTargetAgentId());
        if (currentGeneration.isEmpty() || probe.getTargetGeneration() == null
                || currentGeneration.getAsLong() != probe.getTargetGeneration()) {
            return new MonitorProbeExecutor.Outcome("FAILED", "Target generation changed; re-authorize the probe",
                    "TARGET_GENERATION_CHANGED", Map.of());
        }
        TaskCreateRequest request = new TaskCreateRequest();
        request.setName("[monitor] " + probe.getName());
        request.setScriptContent(probe.getScriptContent());
        request.setScriptType("shell");
        request.setAgentIds(List.of(probe.getTargetAgentId()));
        request.setTimeoutSeconds(Math.max(5, probe.getTimeoutSeconds()));
        String evidence = "monitor_probe:" + probe.getId() + ":" + probe.getTargetAgentId()
                + ":" + probe.getTargetGeneration() + ":"
                + MonitorProbeEvidenceVerifier.sha256(probe.getScriptContent());
        String taskId;
        try {
            var task = tasks.createAndDispatch(request, probe.getCreatedBy(),
                    DispatchAuthority.MONITOR_PROBE, evidence);
            taskId = task.getId();
        } catch (BusinessException blocked) {
            return new MonitorProbeExecutor.Outcome("FAILED",
                    blocked.getMessage(), "DISPATCH_BLOCKED", Map.of());
        }
        long deadline = System.currentTimeMillis() + (probe.getTimeoutSeconds() + 15L) * 1000;
        List<com.easyshell.server.model.entity.Job> jobs = List.of();
        while (System.currentTimeMillis() < deadline) {
            var detail = tasks.getTaskDetail(taskId);
            jobs = detail.getJobs() == null ? List.of() : detail.getJobs();
            if (detail.getTask() != null && detail.getTask().getStatus() != null
                    && detail.getTask().getStatus() >= 2 && jobs.stream().allMatch(job -> job.getStatus() >= 2)) {
                break;
            }
            Thread.sleep(1000);
        }
        if (jobs.isEmpty()) {
            return new MonitorProbeExecutor.Outcome("UNKNOWN", "Monitor task did not return a result",
                    "TASK_TIMEOUT", Map.of());
        }
        var job = jobs.get(0);
        if (job.getStatus() != null && job.getStatus() != 2) {
            String status = job.getStatus() == 4 || job.getStatus() == 6 ? "UNKNOWN" : "FAILED";
            return new MonitorProbeExecutor.Outcome(status, "Monitor task ended with status " + job.getStatus(),
                    "TASK_" + job.getStatus(), Map.of());
        }
        return parseShellOutput(probe, job);
    }

    private MonitorProbeExecutor.Outcome parseShellOutput(MonitorProbe probe,
                                                           com.easyshell.server.model.entity.Job job) {
        String output = job.getOutput() == null ? "" : job.getOutput().trim();
        Map<String, MonitorProbeExecutor.Metric> metrics = new LinkedHashMap<>();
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
                        metrics.put(key, new MonitorProbeExecutor.Metric(key, value.asDouble(),
                                item.path("unit").asText("")));
                    }
                }
            } else {
                JsonNode parsed = json.readTree(output);
                if (parsed != null && parsed.isObject()) {
                    parsed.fields().forEachRemaining(entry -> {
                        if (entry.getValue().isNumber()) {
                            metrics.put(entry.getKey(), new MonitorProbeExecutor.Metric(
                                    entry.getKey(), entry.getValue().asDouble(), ""));
                        }
                    });
                } else {
                    double value = Double.parseDouble(output);
                    metrics.put("value", new MonitorProbeExecutor.Metric("value", value, ""));
                }
            }
        } catch (Exception invalid) {
            return new MonitorProbeExecutor.Outcome("FAILED", "Shell result is not valid JSON/number",
                    "INVALID_RESULT", Map.of());
        }
        if (metrics.isEmpty()) {
            return new MonitorProbeExecutor.Outcome("UNHEALTHY", "Shell returned no declared numeric metrics",
                    "MISSING_METRIC", Map.of());
        }
        boolean healthy = job.getExitCode() == null || job.getExitCode() == 0;
        return new MonitorProbeExecutor.Outcome(healthy ? "HEALTHY" : "UNHEALTHY",
                "Shell monitor executed", healthy ? null : "EXIT_CODE", metrics);
    }

    private void applyAlert(MonitorProbe probe, MonitorProbeExecutor.Outcome outcome) {
        if (probe.getAlertJson() == null || probe.getAlertJson().isBlank() || outcome.metrics().isEmpty()) return;
        try {
            JsonNode alert = json.readTree(probe.getAlertJson());
            String metricKey = alert.path("metric").asText("");
            String comparator = alert.path("comparator").asText("GT").toUpperCase(Locale.ROOT);
            double threshold = alert.path("threshold").asDouble();
            var metric = outcome.metrics().get(metricKey);
            if (metric == null || metric.value() == null) return;
            boolean breach = switch (comparator) {
                case "GT" -> metric.value() > threshold;
                case "GTE" -> metric.value() >= threshold;
                case "LT" -> metric.value() < threshold;
                case "LTE" -> metric.value() <= threshold;
                case "EQ" -> Double.compare(metric.value(), threshold) == 0;
                default -> false;
            };
            String previous = probe.getAlertState();
            if (breach && !"FIRING".equals(previous)) {
                jdbc.update("UPDATE monitor_probe SET alert_state='FIRING',updated_at=NOW(6) WHERE id=?",
                        probe.getId());
                notifyAlert(probe, "监控告警: " + probe.getName(),
                        metricKey + " " + comparator + " " + threshold + "，当前 " + metric.value());
            } else if (!breach && "FIRING".equals(previous)) {
                jdbc.update("UPDATE monitor_probe SET alert_state='RESOLVED',updated_at=NOW(6) WHERE id=?",
                        probe.getId());
                notifyAlert(probe, "监控恢复: " + probe.getName(),
                        metricKey + " 已恢复到阈值内，当前 " + metric.value());
            }
        } catch (Exception failure) {
            log.warn("MONITOR_ALERT_EVALUATION_FAILED probe={} exception={}", probe.getId(),
                    failure.getClass().getSimpleName());
        }
    }

    private void notifyAlert(MonitorProbe probe, String title, String body) {
        if (notifications != null) {
            try {
                notifications.monitorAlert(probe.getCreatedBy(), probe.getId(), title, body,
                        "monitor:" + probe.getId() + ":" + probe.getAlertState());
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
