package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService.ScriptSlot;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.ScheduleCalendar;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** A candidate is a hint. Only a locked, current definition can advance its cursor and reserve a slot. */
@Slf4j
@Service
public class ScheduledScriptClaims {
    static final int BATCH = 16;
    private static final int GRACE_SECONDS = 10;
    private final JdbcTemplate jdbc;
    private final AiScheduledTaskRepository schedules;
    private final AiScheduleOccurrenceService occurrences;
    private final ScheduledScriptTargets targets;
    private final ScheduledConfirmationTracker tracker;
    private final LiteUserAccess users;
    private final AuditLogService audit;
    private final ObjectMapper json;
    private final Clock clock;

    public ScheduledScriptClaims(JdbcTemplate jdbc, AiScheduledTaskRepository schedules,
                                 AiScheduleOccurrenceService occurrences, ScheduledScriptTargets targets,
                                 ScheduledConfirmationTracker tracker, LiteUserAccess users, AuditLogService audit,
                                 ObjectMapper json, Optional<Clock> clock) {
        this.jdbc = jdbc;
        this.schedules = schedules;
        this.occurrences = occurrences;
        this.targets = targets;
        this.tracker = tracker;
        this.users = users;
        this.audit = audit;
        this.json = json;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    record Candidate(long id, int version, Long epoch) {}
    record Pending(long scheduleId, ScheduledScriptIntent intent) {}

    List<Candidate> due() {
        return jdbc.query("""
                SELECT id,definition_version,script_due_epoch FROM ai_scheduled_task
                WHERE script_due_epoch<=? ORDER BY script_due_epoch,id LIMIT ?
                """, (rs, n) -> new Candidate(rs.getLong(1), rs.getInt(2), rs.getLong(3)),
                clock.instant().getEpochSecond(), BATCH);
    }

    /** Startup keyset scan. Invalid definitions are handled, not retried as claim failures. */
    List<Candidate> uninitialized(long afterId) {
        return jdbc.query("""
                SELECT id,definition_version FROM ai_scheduled_task
                WHERE script_due_epoch IS NULL AND id>? AND enabled=TRUE AND UPPER(task_type)<>'SECURITY_SCAN'
                ORDER BY id LIMIT ?
                """, (rs, n) -> new Candidate(rs.getLong(1), rs.getInt(2), null), afterId, BATCH);
    }

    /** Returning through this transaction boundary commits the journal before local handoff. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public String claim(Candidate candidate) {
        AiScheduledTask task = schedules.tryLockById(candidate.id()).orElse(null);
        // A busy due row remains visible to due(). A legacy row has no cursor yet, so the
        // startup scan must revisit it without waiting on an edit or blocking other schedules.
        if (task == null && candidate.epoch() == null) {
            throw new CannotAcquireLockException("Legacy schedule unavailable during initialization");
        }
        if (task == null || !Objects.equals(candidate.version(), task.getDefinitionVersion())
                || !Objects.equals(candidate.epoch(), task.getScriptDueEpoch())) return null;

        Long due = candidate.epoch();
        if (task.isSecurityScan() || !Boolean.TRUE.equals(task.getEnabled()) || task.requiresCreatorReview()
                || candidate.version() < 1) {
            if (due != null) advance(task, null);
            return null;
        }
        Instant now = clock.instant();
        if (due != null && due > now.getEpochSecond()) return null;
        ScheduleCalendar calendar;
        long next;
        try {
            calendar = ScheduledScriptCron.calendar(task);
            // Jump directly to the first future instant, regardless of how long the server was down.
            next = calendar.next(now).getEpochSecond();
        } catch (BusinessException invalid) {
            if (due != null) advance(task, null);
            log.warn("Invalid script schedule id={} version={}", candidate.id(), candidate.version());
            return null;
        }
        advance(task, next);
        if (due == null) return null;

        if (due <= 0) {
            log.warn("Invalid script cursor schedule={} epoch={}", candidate.id(), due);
            return null;
        }
        var slot = new ScriptSlot(task.getId(), "cron:" + due, due, candidate.version());
        if (occurrences.recorded(slot)) return null;
        if (now.isAfter(Instant.ofEpochSecond(due).plusSeconds(GRACE_SECONDS))) {
            skip(task, slot, "SKIPPED", "MISSED_SLOT", now);
            return null;
        }
        if (calendar.next(Instant.ofEpochSecond(due - 1)).getEpochSecond() != due) {
            skip(task, slot, "SKIPPED", "INVALID_SLOT", now);
            return null;
        }
        return admit(task, slot, false, now);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public String manual(long id, int expectedVersion, Long actor, String requestKey) {
        String key = manualKey(requestKey);
        Instant now = clock.instant();
        var slot = new ScriptSlot(id, key, now.getEpochSecond(), expectedVersion);
        // A committed retry needs authorization, but no write lock that could interfere with a send.
        // On a miss, load the entity for the first time under lock and recheck the key below.
        boolean replay = requestKey != null && occurrences.recorded(slot);
        AiScheduledTask task = (replay ? schedules.findById(id) : schedules.lockById(id))
                .orElseThrow(() -> new BusinessException(404, "NOT_FOUND"));
        AiSchedulerService.requireCreator(task, actor);
        AiSchedulerService.requireCreatorReviewComplete(task);
        users.requireActive(actor);
        if (task.isSecurityScan() || expectedVersion < 1 || !Objects.equals(expectedVersion, task.getDefinitionVersion())) {
            throw new BusinessException(409, "SCHEDULE_DEFINITION_CHANGED");
        }
        if (replay || occurrences.recorded(slot)) return null;
        // Manual runs may use a paused definition, but never move its automatic cursor.
        ScheduledScriptCron.calendar(task).next(now);
        return admit(task, slot, true, now);
    }

    private void advance(AiScheduledTask task, Long next) {
        jdbc.update("UPDATE ai_scheduled_task SET script_due_epoch=? WHERE id=? AND definition_version=?",
                next, task.getId(), task.getDefinitionVersion());
    }

    private void skip(AiScheduledTask task, ScriptSlot slot, String state, String reason, Instant now) {
        var calendar = ScheduledScriptCron.snapshot(task, Instant.ofEpochSecond(slot.epoch()));
        occurrences.recordScript(slot, state, reason, serialize(java.util.Map.of("calendar", calendar)), null, now);
    }

    private String admit(AiScheduledTask task, ScriptSlot slot, boolean manual, Instant now) {
        if (occurrences.active(slot.scheduleId()) || tracker.legacyBusy(slot.scheduleId())) {
            skip(task, slot, "SKIPPED_OVERLAP", "ACTIVE_OCCURRENCE", now);
            return null;
        }

        var calendar = ScheduledScriptCron.snapshot(task, Instant.ofEpochSecond(slot.epoch()));
        String failure = null;
        String definition = null;
        String snapshot = null;
        if (!manual) {
            try {
                users.requireActive(task.executionActor());
            } catch (BusinessException inactive) {
                failure = "EXECUTION_ACCOUNT_UNAVAILABLE";
            }
        }
        String script = ScheduledScriptIntent.script(task);
        if (failure == null && (script == null || script.isBlank())) failure = "EMPTY_SCRIPT";
        if (failure == null && ScheduledScriptIntent.hasParameters(script)) failure = "SCHEDULE_PARAMETERS_REQUIRED";
        if (failure == null) {
            definition = serialize(ScheduledScriptIntent.of(task, manual, script).withCalendar(calendar));
            var captured = targets.capture(task);
            snapshot = serialize(captured);
            if (!captured.complete()) failure = "TARGET_COVERAGE_INCOMPLETE";
        }
        if (failure == null) {
            return occurrences.recordScript(slot, "CLAIMED", null, definition, snapshot, now);
        }
        if (definition == null) definition = serialize(java.util.Map.of("calendar", calendar));
        String id = occurrences.recordScript(slot, "FAILED", failure, definition, snapshot, now);
        Long actor = task.executionActor();
        audit.log(actor, "account:" + actor, "SCHEDULED_TASK_EXECUTE", "ai_scheduled_task",
                String.valueOf(task.getId()), "executionAccount=" + actor + ", source="
                        + (manual ? "manual" : "scheduler") + ", occurrence=" + id + ", " + failure,
                manual ? null : "scheduler", "failure");
        return null;
    }

    /** Audit context only. The dispatch transaction independently locks and verifies all evidence. */
    Pending pending(String id) {
        return jdbc.query("""
                SELECT scheduled_task_id,definition_snapshot_json FROM ai_schedule_occurrence
                WHERE id=? AND state='CLAIMED' AND planned_epoch IS NOT NULL
                  AND active_schedule_id=scheduled_task_id AND next_check_at>CURRENT_TIMESTAMP(6)
                """, rs -> {
            if (!rs.next()) return null;
            try {
                return new Pending(rs.getLong(1), json.readValue(rs.getString(2), ScheduledScriptIntent.class));
            } catch (JsonProcessingException invalid) {
                throw new IllegalStateException("Invalid script intent", invalid);
            }
        }, id);
    }

    private String serialize(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize script evidence", failure);
        }
    }

    static String manualKey(String key) {
        if (key == null) key = UUID.randomUUID().toString();
        if (!key.matches("[!-~]{1,128}")) throw new BusinessException(400, "SCHEDULE_RUN_KEY_INVALID");
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.US_ASCII));
            return "manual:" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
