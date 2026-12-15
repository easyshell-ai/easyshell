package com.easyshell.server.monitor.service;

import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorProbeService.TrendView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
class MonitorProbeHistory {
    static final int MAX_RAW_RUNS = 12_000;
    static final int MAX_TREND_ROWS = 10_000;
    static final int MAX_METRICS_PER_RUN = 16;
    private static final String INSERT_POINT = "INSERT INTO monitor_metric_point"
            + "(probe_id,run_id,metric_key,value_double,unit,recorded_at) VALUES ";
    private static final String POINT = "(?,?,?,?,?,?)";
    private static final String INSERT_TREND = "INSERT INTO monitor_probe_trend"
            + "(probe_id,probe_version,metric_key,bucket_start,unit,sample_count,min_value,max_value,mean_value,"
            + "latest_value,last_at) VALUES ";
    private static final String TREND = "(?,?,?,?,?,1,?,?,?,?,?)";
    static final String RECLAIMABLE = """
            (evaluation_state IS NULL OR evaluation_state='DONE')
            AND (dispatch_state IS NULL OR dispatch_state='SETTLED')
            AND (run_intent IS NULL OR run_intent<>'TRIAL')
            """;

    private final JdbcTemplate jdbc;

    MonitorProbeHistory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The completion transaction holds the source lock through both writes and event publication. */
    void recordMetrics(long probeId, long version, long runId, LocalDateTime observedAt,
                       Map<String, Metric> metrics, boolean measured) {
        int size = metrics.size();
        if (size == 0) return;
        if (size > MAX_METRICS_PER_RUN) throw new IllegalArgumentException("Too many monitor metrics");
        if (size == 1) {
            Metric metric = metrics.values().iterator().next();
            jdbc.update(INSERT_POINT + POINT, probeId, runId, metric.key(), metric.value(), metric.unit(), observedAt);
            if (measured) recordTrend(probeId, version, observedAt, metric);
            return;
        }

        var points = new ArrayList<Object>(size * 6);
        for (Metric metric : metrics.values()) {
            Collections.addAll(points, probeId, runId, metric.key(), metric.value(), metric.unit(), observedAt);
        }
        jdbc.update(INSERT_POINT + String.join(",", Collections.nCopies(size, POINT)), points.toArray());
        if (measured) recordTrends(probeId, version, runId, observedAt, metrics);
    }

    private void recordTrends(long probeId, long version, long runId, LocalDateTime observedAt,
                              Map<String, Metric> metrics) {
        LocalDateTime bucket = observedAt.truncatedTo(ChronoUnit.HOURS);
        // The new points are an indexed key list. Join using the database's metric collation and
        // return the incoming spelling even if the bucket was created with a different spelling.
        var buckets = new HashMap<String, Bucket>();
        jdbc.query("""
                SELECT DISTINCT m.metric_key,t.id,t.sample_count,t.mean_value
                FROM monitor_metric_point m LEFT JOIN monitor_probe_trend t
                  ON t.probe_id=m.probe_id AND t.probe_version=? AND t.metric_key=m.metric_key AND t.bucket_start=?
                WHERE m.run_id=? AND m.probe_id=?
                """, rs -> {
            long id = rs.getLong(2);
            Bucket previous = rs.wasNull() ? null : new Bucket(id, rs.getLong(3), rs.getDouble(4));
            buckets.put(rs.getString(1), previous);
        }, version, bucket, runId, probeId);
        if (!buckets.keySet().equals(metrics.keySet())) {
            // Two keys can compare equal in SQL. Fold them sequentially into their shared bucket.
            boolean inserted = false;
            for (Metric metric : metrics.values()) inserted |= writeTrend(probeId, version, observedAt, metric);
            if (inserted) trimTrends(probeId);
            return;
        }

        var rows = new ArrayList<Object>(metrics.size() * 10);
        for (Metric metric : metrics.values()) {
            Bucket previous = buckets.get(metric.key());
            double value = metric.value();
            double mean = previous == null ? value : previous.nextMean(value);
            Collections.addAll(rows, probeId, version, metric.key(), bucket, metric.unit(),
                    value, value, mean, value, observedAt);
        }
        jdbc.update(INSERT_TREND + String.join(",", Collections.nCopies(metrics.size(), TREND)) + """
                 ON DUPLICATE KEY UPDATE min_value=LEAST(min_value,VALUES(min_value)),
                    max_value=GREATEST(max_value,VALUES(max_value)),mean_value=VALUES(mean_value),
                    sample_count=sample_count+1,
                    latest_value=CASE WHEN last_at<=VALUES(last_at) THEN VALUES(latest_value) ELSE latest_value END,
                    last_at=GREATEST(last_at,VALUES(last_at))
                """, rows.toArray());
        if (buckets.containsValue(null)) trimTrends(probeId);
    }

    void recordTrend(long probeId, long version, LocalDateTime observedAt, Metric metric) {
        if (writeTrend(probeId, version, observedAt, metric)) trimTrends(probeId);
    }

