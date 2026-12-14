package com.easyshell.server.monitor.service;

import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorProbeService.TrendView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Component
class MonitorProbeHistory {
    static final int MAX_RAW_RUNS = 12_000;
    static final int MAX_TREND_ROWS = 10_000;
    static final int MAX_METRICS_PER_RUN = 16;

    private final JdbcTemplate jdbc;

    MonitorProbeHistory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void recordTrend(long probeId, long version, LocalDateTime observedAt, Metric metric) {
        LocalDateTime bucket = observedAt.truncatedTo(ChronoUnit.HOURS);
        var existing = jdbc.query("SELECT id,sample_count,mean_value FROM monitor_probe_trend "
                        + "WHERE probe_id=? AND probe_version=? AND metric_key=? AND bucket_start=?",
                (rs, n) -> new Bucket(rs.getLong(1), rs.getLong(2), rs.getDouble(3)),
                probeId, version, metric.key(), bucket);
        if (existing.isEmpty()) {
            jdbc.update("INSERT INTO monitor_probe_trend(probe_id,probe_version,metric_key,bucket_start,unit,"
                            + "sample_count,min_value,max_value,mean_value,latest_value,last_at) VALUES(?,?,?,?,?,1,?,?,?,?,?)",
                    probeId, version, metric.key(), bucket, metric.unit(), metric.value(), metric.value(),
                    metric.value(), metric.value(), observedAt);
            trimTrends(probeId);
            return;
        }
        Bucket previous = existing.get(0);
        double value = metric.value();
        double weight = 1.0 / (previous.count() + 1);
        double mean = previous.mean() * (1 - weight) + value * weight;
        mean = Math.max(Math.min(previous.mean(), value), Math.min(Math.max(previous.mean(), value), mean));
        jdbc.update("UPDATE monitor_probe_trend SET min_value=LEAST(min_value,?),max_value=GREATEST(max_value,?),"
                        + "mean_value=?,sample_count=sample_count+1,latest_value=CASE WHEN last_at<=? THEN ? ELSE latest_value END,"
                        + "last_at=GREATEST(last_at,?) WHERE id=?",
                value, value, mean, observedAt, value, observedAt, previous.id());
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

    void trimRaw(long probeId) {
        // Upgraded probes keep their pre-upgrade history unless time-based cleanup is enabled.
        String overflow = " FROM monitor_probe_run WHERE probe_id=? AND probe_version IS NOT NULL AND status<>'RUNNING'";
        for (long cutoff : jdbc.queryForList("SELECT id" + overflow + " ORDER BY id DESC LIMIT 1 OFFSET ?",
                Long.class, probeId, MAX_RAW_RUNS)) {
            jdbc.update("DELETE FROM monitor_metric_point WHERE probe_id=? AND run_id IN (SELECT id"
                    + overflow + " AND id<=?)", probeId, probeId, cutoff);
            jdbc.update("DELETE FROM monitor_probe_run WHERE probe_id=? AND probe_version IS NOT NULL "
                    + "AND status<>'RUNNING' AND id<=?", probeId, cutoff);
        }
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

    private record Bucket(long id, long count, double mean) { }
    private record TrendBoundary(long id, LocalDateTime bucketStart) { }
}
