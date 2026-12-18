package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** The same admission checks run on the initial attempt, the 449 fallback and the personal decision. */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ScheduledExecutionBinding {
    public static final String SOURCE = ScheduledDispatchWaves.SOURCE;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ScheduledScriptTargets targets;
    private final TaskTargetSnapshotRepository snapshots;
    private final ScheduledDispatchWaves waves;
    private final ScheduledConfirmationTracker tracker;

    /** Signed as a unit in the confirmation's targets_json, including the specific slot and selector evidence. */
    public record Scope(String occurrenceId, long scheduleId, String slot, long plannedEpoch,
                        ScheduledScriptIntent intent, ScheduledScriptTargets.Snapshot snapshot) {
        public Scope {
            Objects.requireNonNull(occurrenceId);
            Objects.requireNonNull(slot);
            Objects.requireNonNull(intent);
            Objects.requireNonNull(snapshot);
        }

        public boolean matches(AiScheduledTask schedule) {
            return intent.matches(schedule) && Objects.equals(scheduleId, schedule.getId())
                    && (intent.trigger() != null || intent.manual() == slot.startsWith("manual:"))
                    && snapshot.complete() && Objects.equals(snapshot.type(), schedule.getTargetType())
                    && new HashSet<>(snapshot.selectors()).equals(Arrays.stream(schedule.getTargetIds().split(",", -1))
                        .map(String::trim).collect(Collectors.toSet()));
        }
    }

    public record Locked(AiScheduledTask schedule, Scope scope, Long reportId) {
        public TaskCreateRequest request() {
            TaskCreateRequest request = new TaskCreateRequest();
            String name = "[定时] " + schedule.getName();
            int end = Math.min(128, name.length());
            if (Character.isHighSurrogate(name.charAt(end - 1))) end--;
            request.setName(name.substring(0, end));
            request.setScriptContent(ScheduledScriptIntent.script(schedule));
            request.setScriptType(scope.intent().interpreter());
            request.setTimeoutSeconds(scope.intent().timeoutSeconds());
            request.setAgentIds(scope.snapshot().agents());
            return request;
        }
    }

    public Locked claim(String occurrenceId) {
        // This unlocked lookup is only a routing hint. Recheck the key under the occurrence lock.
        var ids = jdbc.queryForList("SELECT scheduled_task_id FROM ai_schedule_occurrence WHERE id=?",
                Long.class, occurrenceId);
        if (ids.size() != 1) throw stale();
        return lock(ids.get(0), occurrenceId, null);
    }

    public Locked waiting(DispatchConfirmation confirmation, Scope signed) {
        var locked = lock(signed.scheduleId(), signed.occurrenceId(), confirmation.getPendingTaskId());
        if (!signed.equals(locked.scope()) || !Objects.equals(signed.intent().actor(), confirmation.getSubmittedBy())
                || !Objects.equals(ScheduledScriptIntent.script(locked.schedule()), confirmation.getFinalScript())
                || !signed.intent().interpreter().equals(confirmation.getScriptType())
                || !Objects.equals(signed.intent().timeoutSeconds(), confirmation.getTimeoutSeconds())) throw stale();
        requireSnapshot(signed, confirmation.getPendingTaskId());
        return locked;
    }

    private Locked lock(long scheduleId, String occurrenceId, String pendingId) {
        // Locking JDBC reads also see edits committed after an outer approval transaction's first JPA read.
        var schedule = definition(jdbc, scheduleId, true);
        var occurrence = lockOccurrence(jdbc, mapper, scheduleId, occurrenceId, pendingId);
        var scope = occurrence.scope();
        if (!scope.matches(schedule)) {
            // The decision will roll back. Only recheck after it releases the confirmation and schedule locks.
            if (pendingId != null) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK) tracker.reconcileDefinition(scheduleId);
                    }
                });
            }
            throw stale();
        }
        // The same actor's other waves take a nonblocking shared lock during send.
        String accountLock = jdbc.execute((ConnectionCallback<String>) connection ->
                "MySQL".equals(connection.getMetaData().getDatabaseProductName()) ? " FOR SHARE" : " FOR UPDATE");
        var active = jdbc.queryForList("SELECT status FROM sys_user WHERE id=?" + accountLock,
                Integer.class, scope.intent().actor());
        if (active.size() != 1 || !Integer.valueOf(1).equals(active.get(0)))
            throw new BusinessException(403, "Active user account required");
        targets.requireCurrent(scope.snapshot());
        return new Locked(schedule, scope, occurrence.reportId());
    }

    static AiScheduledTask definition(JdbcTemplate jdbc, long scheduleId, boolean lock) {
        var schedules = jdbc.query("SELECT * FROM ai_scheduled_task WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                BeanPropertyRowMapper.newInstance(AiScheduledTask.class), scheduleId);
        return schedules.isEmpty() ? null : schedules.get(0);
    }

    record Occurrence(Scope scope, Long reportId) {}

    static Occurrence lockOccurrence(JdbcTemplate jdbc, ObjectMapper mapper, long scheduleId,
                                     String occurrenceId, String pendingId) {
        var rows = jdbc.query("""
                SELECT id,slot_key,planned_epoch,definition_version,definition_snapshot_json,target_snapshot_json,
                       state,task_id,pending_task_id,report_id,trigger_kind,requested_by
                FROM ai_schedule_occurrence
                WHERE id=? AND scheduled_task_id=? AND active_schedule_id=scheduled_task_id
                  AND planned_epoch IS NOT NULL AND halted=FALSE AND current_wave=0
                  AND next_check_at IS NOT NULL AND (state<>'CLAIMED' OR next_check_at>CURRENT_TIMESTAMP(6))
                FOR UPDATE
                """, (rs, n) -> {
            var intent = read(mapper, rs.getString("definition_snapshot_json"), ScheduledScriptIntent.class);
            var snapshot = read(mapper, rs.getString("target_snapshot_json"), ScheduledScriptTargets.Snapshot.class);
            Long reportId = rs.getObject("report_id", Long.class);
            var scope = new Scope(rs.getString("id"), scheduleId, rs.getString("slot_key"),
                    rs.getLong("planned_epoch"), intent, snapshot);
            if (!Objects.equals(occurrenceId, scope.occurrenceId())
                    || !(pendingId == null ? "CLAIMED" : "WAITING").equals(rs.getString("state"))
                    || !Objects.equals(pendingId, rs.getString("pending_task_id"))
                    || !Objects.equals(pendingId, rs.getString("task_id"))
                    || (reportId == null) != (pendingId == null)
                    || !ScheduleTrigger.matches(rs, intent.trigger())
                    || intent.version() != rs.getInt("definition_version")) throw stale();
            return new Occurrence(scope, reportId);
        }, occurrenceId, scheduleId);
        if (rows.size() != 1) throw stale();
        return rows.get(0);
    }

    public Task dispatch(Scope scope, Supplier<Task> create) {
        Task task = waves.submit(scope.occurrenceId(), scope.snapshot(), create);
        // TaskService must set the durable discriminator before persisting either LOW or approved jobs.
        if (!SOURCE.equals(task.getSource())) throw stale();
        requireSnapshot(scope, task.getId());
        return task;
    }

    private void requireSnapshot(Scope scope, String taskId) {
        var actual = snapshots.findComplete(taskId).orElseThrow(ScheduledExecutionBinding::stale).targets();
        var expected = scope.snapshot().targets();
        if (actual.size() != expected.size() || !new HashSet<>(actual).equals(new HashSet<>(expected))) throw stale();
    }

    public void bind(Scope scope, long reportId, String taskId, boolean pending) {
        if (pending) requireSnapshot(scope, taskId);
        jdbc.update("INSERT INTO ai_inspect_report_task_binding(report_id,task_id) VALUES (?,?)", reportId, taskId);
        if (jdbc.update("""
                UPDATE ai_schedule_occurrence SET state=?,report_id=?,task_id=?,pending_task_id=?,
                    next_check_at=CURRENT_TIMESTAMP(6),updated_at=?
                WHERE id=? AND state='CLAIMED' AND scheduled_task_id=? AND active_schedule_id=scheduled_task_id
                  AND report_id IS NULL AND task_id IS NULL AND pending_task_id IS NULL AND halted=FALSE
                  AND next_check_at>CURRENT_TIMESTAMP(6)
                """, pending ? "WAITING" : "SENT", reportId, taskId, pending ? taskId : null,
                LocalDateTime.now(), scope.occurrenceId(), scope.scheduleId()) != 1) throw stale();
        // We still own the definition lock. A separate post-commit write could race the first
        // nonblocking send check and make an otherwise valid canary look like a concurrent edit.
        LocalDateTime started = LocalDateTime.now();
        jdbc.update("""
                UPDATE ai_scheduled_task SET last_run_at=? WHERE id=? AND definition_version=?
                  AND (last_run_at IS NULL OR last_run_at<?)
                """, started, scope.scheduleId(), scope.intent().version(), started);
    }

    public void confirmed(Locked locked, String pendingId, String executedId) {
        var scope = locked.scope();
        if (jdbc.update("""
                UPDATE ai_schedule_occurrence SET state='SENT',task_id=?,next_check_at=CURRENT_TIMESTAMP(6),updated_at=?
                WHERE id=? AND state='WAITING' AND scheduled_task_id=? AND active_schedule_id=scheduled_task_id
                  AND report_id=? AND task_id=? AND pending_task_id=? AND halted=FALSE
                """, executedId, LocalDateTime.now(), scope.occurrenceId(), scope.scheduleId(),
                locked.reportId(), pendingId, pendingId) != 1) throw stale();
        if (jdbc.update("""
                UPDATE ai_inspect_report SET status='running',execution_task_id=?,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND scheduled_task_id=? AND created_by=? AND pending_task_id=?
                  AND execution_task_id IS NULL AND status='pending_confirmation'
                """, executedId, locked.reportId(), scope.scheduleId(), scope.intent().actor(), pendingId) != 1) throw stale();
        if (jdbc.update("UPDATE ai_inspect_report_task_binding SET task_id=? WHERE report_id=? AND task_id=?",
                executedId, locked.reportId(), pendingId) != 1) throw stale();
    }

    static <T> T read(ObjectMapper mapper, String json, Class<T> type) {
        try {
            T value = mapper.readValue(json, type);
            if (value == null) throw stale();
            return value;
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw stale();
        }
    }

    private static BusinessException stale() {
        return new BusinessException(409, "Scheduled execution is no longer current");
    }
}
