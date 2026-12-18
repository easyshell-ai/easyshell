package com.easyshell.server.monitor.service;

import com.easyshell.server.monitor.service.MonitorPassiveScope.Cluster;
import com.easyshell.server.monitor.service.MonitorPassiveScope.Host;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Materialize a distinct latest reading per window, outside Agent and Task transactions. */
@Component
public class MonitorPassiveSampler {
    private static final Logger log = LoggerFactory.getLogger(MonitorPassiveSampler.class);
    private static final int BATCH = 8;
    private static final String ELIGIBLE = """
            kind IN ('HEARTBEAT','CLUSTER') AND enabled=TRUE AND retired_at IS NULL AND managed=FALSE
            AND (last_status IS NULL OR last_status<>'STALE' OR updated_at<=TIMESTAMPADD(SECOND,-30,CURRENT_TIMESTAMP(6)))
            """;
    private static final String DUE = ELIGIBLE + " AND (next_run_at IS NULL OR next_run_at<=CURRENT_TIMESTAMP(6))";
    private volatile long nextCheck;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate queries;
    private final TransactionTemplate transactions;
    private final MonitorProbeHistory history;
    private final ApplicationEventPublisher events;
    private final ObjectMapper mapper;

    MonitorPassiveSampler(JdbcTemplate jdbc, PlatformTransactionManager transactions, MonitorProbeHistory history,
                          ApplicationEventPublisher events, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.queries = new NamedParameterJdbcTemplate(jdbc);
        this.transactions = new TransactionTemplate(transactions);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.history = history;
        this.events = events;
        this.mapper = mapper;
    }

    private record Source(long id, long version, long revision, long owner, String target, String agent,
                          Long generation, String metric, String aggregation, int interval, LocalDateTime due,
                          LocalDateTime previous, LocalDateTime now, Long rawCount) {}
    private record Member(String agentId, long generation, String sampleId, String sampledAt,
                          String receivedAt, double value) {}
    private record Coverage(String aggregation, long clusterId, String scope, int expected, int covered,
                            List<Member> members) {}
    private record Reading(Metric metric, Map<String, Object> result, String error) {
        static Reading missing(String error) { return new Reading(null, Map.of(), error); }
    }

    @Scheduled(fixedDelayString = "${easyshell.monitor.passive-ms:1000}", initialDelay = 1000)
    void scheduledSweep() {
        if (nextCheck == 0 || System.nanoTime() - nextCheck >= 0) sweep();
    }

    private record Candidate(long id, long delayMicros) {}

    public void sweep() {
        // Peek less than one minimum sample interval ahead. Only the locked read admits a run.
        long startNanos = System.nanoTime();
        var candidates = jdbc.query("""
                SELECT id,TIMESTAMPDIFF(MICROSECOND,CURRENT_TIMESTAMP(6),next_run_at) FROM monitor_probe WHERE
                """ + ELIGIBLE + """
                AND (next_run_at IS NULL OR next_run_at<=TIMESTAMPADD(SECOND,5,CURRENT_TIMESTAMP(6)))
                ORDER BY next_run_at,id LIMIT ?
                """, (rs, n) -> new Candidate(rs.getLong(1), rs.getLong(2)), BATCH * 4);
        long delay = candidates.isEmpty() ? 5 : TimeUnit.MICROSECONDS.toSeconds(candidates.get(0).delayMicros());
        nextCheck = delay > 0 ? startNanos + TimeUnit.SECONDS.toNanos(delay) : 0;
        var due = candidates.stream().filter(c -> c.delayMicros() <= 0).map(Candidate::id).toList();
        for (int start = 0; start < due.size(); start += BATCH) {
            var ids = due.subList(start, Math.min(start + BATCH, due.size()));
            process(ids);
        }
    }

    private void process(List<Long> ids) {
        try {
            transactions.executeWithoutResult(status -> sample(ids));
        } catch (RuntimeException failure) {
            // A rolled-back batch must not let a broken source starve its peers.
            if (ids.size() > 1) {
                ids.forEach(id -> process(List.of(id)));
                return;
            }
            log.warn("MONITOR_PASSIVE_FAILED probe={}", ids.get(0), failure);
            jdbc.update("UPDATE monitor_probe SET last_status='STALE',updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND "
                    + DUE, ids.get(0));
        }
    }

