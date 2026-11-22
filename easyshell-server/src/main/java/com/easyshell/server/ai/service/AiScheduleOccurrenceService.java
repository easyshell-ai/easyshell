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
    private static final int MAX_SLOT_LENGTH = 96;

    private final JdbcTemplate jdbc;
    private io.micrometer.core.instrument.MeterRegistry metrics;

    public AiScheduleOccurrenceService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMetrics(io.micrometer.core.instrument.MeterRegistry metrics) { this.metrics = metrics; }

    public record Occurrence(String id, long scheduledTaskId, String slotKey, String state,
                             Long reportId, String taskId, String error, String createdAt,
                             Long createdAtEpochMs, String scheduledFor, Integer definitionVersion,
                             String definitionSnapshotJson, String targetSnapshotJson,
                             Long scanId, String runId, String skipReason) {}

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

    /**
     * Stable security occurrence claim. The caller owns the key shape:
     * scheduled_task_id + plan time + definition_version. Two instances or a double click that
     * resolve the same plan time race on the same unique (scheduled_task_id, slot_key) row.
     */
    public String claimSecurity(long scheduledTaskId, String slotKey, Instant scheduledFor,
                                int definitionVersion, String definitionSnapshotJson,
                                String targetSnapshotJson) {
        if (slotKey == null || slotKey.isBlank() || slotKey.length() > MAX_SLOT_LENGTH) {
            throw new IllegalArgumentException("Invalid security occurrence key");
        }
        if (definitionVersion < 1) throw new IllegalArgumentException("definitionVersion must be positive");
        String id = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        try {
            jdbc.update("INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,"
                            + "scheduled_for,definition_version,definition_snapshot_json,"
                            + "target_snapshot_json,created_at,updated_at) "
                            + "VALUES(?,?,?,'CLAIMED',?,?,?,?,?,?)",
                    id, scheduledTaskId, slotKey,
                    scheduledFor == null ? null : LocalDateTime.ofInstant(scheduledFor, ZoneOffset.UTC),
                    definitionVersion, definitionSnapshotJson, targetSnapshotJson, now, now);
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

    /** Security scan was admitted and its AI run started. */
    public void sentScan(String id, Long scanId, String runId) {
        updateSecurity(id, "SENT", scanId, runId, null, null,
                "CLAIMED");
    }

    /** The run id is known only after chat admission; it may arrive after a fast WAITING event. */
    public void attachRun(String id, String runId) {
        if (id == null || runId == null) return;
        try {
            jdbc.update("UPDATE ai_schedule_occurrence SET run_id=?,updated_at=? WHERE id=?",
                    runId, LocalDateTime.now(ZoneOffset.UTC), id);
        } catch (RuntimeException failure) { reportFailure("attachRun", id, failure); }
    }

    /** AI run is waiting for a user answer or a risk confirmation. */
    public void waitingScan(String id, String runId) {
        updateSecurity(id, "WAITING", null, runId, null, null,
                "CLAIMED", "SENT", "WAITING");
    }

    /** Terminal scan status, including a stopped/unknown run (never retried). */
    public void finishScan(String id, String state, String runId, String error) {
        if (!"COMPLETED".equals(state) && !"FAILED".equals(state) && !"CANCELLED".equals(state)
                && !"PARTIAL".equals(state)) {
            throw new IllegalArgumentException("Unsupported security occurrence state: " + state);
        }
        updateSecurity(id, state, null, runId, error, null, "CLAIMED", "SENT", "WAITING");
    }

    /**
     * A scheduled scan waited long enough that its question/confirmation/continuation expired or
     * was cancelled. This is a distinct terminal occurrence state; the old intent is not retried.
     */
    public void waitingExpiredScan(String id, String reason) {
        updateSecurity(id, "WAITING_EXPIRED", null, null, reason, reason,
                "CLAIMED", "SENT", "WAITING");
    }

    /** Target/actor/policy precondition was not met. No AI run starts and no retry is scheduled. */
    public void skipped(String id, String reason) {
        updateSecurity(id, "SKIPPED", null, null, reason, reason, "CLAIMED");
    }

    /** Another occurrence of the same plan is PENDING/RUNNING/WAITING; link it when known. */
    public void skippedOverlap(String id, String reason, Long originalScanId) {
        String originalRunId = originalScanId == null ? null : runIdForScan(originalScanId);
        updateSecurity(id, "SKIPPED_OVERLAP", originalScanId, originalRunId, reason, reason, "CLAIMED");
    }

    private String runIdForScan(Long scanId) {
        try {
            List<String> values = jdbc.queryForList(
                    "SELECT run_id FROM ai_schedule_occurrence WHERE scan_id=? AND run_id IS NOT NULL "
                            + "ORDER BY created_at DESC LIMIT 1", String.class, scanId);
            return values.isEmpty() ? null : values.get(0);
        } catch (RuntimeException failure) {
            reportFailure("overlapRun", String.valueOf(scanId), failure);
            return null;
        }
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
        return jdbc.query("SELECT id,scheduled_task_id,slot_key,state,report_id,task_id,error,created_at,"
                        + "scheduled_for,definition_version,definition_snapshot_json,target_snapshot_json,"
                        + "scan_id,run_id,skip_reason "
                        + "FROM ai_schedule_occurrence WHERE scheduled_task_id=? "
                        + "ORDER BY created_at DESC LIMIT ?",
                (rs, n) -> {
                    var created = rs.getTimestamp(8);
                    var scheduled = rs.getTimestamp(9);
                    return new Occurrence(rs.getString(1), rs.getLong(2), rs.getString(3),
                            rs.getString(4), (Long) rs.getObject(5), rs.getString(6), rs.getString(7),
                            created == null ? null : created.toLocalDateTime().toString(),
                            created == null ? null
                                    : created.toLocalDateTime().toInstant(ZoneOffset.UTC).toEpochMilli(),
                            scheduled == null ? null : scheduled.toLocalDateTime().toString(),
                            (Integer) rs.getObject(10), rs.getString(11), rs.getString(12),
                            (Long) rs.getObject(13), rs.getString(14), rs.getString(15));
                },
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

    private void updateSecurity(String id, String state, Long scanId, String runId,
                                String error, String skipReason, String... allowedFrom) {
        if (id == null) return;
        String placeholders = String.join(",", java.util.Collections.nCopies(allowedFrom.length, "?"));
        StringBuilder sql = new StringBuilder("UPDATE ai_schedule_occurrence SET state=?,"
                + "error=?,skip_reason=?,updated_at=?");
        java.util.ArrayList<Object> args = new java.util.ArrayList<>();
        args.add(state);
        args.add(error == null ? null : error.substring(0, Math.min(500, error.length())));
        args.add(skipReason == null ? null : skipReason.substring(0, Math.min(500, skipReason.length())));
        args.add(LocalDateTime.now(ZoneOffset.UTC));
        if (scanId != null) {
            sql.append(",scan_id=?");
            args.add(scanId);
        }
        if (runId != null) {
            sql.append(",run_id=?");
            args.add(runId);
        }
        sql.append(" WHERE id=? AND state IN (").append(placeholders).append(")");
        args.add(id);
        args.addAll(java.util.Arrays.asList(allowedFrom));
        try {
            jdbc.update(sql.toString(), args.toArray());
        } catch (RuntimeException failure) { reportFailure("updateSecurity", id, failure); }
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
