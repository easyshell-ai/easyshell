package com.easyshell.server.ai.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** Cross-instance occurrence claims. A claimed slot is never re-dispatched as a new occurrence. */
@Service
public class AiScheduleOccurrenceService {
    private static final Logger log = LoggerFactory.getLogger(AiScheduleOccurrenceService.class);
    private static final int SLOT_SECONDS = 5;

    private final JdbcTemplate jdbc;
    private io.micrometer.core.instrument.MeterRegistry metrics;

    public AiScheduleOccurrenceService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMetrics(io.micrometer.core.instrument.MeterRegistry metrics) { this.metrics = metrics; }

    public record Occurrence(String id, long scheduledTaskId, String slotKey, String state,
                             Long reportId, String taskId, String error, String createdAt,
                             Long createdAtEpochMs) {}

    /** Null means another instance already owns this slot. */
    public String claim(long scheduledTaskId, String timeZone, boolean manual) {
        String slot = manual ? "manual:" + UUID.randomUUID()
                : "slot:" + (Instant.now().getEpochSecond() / SLOT_SECONDS) + ":" + safeZone(timeZone);
        String id = UUID.randomUUID().toString();
        try {
            jdbc.update("INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,created_at,updated_at) "
                    + "VALUES(?,?,?,'CLAIMED',?,?)", id, scheduledTaskId, slot,
                    LocalDateTime.now(ZoneOffset.UTC), LocalDateTime.now(ZoneOffset.UTC));
            return id;
        } catch (DuplicateKeyException claimed) {
            return null;
        }
    }

    public void sent(String id, Long reportId, String taskId) {
        update(id, "SENT", reportId, taskId, null);
    }

    public void failed(String id, String error) {
        update(id, "FAILED", null, null, error);
    }

    public void unknown(String id, Long reportId, String taskId, String error) {
        update(id, "UNKNOWN", reportId, taskId, error);
    }

    public void complete(String id, String terminal) {
        if (id == null) return;
        String state = "SUCCESS".equals(terminal) || "COMPLETED".equals(terminal) ? "COMPLETED"
                : "FAILED".equals(terminal) ? "FAILED" : "UNKNOWN";
        try { jdbc.update("UPDATE ai_schedule_occurrence SET state=?,updated_at=? WHERE id=?",
                state, LocalDateTime.now(ZoneOffset.UTC), id); }
        catch (RuntimeException failure) { reportFailure("complete", id, failure); }
    }

    public List<Occurrence> list(long scheduledTaskId, int limit) {
        int bounded = Math.max(1, Math.min(100, limit));
        return jdbc.query("SELECT id,scheduled_task_id,slot_key,state,report_id,task_id,error,created_at "
                        + "FROM ai_schedule_occurrence WHERE scheduled_task_id=? "
                        + "ORDER BY created_at DESC LIMIT ?",
                (rs, n) -> new Occurrence(rs.getString(1), rs.getLong(2), rs.getString(3),
                        rs.getString(4), (Long) rs.getObject(5), rs.getString(6), rs.getString(7),
                        rs.getTimestamp(8).toLocalDateTime().toString(),
                        rs.getTimestamp(8).toLocalDateTime().toInstant(ZoneOffset.UTC).toEpochMilli()),
                scheduledTaskId, bounded);
    }

    private void update(String id, String state, Long reportId, String taskId, String error) {
        if (id == null) return;
        try {
            jdbc.update("UPDATE ai_schedule_occurrence SET state=?,report_id=?,task_id=?,error=?,updated_at=? "
                            + "WHERE id=? AND state='CLAIMED'",
                    state, reportId, taskId, error == null ? null : error.substring(0, Math.min(500, error.length())),
                    LocalDateTime.now(ZoneOffset.UTC), id);
        } catch (RuntimeException failure) { reportFailure("update", id, failure); }
    }

    private void reportFailure(String stage, String occurrenceId, RuntimeException failure) {
        log.warn("AI_SCHEDULE_OCCURRENCE_UPDATE_FAILED stage={} occurrence={} exceptionClass={}",
                stage, occurrenceId, failure.getClass().getSimpleName());
        if (metrics != null) {
            metrics.counter("easyshell.ai.schedule.occurrence.failures", "stage", stage).increment();
        }
    }

    private static String safeZone(String value) {
        return value == null || value.isBlank() ? "Asia/Shanghai" : value.trim();
    }
}