    private void sample(List<Long> ids) {
        // Only the source rows are locked. Membership and Agent reads never block heartbeat writers.
        var sources = queries.query("""
                SELECT id,version,collection_revision,created_by,kind,target,target_agent_id,target_generation,
                    config_json,result_contract_json,interval_seconds,next_run_at,last_run_at,raw_run_count,
                    CASE WHEN version>0 THEN (SELECT r.probe_version FROM monitor_probe_run r
                        /*! FORCE INDEX (idx_monitor_run_probe_id) */
                        WHERE r.probe_id=p.id ORDER BY r.probe_id DESC,r.id DESC LIMIT 1) ELSE 0 END AS sampled_version,
                    CURRENT_TIMESTAMP(6) AS tick
                FROM monitor_probe p WHERE id IN (:ids) AND
                """ + DUE + " ORDER BY id FOR UPDATE SKIP LOCKED", Map.of("ids", ids), (rs, n) -> {
            String agent = rs.getString("target_agent_id");
            String target = rs.getString("target");
            Long generation = rs.getObject("target_generation", Long.class);
            String aggregation;
            String metric;
            try {
                aggregation = mapper.readTree(rs.getString("config_json")).path("aggregation").asText();
                var fields = mapper.readTree(rs.getString("result_contract_json")).path("metrics");
                metric = fields.path(0).path("key").asText();
                if (fields.size() != 1 || !"%".equals(fields.path(0).path("unit").asText())
                        || !("cpu_percent".equals(metric) || "memory_percent".equals(metric))) {
                    throw new IllegalStateException("Invalid passive metric");
                }
            } catch (JsonProcessingException invalid) {
                throw new IllegalStateException("Invalid passive configuration", invalid);
            }
            boolean host = "HEARTBEAT".equals(rs.getString("kind"));
            if (host ? !target.equals(agent) || generation == null || !"HOST".equals(aggregation)
                    : agent != null || generation != null || !("ANY".equals(aggregation) || "AVERAGE".equals(aggregation))) {
                throw new IllegalStateException("Invalid passive target");
            }
            LocalDateTime now = rs.getObject("tick", LocalDateTime.class);
            LocalDateTime previous = rs.getObject("last_run_at", LocalDateTime.class);
            LocalDateTime due = Objects.requireNonNullElse(rs.getObject("next_run_at", LocalDateTime.class), now);
            // Resume bumps version and sets next_run_at to database time. A missing history fence fails closed.
            if (rs.getLong("version") != rs.getLong("sampled_version") && (previous == null || due.isAfter(previous))) {
                previous = due;
            }
            return new Source(rs.getLong("id"), rs.getLong("version"), rs.getLong("collection_revision"),
                    rs.getLong("created_by"), target, agent, generation, metric, aggregation,
                    rs.getInt("interval_seconds"), due, previous, now, rs.getObject("raw_run_count", Long.class));
        });
        if (sources.isEmpty()) return;
        var owners = new HashSet<>(queries.queryForList("SELECT id FROM sys_user WHERE id IN (:ids) AND status=1",
                Map.of("ids", sources.stream().map(Source::owner).distinct().toList()), Long.class));
        var hosts = MonitorPassiveScope.hosts(queries, sources.stream().filter(s -> owners.contains(s.owner()))
                .map(Source::agent).filter(Objects::nonNull).distinct().toList());
        var clusters = new HashMap<Long, Cluster>();
        for (var source : sources) {
            long skipped = ChronoUnit.SECONDS.between(source.due(), source.now()) / source.interval();
            Long count = history.nextRawCount(source.id(), source.rawCount(), skipped > 0 ? 2 : 1);
            if (count == null) {
                log.warn("MONITOR_HISTORY_BACKPRESSURE probe={}", source.id());
                jdbc.update("UPDATE monitor_probe SET last_status='STALE',updated_at=? WHERE id=?", source.now(), source.id());
                continue;
            }
            LocalDateTime slot = source.due().plusSeconds(skipped * source.interval());
            if (skipped > 0) {
                complete(source, source.due(), "SKIPPED", Reading.missing("MISSED_SLOTS"));
            }
            LocalDateTime after = slot.minusSeconds(source.interval());
            if (source.previous() != null && source.previous().isAfter(after)) after = source.previous();
            Reading reading = owners.contains(source.owner()) ? read(source, after, hosts, clusters)
                    : Reading.missing("PASSIVE_OWNER_INACTIVE");
            complete(source, slot, "PASSIVE", reading);
            summarize(source, slot, reading, count);
            history.trimRaw(source.id(), count);
        }
    }

    private void summarize(Source source, LocalDateTime slot, Reading reading, long count) {
        // Coverage describes this window even when an incomplete average cannot yield a sample.
        boolean valid = reading.metric() != null;
        Integer expected = null;
        Integer covered = null;
        if (source.agent() != null) {
            expected = 1;
            covered = valid ? 1 : 0;
        } else if (reading.result().get("_cluster") instanceof Coverage coverage) {
            expected = coverage.expected();
            covered = coverage.covered();
        }
        jdbc.update("""
                UPDATE monitor_probe SET next_run_at=?,last_run_at=?,last_status=?,updated_at=?,raw_run_count=?,
                    coverage_revision=collection_revision,coverage_expected=?,coverage_count=?,
                    sample_at=CASE WHEN ? THEN ? ELSE sample_at END,
                    sample_revision=CASE WHEN ? THEN collection_revision ELSE sample_revision END,
                    sample_trusted=CASE WHEN ? THEN FALSE ELSE sample_trusted END
                WHERE id=?
                """, slot.plusSeconds(source.interval()), source.now(), valid ? "HEALTHY" : "UNKNOWN", source.now(),
                count, expected, covered, valid, source.now(), valid, valid, source.id());
    }

