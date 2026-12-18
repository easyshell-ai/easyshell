package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.InvestigationRef;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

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
                             Long scanId, String runId, String skipReason, ScheduledScriptCron.Snapshot calendar,
                             String triggerKind, Long requestedBy, String reasonCode, Integer inactiveTargetCount) {}

    enum ScanSkip {
        EXECUTION_ACCOUNT_NOT_BOUND, EXECUTION_ACCOUNT_DISABLED, INVALID_SECURITY_POLICY,
        TARGET_RESOLUTION_FAILED, TARGET_LIMIT_EXCEEDED, NO_TARGET_HOSTS, TARGET_NOT_ACTIVE,
        SCHEDULE_DEFINITION_CHANGED
    }

    // Only the script journal with a planned epoch writes fixed failure codes. Scan errors are diagnostics.
    private static String reasonCode(boolean script, String state, String skip, String error) {
        if ("SKIPPED".equals(state) && skip != null) {
            if (script) return "MISSED_SLOT".equals(skip) || "INVALID_SLOT".equals(skip) ? skip : null;
            for (ScanSkip code : ScanSkip.values()) if (code.name().equals(skip)) return skip;
        }
        if (!script || error == null) return null;
        return switch (state) {
            case "FAILED" -> switch (error) {
                case "EXECUTION_ACCOUNT_UNAVAILABLE", "EMPTY_SCRIPT", "SCHEDULE_PARAMETERS_REQUIRED",
                     "TARGET_COVERAGE_INCOMPLETE", "WORKER_QUEUE_FULL", "SCHEDULE_TARGET_BUSY",
                     "SCHEDULE_CAPACITY_EXHAUSTED", "DISPATCH_CONFIRMATION_UNAVAILABLE", "SUBMISSION_FAILED",
                     "CLAIM_EXPIRED", "JOBS_FAILED", "CONFIRMATION_INVALID" -> error;
                default -> null;
            };
            case "CANCELLED" -> switch (error) {
                case "CONFIRMATION_REJECTED", "CONFIRMATION_EXPIRED", "CONFIRMATION_INVALID",
                     "EXECUTION_ACCOUNT_UNAVAILABLE" -> error;
                default -> null;
            };
            case "UNKNOWN" -> "EXECUTION_EVIDENCE_INCOMPLETE".equals(error) ? error : null;
            default -> null;
        };
    }

    private static Integer inactiveTargetCount(String code, String snapshot) {
        if (!ScanSkip.TARGET_NOT_ACTIVE.name().equals(code) || snapshot == null) return null;
        try {
            var data = SNAPSHOTS.readTree(snapshot);
            if (positiveId(data.path("schemaVersion")) != 1) return null;
            var inactive = data.path("inactiveAgentIds");
            if (!inactive.isArray() || inactive.isEmpty() || inactive.size() > 50) return null;
            var unique = new java.util.HashSet<String>();
            for (var id : inactive) {
                if (!id.isTextual() || id.textValue().isBlank() || !unique.add(id.textValue())) return null;
            }
            return unique.size();
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return null;
        }
    }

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

    record ScriptSlot(long scheduleId, String key, long epoch, int version, ScheduleTrigger trigger) {}

    public record ManualReceipt(long scheduledTaskId, int definitionVersion, String status, String occurrenceId, String state) {}

    /** An asynchronous scan can still be preparing its claim. A miss never authorizes another run. */
    public ManualReceipt manualReceipt(long task, long actor, int version, String key) {
        if (key == null) throw BusinessException.coded(400, "SCHEDULE_RUN_KEY_INVALID");
        if (version < 1) throw BusinessException.coded(400, "SCHEDULE_DEFINITION_VERSION_INVALID");
        String script = ScheduledScriptClaims.manualKey(key);
        String scan = SecurityScanPlanKey.manual(task, actor, version, key);
        return jdbc.query("""
                SELECT id,state,slot_key,planned_epoch,definition_version,trigger_kind,requested_by
                FROM ai_schedule_occurrence WHERE scheduled_task_id=? AND slot_key IN (?,?)
                """, rs -> {
            if (!rs.next()) return new ManualReceipt(task, version, "UNKNOWN", null, null);
            String expected = rs.getObject("planned_epoch") == null ? scan : script;
            if (!expected.equals(rs.getString("slot_key")) || version != rs.getInt("definition_version")
                    || !ScheduleTrigger.matches(rs, ScheduleTrigger.manual(actor))) throw intentConflict();
            var receipt = new ManualReceipt(task, version, "RECORDED", rs.getString("id"), rs.getString("state"));
            if (rs.next()) throw intentConflict();
            return receipt;
        }, task, script, scan);
    }

    private static BusinessException intentConflict() {
        return BusinessException.coded(409, "SCHEDULE_RUN_KEY_CONFLICT");
    }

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
                   skip_reason,error,created_at,updated_at,trigger_kind,requested_by)
                VALUES(?,?,?,?,?,?,?,?,?,?,CASE WHEN ?='CLAIMED' THEN TIMESTAMPADD(SECOND,120,CURRENT_TIMESTAMP(6)) END,
                       ?,?,?,?,?,?)
                """, id, slot.scheduleId(), slot.key(), state, slot.epoch(),
                StorageTime.encode(Instant.ofEpochSecond(slot.epoch())), slot.version(),
                intent, targets, claimed ? slot.scheduleId() : null, state,
                state.startsWith("SKIPPED") ? reason : null, "FAILED".equals(state) ? reason : null, created, created,
                slot.trigger().kind().name(), slot.trigger().requestedBy());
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
                                String targetSnapshotJson, ScheduleTrigger trigger) {
        if (slotKey == null || slotKey.isBlank() || slotKey.length() > MAX_SLOT_LENGTH) {
            throw new IllegalArgumentException("Invalid security occurrence key");
        }
        if (definitionVersion < 1) throw new IllegalArgumentException("definitionVersion must be positive");
        String id = UUID.randomUUID().toString();
        LocalDateTime now = StorageTime.now();
        try {
            jdbc.update("INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,"
                            + "scheduled_for,definition_version,definition_snapshot_json,"
                            + "target_snapshot_json,created_at,updated_at,trigger_kind,requested_by) "
                            + "VALUES(?,?,?,'CLAIMED',?,?,?,?,?,?,?,?)",
                    id, scheduledTaskId, slotKey,
                    scheduledFor == null ? null : StorageTime.encode(scheduledFor),
                    definitionVersion, definitionSnapshotJson, targetSnapshotJson, now, now,
                    trigger.kind().name(), trigger.requestedBy());
            return id;
        } catch (DuplicateKeyException claimed) {
            return null;
        }
    }

    public record ScanClaim(ChatLaunch.Schedule schedule, String slotKey, long actor, String definition) {}

    /** A prior release could mark SENT with only a scan ID. Only recovery may accept that gap. */
    @Transactional(propagation = Propagation.MANDATORY)
    public ScanClaim lockScanClaim(String occurrence, long task, Long legacyScan) {
        return jdbc.query("""
                SELECT id,slot_key,definition_version,definition_snapshot_json,trigger_kind,requested_by
                FROM ai_schedule_occurrence
                WHERE id=? AND scheduled_task_id=? AND planned_epoch IS NULL AND run_id IS NULL
                  AND error IS NULL AND skip_reason IS NULL
                  AND task_id IS NULL AND report_id IS NULL AND pending_task_id IS NULL AND active_schedule_id IS NULL
                  AND ((state='CLAIMED' AND scan_id IS NULL) OR (state='SENT' AND scan_id=?)) FOR UPDATE
                """, rs -> rs.next() ? scanClaim(rs, occurrence, task, legacyScan != null) : null,
                occurrence, task, legacyScan);
    }

    private static ScanClaim scanClaim(java.sql.ResultSet rs, String occurrence, long task, boolean allowLegacy)
            throws java.sql.SQLException {
        String key = rs.getString("slot_key");
        int version = rs.getInt("definition_version");
        String snapshot = rs.getString("definition_snapshot_json");
        if (!occurrence.equals(rs.getString("id")) || version < 1 || key == null || snapshot == null) return null;
        try {
            var data = SNAPSHOTS.readTree(snapshot);
            if (data == null || !data.path("manual").isBoolean()
                    || !"SCHEDULED".equals(data.path("scanType").textValue())
                    || !key.equals(data.path("occurrenceKey").textValue())
                    || positiveId(data.path("scheduledTaskId")) != task
                    || positiveId(data.path("definitionVersion")) != version
                    || positiveId(data.path("executionActor")) == 0) return null;
            boolean manual = data.get("manual").booleanValue();
            ScheduleTrigger trigger = null;
            if (data.has("trigger")) {
                var frozen = data.get("trigger");
                if (positiveId(data.path("schemaVersion")) != 2 || !frozen.path("kind").isTextual()
                        || manual && positiveId(frozen.path("requestedBy")) == 0
                        || !manual && frozen.hasNonNull("requestedBy")) return null;
                trigger = SNAPSHOTS.treeToValue(frozen, ScheduleTrigger.class);
                if (trigger == null || trigger.manual() != manual) return null;
            } else if (!allowLegacy || data.has("schemaVersion") && positiveId(data.get("schemaVersion")) != 1) {
                return null;
            }
            if (!ScheduleTrigger.matches(rs, trigger)) return null;
            return new ScanClaim(new ChatLaunch.Schedule(task, occurrence, version, manual,
                    trigger == null ? null : trigger.requestedBy()),
                    key, data.get("executionActor").longValue(), snapshot);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return null;
        }
    }

    private static long positiveId(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0 ? value.longValue() : 0;
    }

    /** The exact claim must move with the scan, snapshot and turn, before any subscriber can run. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void bindScan(ChatLaunch.Investigation start, String slotKey, String definition, String runId) {
        var schedule = start.schedule();
        var expected = new ScanClaim(schedule, slotKey, start.actorId(), definition);
        if (runId == null || runId.isBlank()
                || !expected.equals(lockScanClaim(schedule.occurrenceId(), schedule.taskId(), null))
                || jdbc.update("""
                UPDATE ai_schedule_occurrence SET state='SENT',scan_id=?,run_id=?,updated_at=?
                WHERE id=? AND state='CLAIMED' AND scan_id IS NULL AND run_id IS NULL
                """, start.scanId(), runId, StorageTime.now(), schedule.occurrenceId()) != 1) {
            throw new IllegalStateException("Security occurrence binding conflict");
        }
    }

    enum AttemptCheck { ORIGIN, LOCKED, SUCCESSOR }

    static void requireScanAttempt(JdbcTemplate jdbc, InvestigationRef scan, String run, AttemptCheck check) {
        if (run == null || run.isBlank() || scan.occurrenceId() == null) throw new InvestigationHandoff.Conflict();
        var matches = jdbc.query("""
                SELECT o.id,o.slot_key,o.definition_version,o.definition_snapshot_json,o.run_id,o.state,
                       o.trigger_kind,o.requested_by,
                       h.definition_snapshot_json AS frozen,h.ai_run_id
                FROM ai_schedule_occurrence o JOIN host_security_scan h ON h.id=o.scan_id AND h.occurrence_id=o.id
                    AND h.scheduled_task_id=o.scheduled_task_id AND h.actor_user_id=? AND h.scan_type='SCHEDULED'
                WHERE o.id=? AND o.scheduled_task_id=? AND o.scan_id=? AND o.run_id=? AND o.state IN ('WAITING','SENT')
                  AND o.error IS NULL AND o.skip_reason IS NULL AND o.planned_epoch IS NULL
                  AND o.task_id IS NULL AND o.report_id IS NULL AND o.pending_task_id IS NULL AND o.active_schedule_id IS NULL
                """ + (check == AttemptCheck.LOCKED ? " FOR UPDATE" : ""), (rs, n) -> {
            var claim = scanClaim(rs, scan.occurrenceId(), scan.taskId(), true);
            return claim != null && claim.actor() == scan.actorId() && claim.definition().equals(rs.getString("frozen"))
                    && run.equals(rs.getString("run_id")) && run.equals(rs.getString("ai_run_id"))
                    && (check != AttemptCheck.SUCCESSOR || "SENT".equals(rs.getString("state")));
        }, scan.actorId(), scan.occurrenceId(), scan.taskId(), scan.scanId(), run);
        if (!matches.equals(List.of(true))) throw new InvestigationHandoff.Conflict();
    }

    /** The caller still holds the previous scan binding. A missed RUNNING event may advance it at close. */
    private void projectScan(HostSecurityScan scan, String state, String run, String error, String skip) {
        var ref = new InvestigationRef(scan.getId(), scan.getActorUserId(), scan.getScanType(),
                scan.getScheduledTaskId(), scan.getOccurrenceId());
        String previous = scan.getAiRunId();
        if (previous == null) {
            if (run != null || scan.getStatus() != HostSecurityScanStatus.PENDING) throw new InvestigationHandoff.Conflict();
            var claim = lockScanClaim(ref.occurrenceId(), ref.taskId(), ref.scanId());
            if (claim == null || claim.actor() != ref.actorId() || !claim.definition().equals(scan.getDefinitionSnapshotJson())) {
                throw new InvestigationHandoff.Conflict();
            }
        } else {
            requireScanAttempt(jdbc, ref, previous, AttemptCheck.LOCKED);
        }
        if (jdbc.update("""
                UPDATE ai_schedule_occurrence SET state=?,scan_id=?,run_id=?,error=?,skip_reason=?,updated_at=?
                WHERE id=? AND scheduled_task_id=?
                  AND ((scan_id=? AND state IN ('WAITING','SENT')) OR (scan_id IS NULL AND state='CLAIMED'))
                  AND (run_id=? OR (run_id IS NULL AND ? IS NULL))
                """, state, ref.scanId(), run, bounded(error), bounded(skip), StorageTime.now(),
                ref.occurrenceId(), ref.taskId(), ref.scanId(), previous, previous) != 1) {
            throw new InvestigationHandoff.Conflict();
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void waitingScan(HostSecurityScan scan) {
        if (scan.getAiRunId() == null) throw new InvestigationHandoff.Conflict();
        projectScan(scan, "WAITING", scan.getAiRunId(), null, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void resumedScan(HostSecurityScan scan, String runId) {
        if (runId == null || runId.isBlank()) throw new InvestigationHandoff.Conflict();
        projectScan(scan, "SENT", runId, null, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void finishScan(HostSecurityScan scan, HostSecurityScanStatus state, String runId, String error) {
        if (!state.terminal()) throw new IllegalArgumentException("Expected a terminal scan state");
        projectScan(scan, state.name(), runId, state == HostSecurityScanStatus.COMPLETED ? null : error, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void waitingExpiredScan(HostSecurityScan scan, String reason) {
        if (scan.getAiRunId() == null) throw new InvestigationHandoff.Conflict();
        projectScan(scan, "WAITING_EXPIRED", scan.getAiRunId(), reason, reason);
    }

    void failScanClaim(String id, String reason) {
        updateSecurity(id, "FAILED", null, null, reason, null);
    }

    /** Target/actor/policy precondition was not met. No AI run starts and no retry is scheduled. */
    void skipped(String id, ScanSkip reason) {
        updateSecurity(id, "SKIPPED", null, null, reason.name(), reason.name());
    }

    /** Another occurrence of the same plan is PENDING/RUNNING/WAITING; link it when known. */
    void skippedOverlap(String id, Long originalScanId) {
        String originalRunId = originalScanId == null ? null : runIdForScan(originalScanId);
        updateSecurity(id, "SKIPPED_OVERLAP", originalScanId, originalRunId, "SCAN_OVERLAP", "SCAN_OVERLAP");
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
                        + "scan_id,run_id,skip_reason,planned_epoch,trigger_kind,requested_by "
                        + "FROM ai_schedule_occurrence WHERE scheduled_task_id=? " + filter
                        + "ORDER BY created_at DESC,id DESC LIMIT ?",
                (rs, n) -> {
                    var created = rs.getObject(8, LocalDateTime.class);
                    var scheduled = rs.getObject(9, LocalDateTime.class);
                    Long epoch = (Long) rs.getObject(16);
                    String state = rs.getString("state");
                    String error = rs.getString("error");
                    String skip = rs.getString("skip_reason");
                    String targets = rs.getString("target_snapshot_json");
                    String code = reasonCode(epoch != null, state, skip, error);
                    return new Occurrence(rs.getString(1), rs.getLong(2), rs.getString(3),
                            state, (Long) rs.getObject(5), rs.getString(6), error,
                            StorageTime.iso(created),
                            created == null ? null : StorageTime.instant(created).toEpochMilli(),
                            epoch != null ? Instant.ofEpochSecond(epoch).toString()
                                    : StorageTime.iso(scheduled),
                            (Integer) rs.getObject(10), rs.getString(11), targets,
                            (Long) rs.getObject(13), rs.getString(14), skip, calendar(rs.getString(11)),
                            rs.getString("trigger_kind"), rs.getObject("requested_by", Long.class),
                            code, inactiveTargetCount(code, targets));
                },
                args.toArray());
    }

    private static String bounded(String text) {
        return text == null ? null : text.substring(0, Math.min(500, text.length()));
    }

    /** Best-effort diagnostics only for a claim that has not been bound to any scan. */
    private void updateSecurity(String id, String state, Long scanId, String runId, String error, String skipReason) {
        if (id == null) return;
        try {
            jdbc.update("""
                    UPDATE ai_schedule_occurrence SET state=?,scan_id=?,run_id=?,error=?,skip_reason=?,updated_at=?
                    WHERE id=? AND planned_epoch IS NULL AND state='CLAIMED' AND scan_id IS NULL AND run_id IS NULL
                    """, state, scanId, runId, bounded(error), bounded(skipReason), StorageTime.now(), id);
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
