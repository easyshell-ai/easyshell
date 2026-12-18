package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Binding;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Scope;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Reads actual monitor runs and metric points; the model supplies predicates, not measurements. */
@Component
class AiOpsRepairEvidence {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    AiOpsRepairEvidence(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public enum Operator {
        GT, GTE, LT, LTE, EQ;

        boolean matches(double value, double threshold) {
            return switch (this) {
                case GT -> value > threshold;
                case GTE -> value >= threshold;
                case LT -> value < threshold;
                case LTE -> value <= threshold;
                case EQ -> Double.compare(value, threshold) == 0;
            };
        }
    }

    public record Condition(long probeId, String metric, Operator operator, double threshold) {}
    record Predicate(Condition condition, long version, String unit, String sourceKey) {}
    record Sample(long probeId, long version, long runId, String kind, String target,
                  String agentId, Long generation, String metric, double value, String unit, String sourceKey,
                  LocalDateTime startedAt, LocalDateTime observedAt) {}
    record Frozen(long triggerProbeId, String triggerMetric, List<Predicate> before, List<Predicate> after, List<Sample> baseline) {
        boolean hasIndependentCause() {
            var trigger = before.stream().filter(p -> p.condition().probeId() == triggerProbeId
                    && p.condition().metric().equals(triggerMetric)).findFirst().orElse(null);
            if (trigger == null || trigger.sourceKey() == null) return false;
            return before.stream().anyMatch(candidate -> candidate.condition().probeId() != triggerProbeId
                    && candidate.sourceKey() != null && !candidate.sourceKey().equals(trigger.sourceKey())
                    && narrowsMetricRange(candidate));
        }

        private boolean narrowsMetricRange(Predicate candidate) {
            var condition = candidate.condition();
            boolean httpStatus = "status_code".equals(condition.metric());
            double min = httpStatus ? 100 : 0;
            double max = httpStatus ? 599 : "%".equals(candidate.unit()) ? 100 : Double.POSITIVE_INFINITY;
            return !condition.operator().matches(min, condition.threshold())
                    || !condition.operator().matches(max, condition.threshold());
        }
    }
    private record MetricKey(long probeId, String metric) {
        MetricKey(Condition condition) { this(condition.probeId(), condition.metric()); }
    }

    Frozen freeze(Binding binding, Scope scope, List<Condition> before, List<Condition> after) {
        requireTrigger(scope, before);
        requireTrigger(scope, after);
        var requested = new LinkedHashMap<MetricKey, Long>();
        collect(scope, before, requested);
        collect(scope, after, requested);
        var baseline = latest(binding, requested);
        var prerequisites = freezeConditions(scope, before, baseline);
        var postconditions = freezeConditions(scope, after, baseline);
        if (prerequisites.stream().anyMatch(predicate -> !matches(predicate, baseline))) {
            throw unavailable("Repair prerequisite no longer holds");
        }
        if (postconditions.stream().allMatch(predicate -> matches(predicate, baseline))) {
            throw unavailable("Repair postconditions already met");
        }
        return new Frozen(scope.triggerProbeId(), scope.triggerMetric(), prerequisites, postconditions,
                requested.keySet().stream().map(baseline::get).toList());
    }

    private boolean matches(Predicate predicate, Map<MetricKey, Sample> baseline) {
        var condition = predicate.condition();
        return condition.operator().matches(baseline.get(new MetricKey(condition)).value(), condition.threshold());
    }

    private void requireTrigger(Scope scope, List<Condition> conditions) {
        if (conditions == null || conditions.isEmpty() || conditions.size() > 8 || conditions.stream().noneMatch(
                condition -> condition != null && condition.probeId() == scope.triggerProbeId()
                        && Objects.equals(condition.metric(), scope.triggerMetric()))) {
            throw unavailable("Include the incident trigger metric in both condition sets");
        }
    }

    private void collect(Scope scope, List<Condition> conditions, Map<MetricKey, Long> requested) {
        var keys = new HashSet<MetricKey>();
        for (var condition : conditions) {
            if (condition == null || condition.metric() == null || condition.metric().isBlank()
                    || condition.metric().length() > 64 || condition.operator() == null
                    || !Double.isFinite(condition.threshold()) || !keys.add(new MetricKey(condition))) {
                throw unavailable("Invalid or duplicate repair predicate");
            }
            Long version = scope.probeVersions().get(condition.probeId());
            if (version == null) throw unavailable("Monitor probe is outside incident scope");
            requested.put(new MetricKey(condition), version);
        }
    }

    private List<Predicate> freezeConditions(Scope scope, List<Condition> conditions, Map<MetricKey, Sample> baseline) {
        var result = new ArrayList<Predicate>();
        for (var condition : conditions) {
            var sample = baseline.get(new MetricKey(condition));
            if (sample == null || sample.observedAt().isBefore(scope.startedAt())) throw unavailable("Fresh verified sample required");
            result.add(new Predicate(condition, sample.version(), sample.unit(), sample.sourceKey()));
        }
        return result.stream().sorted(Comparator.comparingLong((Predicate entry) -> entry.condition().probeId())
                .thenComparing(entry -> entry.condition().metric())).toList();
    }

    void lockProbesForSend(Frozen frozen) {
        java.util.stream.Stream.concat(frozen.before().stream(), frozen.after().stream())
                .map(predicate -> predicate.condition().probeId()).distinct().sorted().forEach(probeId -> {
                    if (jdbc.queryForList("SELECT id FROM monitor_probe WHERE id=? FOR UPDATE SKIP LOCKED",
                            Long.class, probeId).isEmpty()) throw unavailable("Repair monitor changed or busy");
                });
    }

    List<Sample> checkPreconditions(Binding binding, Scope scope, Frozen frozen) {
        Frozen current = freeze(binding, scope, frozen.before().stream().map(Predicate::condition).toList(),
                frozen.after().stream().map(Predicate::condition).toList());
        if (frozen.triggerProbeId() != current.triggerProbeId() || !frozen.triggerMetric().equals(current.triggerMetric())
                || !frozen.before().equals(current.before()) || !frozen.after().equals(current.after())) {
            throw unavailable("Repair monitor version, source or measurement unit changed");
        }
        return current.baseline();
    }

    List<Sample> checkPostconditions(Binding binding, Scope scope, Frozen frozen, LocalDateTime receiptAt) {
        var requested = new LinkedHashMap<MetricKey, Long>();
        for (var predicate : frozen.after()) {
            var condition = predicate.condition();
            if (!Objects.equals(scope.probeVersions().get(condition.probeId()), predicate.version())) return List.of();
            requested.put(new MetricKey(condition), predicate.version());
        }
        var latest = latest(binding, requested);
        var samples = new ArrayList<Sample>();
        for (var predicate : frozen.after()) {
            var condition = predicate.condition();
            var sample = latest.get(new MetricKey(condition));
            if (sample == null || !sample.startedAt().isAfter(receiptAt)
                    || !Objects.equals(sample.unit(), predicate.unit())
                    || !Objects.equals(sample.sourceKey(), predicate.sourceKey())
                    || !condition.operator().matches(sample.value(), condition.threshold())) return List.of();
            samples.add(sample);
        }
        return List.copyOf(samples);
    }

    private Map<MetricKey, Sample> latest(Binding binding, Map<MetricKey, Long> requested) {
        if (requested.isEmpty()) return Map.of();
        var args = new ArrayList<Object>();
        var probes = requested.keySet().stream().map(MetricKey::probeId).distinct().toList();
        args.addAll(probes);
        requested.forEach((key, version) -> {
            args.add(key.probeId());
            args.add(version);
            args.add(key.metric());
        });
        var samples = new HashMap<MetricKey, Sample>();
        // H2 2.3 cannot plan a tuple IN predicate spanning both probe and metric tables.
        var filter = String.join(" OR ", Collections.nCopies(requested.size(), "(p.id=? AND p.version=? AND m.metric_key=?)"));
        // Select the latest completed run, including failures, before testing trust. Never fall
        // back to old measurements when a newer attempt has failed or has different metrics.
        jdbc.query("""
                SELECT p.id AS probe_id,p.version,p.kind,p.target,p.target_agent_id,p.target_generation,
                       p.interval_seconds,p.managed,p.config_json,p.script_content,
                       r.id,r.started_at,r.finished_at,r.trusted,m.metric_key,m.value_double,m.unit,
                       COUNT(*) OVER (PARTITION BY p.id,m.metric_key) AS point_count
                  FROM monitor_probe p
                  JOIN monitor_probe_run r ON r.id=(
                        SELECT cr.id FROM monitor_probe_run cr
                         WHERE cr.probe_id=p.id AND cr.probe_version=p.version AND cr.finished_at IS NOT NULL
                         ORDER BY cr.id DESC LIMIT 1)
                  JOIN monitor_metric_point m ON m.probe_id=p.id AND m.run_id=r.id
                 WHERE p.id IN (%s) AND p.enabled=TRUE AND p.retired_at IS NULL AND r.status IN ('HEALTHY','UNHEALTHY')
                   AND (%s)
                """.formatted(String.join(",", Collections.nCopies(probes.size(), "?")), filter), rs -> {
            var key = new MetricKey(rs.getLong("probe_id"), rs.getString("metric_key"));
            long version = rs.getLong("version");
            if (rs.getLong("point_count") != 1 || !Objects.equals(requested.get(key), version)) return;
            Long generation = rs.getObject("target_generation", Long.class);
            String agent = rs.getString("target_agent_id");
            String kind = rs.getString("kind");
            String target = rs.getString("target");
            Double value = rs.getObject("value_double", Double.class);
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime finished = rs.getObject("finished_at", LocalDateTime.class);
            int freshness = Math.min(900, Math.max(45, 2 * rs.getInt("interval_seconds")));
            if (!rs.getBoolean("trusted") || value == null || !Double.isFinite(value)
                    || finished.isBefore(now.minusSeconds(freshness)) || finished.isAfter(now)
                    || ("SHELL".equals(kind) && (!rs.getBoolean("managed") || !binding.agentId().equals(agent)
                        || !Objects.equals(binding.generation(), generation)))) return;
            samples.put(key, new Sample(key.probeId(), version, rs.getLong("id"), kind,
                    target, agent, generation, key.metric(), value, rs.getString("unit"),
                    sourceKey(kind, target, rs.getString("config_json"), rs.getString("script_content")),
                    rs.getObject("started_at", LocalDateTime.class), finished));
        }, args.toArray());
        return samples;
    }

    private String sourceKey(String kind, String target, String config, String script) {
        if ("SHELL".equals(kind)) return script == null ? null : digest("SHELL:" + script);
        try {
            var configuration = config == null || config.isBlank() ? json.createObjectNode() : json.readTree(config);
            if ("TCP".equals(kind)) {
                int port = configuration.path("port").asInt();
                return port < 1 || port > 65535 ? null : digest("TCP:" + hostname(target) + ":" + port);
            }
            if ("PING".equals(kind)) return digest("PING:" + hostname(target));
            if ("HTTP".equals(kind) || "BANDWIDTH".equals(kind)) {
                URI url = URI.create(configuration.path("url").asText(target)).normalize();
                if (url.getScheme() == null || url.getHost() == null) return null;
                String scheme = url.getScheme().toLowerCase(Locale.ROOT);
                int port = url.getPort() < 0 ? ("https".equals(scheme) ? 443 : 80) : url.getPort();
                String path = url.getPath() == null || url.getPath().isEmpty() ? "/" : url.getPath();
                return digest("HTTP:" + scheme + ":" + hostname(url.getHost()) + ":" + port + ":" + path);
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException malformed) {
            return null;
        }
        return null;
    }

    private String hostname(String host) {
        return host.toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
    }

    static String digest(String content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Cannot hash repair evidence", impossible);
        }
    }

    static BusinessException unavailable(String message) {
        return new BusinessException(409, message);
    }
}