    private Reading read(Source source, LocalDateTime after, Map<String, Host> hosts, Map<Long, Cluster> clusters) {
        var result = new LinkedHashMap<String, Object>();
        double value;
        if (source.agent() != null) {
            var host = hosts.get(source.agent());
            if (host == null || host.generation() != source.generation()) return Reading.missing("TARGET_CHANGED");
            Member sample = member(source, host, after);
            if (sample == null) return Reading.missing("PASSIVE_MISSING");
            result.put("_sample", sample);
            value = sample.value();
        } else {
            long id = Long.parseLong(source.target());
            Cluster cluster = clusters.computeIfAbsent(id, key -> MonitorPassiveScope.cluster(jdbc, key));
            var members = cluster.hosts().stream().map(host -> member(source, host, after))
                    .filter(Objects::nonNull).toList();
            result.put("_cluster", new Coverage(source.aggregation(), id, Objects.toString(cluster.scope(), ""),
                    cluster.expected(), members.size(), members));
            boolean average = "AVERAGE".equals(source.aggregation());
            if (members.isEmpty() || average && members.size() != cluster.expected()) {
                return new Reading(null, result, cluster.expected() > MonitorPassiveScope.MAX_MEMBERS
                        ? "PASSIVE_TARGET_LIMIT" : "PASSIVE_INSUFFICIENT_COVERAGE");
            }
            var values = members.stream().mapToDouble(Member::value);
            value = (average ? values.average() : values.max()).orElseThrow();
        }
        Metric metric = new Metric(source.metric(), value, "%");
        result.put(source.metric(), metric);
        return new Reading(metric, result, null);
    }

    private static Member member(Source source, Host host, LocalDateTime after) {
        LocalDateTime received = host.receivedAt();
        LocalDateTime sampled = host.sampledAt();
        // The persisted receipt time is immutable on retries. Half-open windows prevent reusing it after restart.
        if (host.sampleId() == null || host.sampleId().isBlank() || received == null || sampled == null
                || !received.isAfter(after) || received.isAfter(source.now())
                || !received.isAfter(source.now().minusSeconds(90)) || !sampled.isAfter(source.now().minusSeconds(90))
                || sampled.isAfter(received.plusSeconds(5)) || !sampled.isAfter(after)
                || host.joinedAt() != null && (received.isBefore(host.joinedAt()) || sampled.isBefore(host.joinedAt()))) {
            return null;
        }
        Double value = "cpu_percent".equals(source.metric()) ? host.cpu() : host.memory();
        if (value == null || !Double.isFinite(value) || value < 0 || value > 100) return null;
        // A later plan resume may fall between receipt and sampling. Freeze both clocks so
        // that clock skew cannot turn a pre-resume heartbeat into a fresh observation.
        return new Member(host.agentId(), host.generation(), host.sampleId(),
                sampled.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                received.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME), value);
    }

    private void complete(Source source, LocalDateTime slot, String intent, Reading reading) {
        Metric metric = reading.metric();
        String result;
        try {
            result = mapper.writeValueAsString(reading.result());
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize passive reading", failure);
        }
        var keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var ps = connection.prepareStatement("""
                    INSERT INTO monitor_probe_run(probe_id,probe_version,collection_revision,run_intent,scheduled_for,
                        status,started_at,finished_at,duration_ms,error_code,result_json,reading_valid,trusted)
                    VALUES(?,?,?,?,?,?,?,?,0,?,?,?,FALSE)
                    """, new String[]{"id"});
            ps.setLong(1, source.id());
            ps.setLong(2, source.version());
            ps.setLong(3, source.revision());
            ps.setString(4, intent);
            ps.setObject(5, slot);
            ps.setString(6, metric == null ? "UNKNOWN" : "HEALTHY");
            ps.setObject(7, source.now());
            ps.setObject(8, source.now());
            ps.setString(9, reading.error());
            ps.setString(10, result);
            ps.setBoolean(11, metric != null);
            return ps;
        }, keys);
        long run = Objects.requireNonNull(keys.getKey()).longValue();
        if (metric != null) {
            jdbc.update("""
                    INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit,recorded_at)
                    VALUES(?,?,?,?,?,?)
                    """, source.id(), run, metric.key(), metric.value(), metric.unit(), source.now());
            history.recordTrend(source.id(), source.version(), source.now(), metric);
        }
        events.publishEvent(new MonitorRunCompleted(source.id(), source.version(), run, metric != null));
    }
}
