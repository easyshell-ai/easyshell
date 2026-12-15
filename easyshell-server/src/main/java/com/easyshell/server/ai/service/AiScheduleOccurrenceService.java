package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/** Cross-instance occurrence claims. A claimed slot is never re-dispatched as a new occurrence. */
@Service
public class AiScheduleOccurrenceService {
    private static final com.fasterxml.jackson.databind.ObjectMapper SNAPSHOTS =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Logger log = LoggerFactory.getLogger(AiScheduleOccurrenceService.class);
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
                             Long scanId, String runId, String skipReason, ScheduledScriptCron.Snapshot calendar) {}

    private static ScheduledScriptCron.Snapshot calendar(String snapshot) {
        if (snapshot == null || snapshot.isBlank()) return null;
        try {
            var calendar = SNAPSHOTS.readTree(snapshot).path("calendar");
            if (!calendar.isObject()) return null;
            var value = SNAPSHOTS.treeToValue(calendar, ScheduledScriptCron.Snapshot.class);
            if (value.overlapPolicy() == null || value.timeZone() == null || value.timeZone().length() > 64
                    || value.local() == null || value.offset() == null) return null;
            LocalDateTime.parse(value.local());
            java.time.ZoneOffset.of(value.offset());
            return value;
        } catch (com.fasterxml.jackson.core.JsonProcessingException | java.time.DateTimeException invalid) {
            return null;
        }
    }

    record ScriptSlot(long scheduleId, String key, long epoch, int version) {}

    boolean recorded(ScriptSlot slot) {
        return !jdbc.queryForList("SELECT id FROM ai_schedule_occurrence WHERE scheduled_task_id=? AND slot_key=?",
                String.class, slot.scheduleId(), slot.key()).isEmpty();
    }

    boolean active(long scheduleId) {
        return !jdbc.queryForList("SELECT id FROM ai_schedule_occurrence WHERE active_schedule_id=?",
                String.class, scheduleId).isEmpty();
    }

    /** The caller holds the definition lock. A constraint conflict must roll back the cursor too. */
    String recordScript(ScriptSlot slot, String state, String reason, String intent, String targets, Instant now) {
        String id = UUID.randomUUID().toString();
        boolean claimed = "CLAIMED".equals(state);
        LocalDateTime created = StorageTime.encode(now);
        jdbc.update("""
                INSERT INTO ai_schedule_occurrence
                  (id,scheduled_task_id,slot_key,state,planned_epoch,scheduled_for,definition_version,
                   definition_snapshot_json,target_snapshot_json,active_schedule_id,next_check_at,
                   skip_reason,error,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,CASE WHEN ?='CLAIMED' THEN TIMESTAMPADD(SECOND,120,CURRENT_TIMESTAMP(6)) END,
                       ?,?,?,?)
                """, id, slot.scheduleId(), slot.key(), state, slot.epoch(),
                StorageTime.encode(Instant.ofEpochSecond(slot.epoch())), slot.version(),
                intent, targets, claimed ? slot.scheduleId() : null, state,
                state.startsWith("SKIPPED") ? reason : null, "FAILED".equals(state) ? reason : null, created, created);
        return id;
    }

    /** Submission may already have committed even if its caller observed an exception. */
    boolean failUnbound(String id, String reason) {
        try {
            return jdbc.update("""
                    UPDATE ai_schedule_occurrence
                    SET state='FAILED',error=?,active_schedule_id=NULL,next_check_at=NULL,updated_at=?
                    WHERE id=? AND planned_epoch IS NOT NULL AND state='CLAIMED'
                      AND active_schedule_id=scheduled_task_id
                      AND task_id IS NULL AND report_id IS NULL AND pending_task_id IS NULL
                    """, reason, StorageTime.now(), id) == 1;
        } catch (RuntimeException failure) {
            reportFailure("failUnbound", id, failure);
            return false;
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
        LocalDateTime now = StorageTime.now();
        try {
            jdbc.update("INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,"
                            + "scheduled_for,definition_version,definition_snapshot_json,"
                            + "target_snapshot_json,created_at,updated_at) "
                            + "VALUES(?,?,?,'CLAIMED',?,?,?,?,?,?)",
                    id, scheduledTaskId, slotKey,
                    scheduledFor == null ? null : StorageTime.encode(scheduledFor),
                    definitionVersion, definitionSnapshotJson, targetSnapshotJson, now, now);
            return id;
        } catch (DuplicateKeyException claimed) {
            return null;
        }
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
            jdbc.update("UPDATE ai_schedule_occurrence SET run_id=?,updated_at=? WHERE id=? AND planned_epoch IS NULL AND run_id IS NULL",
                    runId, StorageTime.now(), id);
        } catch (RuntimeException failure) { reportFailure("attachRun", id, failure); }
    }

    /** AI run is waiting for a user answer or a risk confirmation. */
    public void waitingScan(String id, String runId) {
        updateSecurity(id, "WAITING", null, runId, null, null,
                "CLAIMED", "SENT", "WAITING");
    }

    /** A successor is a new attempt of the same occurrence, not another schedule admission. */
    public void resumedScan(String id, String runId) {
        if (runId == null || runId.isBlank()) return;
        updateSecurity(id, "SENT", null, runId, null, null, "WAITING", "SENT");
    }

    /** Terminal scan status, including a stopped/unknown run (never retried). */
    public void finishScan(String id, String state, String runId, String error) {
        if (!"COMPLETED".equals(state) && !"FAILED".equals(state) && !"CANCELLED".equals(state)
                && !"PARTIAL".equals(state)) {
            throw new IllegalArgumentException("Unsupported security occurrence state: " + state);
        }
        updateSecurity(id, state, null, runId, "COMPLETED".equals(state) ? null : error, null,
                "CLAIMED", "SENT", "WAITING");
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

    public List<Occurrence> list(long scheduledTaskId, int limit) {
        return list(scheduledTaskId, limit, null, null);
    }

    public List<Occurrence> list(long scheduledTaskId, int limit, Long scanId, Long reportId) {
        int bounded = Math.max(1, Math.min(100, limit));
        var args = new java.util.ArrayList<Object>();
        args.add(scheduledTaskId);
        String filter = "";
        if (scanId != null) {
            filter = "AND scan_id=? AND state NOT IN ('SKIPPED','SKIPPED_OVERLAP') ";
            args.add(scanId);
        } else if (reportId != null) {
            filter = "AND report_id=? ";
            args.add(reportId);
        }
        args.add(bounded);
        return jdbc.query("SELECT id,scheduled_task_id,slot_key,state,report_id,task_id,error,created_at,"
                        + "scheduled_for,definition_version,definition_snapshot_json,target_snapshot_json,"
                        + "scan_id,run_id,skip_reason,planned_epoch "
                        + "FROM ai_schedule_occurrence WHERE scheduled_task_id=? " + filter
                        + "ORDER BY created_at DESC,id DESC LIMIT ?",
                (rs, n) -> {
                    var created = rs.getObject(8, LocalDateTime.class);
                    var scheduled = rs.getObject(9, LocalDateTime.class);
                    Long epoch = (Long) rs.getObject(16);
                    return new Occurrence(rs.getString(1), rs.getLong(2), rs.getString(3),
                            rs.getString(4), (Long) rs.getObject(5), rs.getString(6), rs.getString(7),
                            StorageTime.iso(created),
                            created == null ? null : StorageTime.instant(created).toEpochMilli(),
                            epoch != null ? Instant.ofEpochSecond(epoch).toString()
                                    : StorageTime.iso(scheduled),
                            (Integer) rs.getObject(10), rs.getString(11), rs.getString(12),
                            (Long) rs.getObject(13), rs.getString(14), rs.getString(15), calendar(rs.getString(11)));
                },
                args.toArray());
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
        args.add(StorageTime.now());
        if (scanId != null) {
            sql.append(",scan_id=?");
            args.add(scanId);
        }
        if (runId != null) {
            sql.append(",run_id=?");
            args.add(runId);
        }
        sql.append(" WHERE id=? AND planned_epoch IS NULL AND state IN (").append(placeholders).append(")");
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

}