    private boolean writeTrend(long probeId, long version, LocalDateTime observedAt, Metric metric) {
        LocalDateTime bucket = observedAt.truncatedTo(ChronoUnit.HOURS);
        var existing = jdbc.query("SELECT id,sample_count,mean_value FROM monitor_probe_trend "
                        + "WHERE probe_id=? AND probe_version=? AND metric_key=? AND bucket_start=?",
                (rs, n) -> new Bucket(rs.getLong(1), rs.getLong(2), rs.getDouble(3)),
                probeId, version, metric.key(), bucket);
        if (existing.isEmpty()) {
            jdbc.update(INSERT_TREND + TREND,
                    probeId, version, metric.key(), bucket, metric.unit(), metric.value(), metric.value(),
                    metric.value(), metric.value(), observedAt);
            return true;
        }
        Bucket previous = existing.get(0);
        double value = metric.value();
        jdbc.update("UPDATE monitor_probe_trend SET min_value=LEAST(min_value,?),max_value=GREATEST(max_value,?),"
                        + "mean_value=?,sample_count=sample_count+1,latest_value=CASE WHEN last_at<=? THEN ? ELSE latest_value END,"
                        + "last_at=GREATEST(last_at,?) WHERE id=?",
                value, value, previous.nextMean(value), observedAt, value, observedAt, previous.id());
        return false;
    }

    List<TrendView> trends(long probeId, String metric, LocalDateTime from, LocalDateTime to) {
        String key = metric == null || metric.isBlank() ? null : metric;
        return jdbc.query("SELECT probe_version,metric_key,bucket_start,unit,sample_count,min_value,max_value,"
                        + "mean_value,latest_value,last_at FROM monitor_probe_trend WHERE probe_id=? "
                        + "AND (? IS NULL OR metric_key=?) AND bucket_start BETWEEN ? AND ? "
                        + "ORDER BY bucket_start,metric_key,probe_version LIMIT 5000",
                (rs, row) -> new TrendView(rs.getLong(1), rs.getString(2), rs.getObject(3, LocalDateTime.class),
                        rs.getString(4), rs.getLong(5), rs.getDouble(6), rs.getDouble(7), rs.getDouble(8),
                        rs.getDouble(9), rs.getObject(10, LocalDateTime.class)),
                probeId, key, key, from.truncatedTo(ChronoUnit.HOURS), to);
    }

    /** The caller persists the new count with the cursor under the same probe mutex. Null means backpressure. */
    Long nextRawCount(long probeId, Long count, int slots) {
        if (count == null) {
            count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM monitor_probe_run WHERE probe_id=? AND probe_version IS NOT NULL
                    """, Long.class, probeId);
        }
        long excess = count + slots - MAX_RAW_RUNS;
        if (excess > 0 && oldest(probeId, excess).size() < excess) return null;
        return count + slots;
    }

    private List<Long> oldest(long probeId, long limit) {
        return jdbc.queryForList("""
                SELECT id FROM monitor_probe_run /*! FORCE INDEX (idx_monitor_run_probe_id) */
                WHERE probe_id=? AND probe_version IS NOT NULL
                  AND status<>'RUNNING' AND
                """ + RECLAIMABLE + " ORDER BY probe_id,id LIMIT ?", Long.class, probeId, Math.min(limit, 100));
    }

    void trimRaw(long probeId) {
        Long count = jdbc.queryForObject("SELECT raw_run_count FROM monitor_probe WHERE id=?", Long.class, probeId);
        if (count != null) trimRaw(probeId, count);
    }

    void trimRaw(long probeId, long count) {
        if (count <= MAX_RAW_RUNS) return;
        int removed = 0;
        for (long id : oldest(probeId, count - MAX_RAW_RUNS)) {
            jdbc.update("DELETE FROM monitor_metric_point WHERE probe_id=? AND run_id=?", probeId, id);
            removed += jdbc.update("DELETE FROM monitor_probe_run WHERE id=? AND " + RECLAIMABLE, id);
        }
        if (removed > 0) jdbc.update("UPDATE monitor_probe SET raw_run_count=raw_run_count-? WHERE id=?", removed, probeId);
    }

    private void trimTrends(long probeId) {
        var overflow = jdbc.query("SELECT id,bucket_start FROM monitor_probe_trend WHERE probe_id=? "
                        + "ORDER BY bucket_start DESC,id DESC LIMIT 1 OFFSET ?",
                (rs, n) -> new TrendBoundary(rs.getLong(1), rs.getObject(2, LocalDateTime.class)),
                probeId, MAX_TREND_ROWS);
        for (TrendBoundary cutoff : overflow) {
            jdbc.update("DELETE FROM monitor_probe_trend WHERE probe_id=? AND "
                            + "(bucket_start<? OR (bucket_start=? AND id<=?))",
                    probeId, cutoff.bucketStart(), cutoff.bucketStart(), cutoff.id());
        }
    }

    private record Bucket(long id, long count, double mean) {
        double nextMean(double value) {
            // Avoid overflow from either a running sum or the difference of opposite finite extremes.
            double weight = 1.0 / (count + 1);
            double next = mean * (1 - weight) + value * weight;
            return Math.max(Math.min(mean, value), Math.min(Math.max(mean, value), next));
        }
    }
    private record TrendBoundary(long id, LocalDateTime bucketStart) { }
}
