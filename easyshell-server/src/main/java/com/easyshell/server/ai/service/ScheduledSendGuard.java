package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.service.ScheduledExecutionBinding.Scope;
import com.easyshell.server.ai.service.ScheduledScriptTargets.Snapshot;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Immutable evidence carried by the original process, plus current checks inside the send claim. */
@RequiredArgsConstructor
final class ScheduledSendGuard {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ScheduledScriptTargets targets;
    private final DispatchConfirmationHmac signatures;

    record Binding(Scope scope, String pending, String evidence, String task, String script, String provenance,
                   String definitionJson, String targetsJson) {
        String occurrence() { return scope.occurrenceId(); }
        long schedule() { return scope.scheduleId(); }
        ScheduledScriptIntent intent() { return scope.intent(); }
        Snapshot snapshot() { return scope.snapshot(); }
    }

    /** Called after the sole risk gate, with the schedule, occurrence and target locks still held. */
    Binding freeze(String occurrence, Snapshot snapshot, Task task, DispatchAuthority authority, String evidence) {
        var rows = jdbc.query("""
                SELECT o.scheduled_task_id,o.pending_task_id,o.definition_snapshot_json,o.target_snapshot_json,
                       o.slot_key,o.planned_epoch,o.trigger_kind,o.requested_by
                FROM ai_schedule_occurrence o JOIN ai_scheduled_task s ON s.id=o.scheduled_task_id
                WHERE o.id=? AND o.active_schedule_id=s.id AND o.planned_epoch IS NOT NULL
                  AND o.definition_version=s.definition_version AND o.current_wave=0 AND o.halted=FALSE
                  AND ((o.state='CLAIMED' AND o.task_id IS NULL AND o.pending_task_id IS NULL)
                    OR (o.state='WAITING' AND o.task_id=o.pending_task_id))
                """, (rs, n) -> {
            String pending = rs.getString("pending_task_id");
            String definition = rs.getString("definition_snapshot_json");
            String scope = rs.getString("target_snapshot_json");
            try {
                var intent = json.readValue(definition, ScheduledScriptIntent.class);
                if ((pending == null ? authority != null || evidence != null
                        : authority != DispatchAuthority.HUMAN_APPROVED || evidence == null)
                        || !ScheduleTrigger.matches(rs, intent.trigger())
                        || !snapshot.equals(json.readValue(scope, Snapshot.class))
                        || !Objects.equals(task.getCreatedBy(), intent.actor())
                        || !Objects.equals(task.getTimeoutSeconds(), intent.timeoutSeconds())
                        || !Objects.equals(task.getScriptType(), intent.interpreter())) throw invalid();
                var frozen = new Scope(occurrence, rs.getLong("scheduled_task_id"), rs.getString("slot_key"),
                        rs.getLong("planned_epoch"), intent, snapshot);
                return new Binding(frozen, pending, evidence, task.getId(),
                        task.getScriptContent(), task.getProvenanceJson(), definition, scope);
            } catch (JsonProcessingException malformed) {
                throw invalid();
            }
        }, occurrence);
        if (rows.size() != 1) throw invalid();
        return rows.get(0);
    }

    private static BusinessException invalid() {
        return new BusinessException(409, "SCHEDULE_DISPATCH_MISMATCH");
    }

    static final class ScheduleBusy extends RuntimeException {
        ScheduleBusy() { super(null, null, false, false); }
    }

    // Both wave release and each send use current evidence. On send the outer fence already
    // holds an identity; never wait for a parent that might itself be waiting for that identity.
    Long currentReport(Binding b, int wave, Set<String> resources) {
        if (b.pending() != null && !approved(b)) return null;
        var schedules = jdbc.query("""
                SELECT id,task_type,script_template,enabled,definition_version,created_by,execution_user_id,
                       target_type,target_ids FROM ai_scheduled_task WHERE id=? FOR UPDATE SKIP LOCKED
                """, BeanPropertyRowMapper.newInstance(AiScheduledTask.class), b.schedule());
        // A cursor update or overlap check also takes this lock. The unlocked read only
        // distinguishes contention from deletion; it must never authorize a send.
        if (schedules.isEmpty() && !jdbc.queryForList("SELECT id FROM ai_scheduled_task WHERE id=?",
                Long.class, b.schedule()).isEmpty()) throw new ScheduleBusy();
        if (schedules.size() != 1) return null;
        var schedule = schedules.get(0);
        if (!b.scope().matches(schedule) || !b.script().equals(ScheduledScriptIntent.script(schedule))) {
            return null;
        }
        var reports = jdbc.query("""
                SELECT report_id,pending_task_id,definition_snapshot_json,target_snapshot_json,trigger_kind,requested_by
                FROM ai_schedule_occurrence WHERE id=? AND task_id=? AND state='SENT' AND halted=FALSE
                  AND current_wave=? AND planned_epoch=? AND slot_key=? AND definition_version=?
                  AND scheduled_task_id=? AND active_schedule_id=scheduled_task_id FOR UPDATE SKIP LOCKED
                """, (rs, n) -> Objects.equals(b.pending(), rs.getString(2))
                        && b.definitionJson().equals(rs.getString(3)) && b.targetsJson().equals(rs.getString(4))
                        && ScheduleTrigger.matches(rs, b.intent().trigger())
                        ? rs.getObject(1, Long.class) : null,
                b.occurrence(), b.task(), wave, b.scope().plannedEpoch(), b.scope().slot(), b.intent().version(), b.schedule());
        if (reports.size() != 1 || reports.get(0) == null) return null;
        String lock = jdbc.execute((ConnectionCallback<String>) c ->
                "MySQL".equals(c.getMetaData().getDatabaseProductName()) ? " FOR SHARE SKIP LOCKED" : " FOR UPDATE SKIP LOCKED");
        if (jdbc.queryForList("SELECT id FROM sys_user WHERE id=? AND status=1" + lock, b.intent().actor()).isEmpty()
                || !targets.current(b.snapshot())) return null;
        var owned = jdbc.queryForList("SELECT resource_key FROM ai_schedule_reservation WHERE occurrence_id=?",
                String.class, b.occurrence());
        return resources.size() == owned.size() && resources.containsAll(owned) ? reports.get(0) : null;
    }

