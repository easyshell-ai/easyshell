package com.easyshell.server.monitor.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;

@Service
public class MonitorRetentionService {
    private static final int BATCH_SIZE = 500;
    private static final String RETENTION_CUTOFF = "TIMESTAMPADD(DAY,-p.retention_days,CAST(? AS DATETIME(6)))";
    private static final String EXPIRED_POINT =
            "p.retention_enabled=TRUE AND m.recorded_at<" + RETENTION_CUTOFF
                    + " AND (r.id IS NULL OR (r.status<>'RUNNING' AND " + MonitorProbeHistory.RECLAIMABLE + "))";
    private static final String FINISHED = "status<>'RUNNING' AND " + MonitorProbeHistory.RECLAIMABLE;

    private final JdbcTemplate jdbc;
    private final MonitorProbeHistory history;
    private final TransactionTemplate transaction;

    public MonitorRetentionService(JdbcTemplate jdbc, MonitorProbeHistory history,
                                   PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.history = history;
        this.transaction = new TransactionTemplate(transactions);
    }

    public record Settings(String cleanupTime, LocalDate lastCleanedOn) { }
    public record SettingsInput(String cleanupTime) { }

    public Settings settings() {
        return loadSettings(false);
    }

    @Transactional
    public Settings update(SettingsInput input) {
        LocalTime time;
        try {
            time = LocalTime.parse(input == null || input.cleanupTime() == null ? "" : input.cleanupTime());
        } catch (DateTimeParseException invalid) {
            throw new BusinessException(400, "MONITOR_CLEANUP_TIME_INVALID");
        }
        if (time.getSecond() != 0 || time.getNano() != 0) {
            throw new BusinessException(400, "MONITOR_CLEANUP_TIME_INVALID");
        }
        jdbc.update("UPDATE monitor_retention_settings SET cleanup_time=? WHERE id=1", time);
        return settings();
    }

    @Scheduled(fixedDelay = 60_000)
    public void tick() {
        cleanupBatch(LocalDateTime.now());
    }

    /** Each invocation commits at most one batch of points and one batch of runs. */
    public int cleanupBatch(LocalDateTime now) {
        return transaction.execute(status -> {
            Settings settings = loadSettings(true);
            LocalDate day = now.toLocalDate();
            if (now.toLocalTime().isBefore(LocalTime.parse(settings.cleanupTime()))
                    || (settings.lastCleanedOn() != null && !settings.lastCleanedOn().isBefore(day))) return 0;

            var points = jdbc.query("SELECT m.id,m.probe_id,m.recorded_at,m.metric_key,m.value_double,m.unit,r.probe_version "
                            + "FROM monitor_metric_point m JOIN monitor_probe p ON p.id=m.probe_id "
                            + "LEFT JOIN monitor_probe_run r ON r.id=m.run_id WHERE " + EXPIRED_POINT
                            + " ORDER BY m.recorded_at,m.id LIMIT ?",
                    (rs, row) -> new ExpiredPoint(rs.getLong(1), rs.getLong(2), rs.getObject(3, LocalDateTime.class),
                            new Metric(rs.getString(4), rs.getObject(5, Double.class), rs.getString(6)),
                            rs.getObject(7, Long.class)), now, BATCH_SIZE);
            int removed = 0;
            for (ExpiredPoint point : points) {
                int deleted = jdbc.update("DELETE FROM monitor_metric_point WHERE id=? AND EXISTS "
                                + "(SELECT 1 FROM monitor_probe p WHERE p.id=? AND p.retention_enabled=TRUE "
                                + "AND ?<" + RETENTION_CUTOFF + ") AND NOT EXISTS "
                                + "(SELECT 1 FROM monitor_probe_run r WHERE r.id=monitor_metric_point.run_id "
                                + "AND NOT (" + FINISHED + "))",
                        point.id(), point.probeId(), point.observedAt(), now);
                removed += deleted;
                // Old points predate continuous rollup; keep their historical trend separate from versioned samples.
                if (deleted > 0 && point.version() == null && point.metric().value() != null
                        && Double.isFinite(point.metric().value())) {
                    history.recordTrend(point.probeId(), -1L, point.observedAt(), point.metric());
                }
            }

            var runs = jdbc.query("SELECT r.id,r.probe_id,r.probe_version FROM monitor_probe_run r JOIN monitor_probe p ON p.id=r.probe_id "
                            + "WHERE p.retention_enabled=TRUE AND " + FINISHED
                            + " AND COALESCE(r.finished_at,r.started_at)<" + RETENTION_CUTOFF + " "
                            + "AND NOT EXISTS (SELECT 1 FROM monitor_metric_point m WHERE m.run_id=r.id) "
                            + "ORDER BY r.finished_at,r.id LIMIT ?",
                    (rs, n) -> new ExpiredRun(rs.getLong(1), rs.getLong(2), rs.getObject(3, Long.class)),
                    now, BATCH_SIZE);
            runs.sort(java.util.Comparator.comparingLong(ExpiredRun::probeId));
            long locked = -1;
            for (ExpiredRun run : runs) {
                if (locked != run.probeId()) {
                    jdbc.queryForList("SELECT id FROM monitor_probe WHERE id=? FOR UPDATE", run.probeId());
                    locked = run.probeId();
                }
                int deleted = jdbc.update("DELETE FROM monitor_probe_run WHERE id=? AND " + FINISHED + " AND EXISTS "
                                + "(SELECT 1 FROM monitor_probe p WHERE p.id=monitor_probe_run.probe_id AND p.retention_enabled=TRUE "
                                + "AND COALESCE(monitor_probe_run.finished_at,monitor_probe_run.started_at)<"
                                + RETENTION_CUTOFF + ") AND NOT EXISTS (SELECT 1 FROM monitor_metric_point m "
                                + "WHERE m.run_id=monitor_probe_run.id)",
                        run.id(), now);
                if (deleted > 0 && run.version() != null) {
                    jdbc.update("UPDATE monitor_probe SET raw_run_count=raw_run_count-1 WHERE id=?", run.probeId());
                }
                removed += deleted;
            }
            if (points.size() < BATCH_SIZE && runs.size() < BATCH_SIZE) {
                jdbc.update("UPDATE monitor_retention_settings SET last_cleaned_on=? WHERE id=1", day);
            }
            return removed;
        });
    }

    private Settings loadSettings(boolean lock) {
        return jdbc.queryForObject("SELECT cleanup_time,last_cleaned_on FROM monitor_retention_settings WHERE id=1"
                        + (lock ? " FOR UPDATE" : ""),
                (rs, row) -> new Settings(rs.getObject(1, LocalTime.class).toString(), rs.getObject(2, LocalDate.class)));
    }

    private record ExpiredPoint(long id, long probeId, LocalDateTime observedAt, Metric metric, Long version) { }
    private record ExpiredRun(long id, long probeId, Long version) { }
}