    boolean current(Binding b, String job, int wave, Set<String> resources) {
        Long report = currentReport(b, wave, resources);
        if (report == null) return false;
        // Check the execution, report binding and queue deadline after validating membership.
        // Do not lock the Task here: receipts take Job -> Task.
        var checks = jdbc.query("""
                SELECT t.script_content,t.provenance_json,r.pending_task_id FROM ai_schedule_wave w
                JOIN task t ON t.id=w.task_id JOIN job j ON j.id=w.job_id AND j.task_id=t.id
                JOIN ai_inspect_report_task_binding rb ON rb.task_id=t.id
                JOIN ai_inspect_report r ON r.id=rb.report_id AND r.execution_task_id=t.id
                WHERE w.job_id=? AND w.task_id=? AND w.occurrence_id=? AND w.wave_no=?
                  AND w.released=TRUE AND w.deadline>CURRENT_TIMESTAMP(6) AND j.started_at IS NULL
                  AND t.source='scheduled' AND t.status=1 AND t.failed_count=0 AND t.total_count=?
                  AND t.created_by=? AND t.script_type=? AND t.timeout_seconds=?
                  AND r.id=? AND r.scheduled_task_id=? AND r.created_by=t.created_by AND r.status='running'
                  AND t.total_count=(SELECT COUNT(*) FROM ai_schedule_wave member_wave
                      WHERE member_wave.occurrence_id=w.occurrence_id AND member_wave.task_id=t.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_schedule_wave sibling JOIN job other ON other.id=sibling.job_id
                      WHERE sibling.occurrence_id=w.occurrence_id AND sibling.wave_no=w.wave_no
                        AND (other.status NOT IN (0,1,2)
                          OR (other.status=2 AND (other.exit_code IS NULL OR other.exit_code<>0))))
                """, (rs, n) -> b.script().equals(rs.getString(1)) && Objects.equals(b.provenance(), rs.getString(2))
                        && Objects.equals(b.pending(), rs.getString(3)),
                job, b.task(), b.occurrence(), wave, b.snapshot().targets().size(), b.intent().actor(),
                b.intent().interpreter(), b.intent().timeoutSeconds(), report, b.schedule());
        return checks.equals(List.of(true));
    }

    private boolean approved(Binding b) {
        var approvals = jdbc.query("""
                SELECT * FROM dispatch_confirmation WHERE pending_task_id=? AND dispatched_task_id=?
                  AND source='scheduled' AND status='approved' AND submitted_by=? AND decided_by=submitted_by
                  AND decided_at IS NOT NULL AND consumed_at IS NOT NULL AND consumed_at<=expires_at
                  FOR UPDATE SKIP LOCKED
                """, BeanPropertyRowMapper.newInstance(DispatchConfirmation.class), b.pending(), b.task(), b.intent().actor());
        if (approvals.size() != 1) return false;
        DispatchConfirmation approval = approvals.get(0);
        try {
            // The signed DATETIME uses the application clock at issuance and consumption, not the SQL session zone.
            return approval.getExpiresAt() != null && approval.getExpiresAt().isAfter(LocalDateTime.now())
                    && b.evidence().equals("dispatch_confirmation:" + approval.getId()) && signatures.valid(approval)
                    && b.script().equals(approval.getFinalScript())
                    && b.intent().interpreter().equals(approval.getScriptType())
                    && b.intent().timeoutSeconds() == approval.getTimeoutSeconds()
                    && Objects.equals(b.provenance(), approval.getProvenanceJson())
                    && b.scope().equals(json.readValue(approval.getTargetsJson(), Scope.class));
        } catch (JsonProcessingException malformed) {
            return false;
        }
    }
}
