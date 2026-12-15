package com.easyshell.server.ai.service;

import com.easyshell.server.ai.service.ScheduledExecutionBinding.Scope;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/** Closes only an unconsumed, signed script approval whose definition is no longer current. */
@Service
@RequiredArgsConstructor
class ScheduledApprovalReconciler {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final DispatchConfirmationRepository confirmations;
    private final DispatchConfirmationHmac signatures;
    private final AuditLogService audit;
    private final ChatNotificationService notifications;

    private record Candidate(String id, String pending, LocalDateTime expires, String signed) {}

    /** True means this pass must leave the occurrence alone, including when a decision owns the lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean invalidateIfChanged(String occurrenceId) {
        // Never compete with a personal decision just to poll a still-current approval.
        var candidates = jdbc.query("""
                SELECT c.id,c.pending_task_id,c.expires_at,c.targets_json
                FROM ai_schedule_occurrence o JOIN dispatch_confirmation c ON c.pending_task_id=o.pending_task_id
                WHERE o.id=? AND o.planned_epoch IS NOT NULL AND o.active_schedule_id=o.scheduled_task_id
                  AND o.state='WAITING' AND o.task_id=o.pending_task_id AND c.source='scheduled'
                  AND c.signature_version=2 AND c.status='pending' AND c.consumed_at IS NULL
                  AND c.dispatched_task_id IS NULL AND c.decided_at IS NULL AND c.decided_by IS NULL
                """, (rs, n) -> new Candidate(rs.getString(1), rs.getString(2),
                rs.getObject(3, LocalDateTime.class), rs.getString(4)), occurrenceId);
        if (candidates.isEmpty()) return false;
        var candidate = candidates.get(0);
        if (!candidate.expires().isAfter(StorageTime.now())) return false;
        var scope = ScheduledExecutionBinding.read(mapper, candidate.signed(), Scope.class);
        long scheduleId = scope.scheduleId();
        if (!occurrenceId.equals(scope.occurrenceId())
                || scope.matches(ScheduledExecutionBinding.definition(jdbc, scheduleId, false))) return false;

        // Same pending-index seek and lock order as approval: confirmation -> schedule -> occurrence.
        // A loser must not lock the winner's consumed evidence while its canary is being sent.
        String pending = candidate.pending();
        if (confirmations.tryLockScheduledDecision(candidate.id(), pending, candidate.expires()).isEmpty()) return true;
        var approval = confirmations.findById(candidate.id()).orElseThrow();
        if (!"pending".equals(approval.getStatus()) || !ScheduledExecutionBinding.SOURCE.equals(approval.getSource())
                || !pending.equals(approval.getPendingTaskId()) || !Integer.valueOf(2).equals(approval.getSignatureVersion())
                || approval.getConsumedAt() != null || approval.getDispatchedTaskId() != null
                || approval.getDecidedAt() != null || approval.getDecidedBy() != null
                || !Objects.equals(scope.intent().actor(), approval.getSubmittedBy())
                || !candidate.signed().equals(approval.getTargetsJson()) || !signatures.valid(approval)) return false;
        if (scope.matches(ScheduledExecutionBinding.definition(jdbc, scheduleId, true))) return false;
        var occurrence = ScheduledExecutionBinding.lockOccurrence(jdbc, mapper, scheduleId, occurrenceId, pending);
        if (!scope.equals(occurrence.scope())) return false;
        long report = occurrence.reportId();
        if (hasConflictingEvidence(occurrenceId, report, pending)) return false;

        long actor = scope.intent().actor();
        var now = StorageTime.now();
        approval.setStatus("invalid");
        confirmations.saveAndFlush(approval);
        requireOne(jdbc.update("""
                UPDATE task SET status=5,approval_status='invalid',finished_at=?,updated_at=?
                WHERE id=? AND created_by=? AND source='scheduled' AND status=6 AND approval_status='pending'
                  AND started_at IS NULL AND finished_at IS NULL
                """, now, now, pending, actor));
        requireOne(jdbc.update("""
                UPDATE ai_inspect_report SET status='invalid',updated_at=?
                WHERE id=? AND scheduled_task_id=? AND created_by=? AND pending_task_id=?
                  AND status='pending_confirmation' AND execution_task_id IS NULL
                """, now, report, scheduleId, actor, pending));
        requireOne(jdbc.update("""
                UPDATE ai_schedule_occurrence SET state='CANCELLED',error='CONFIRMATION_INVALID',
                       active_schedule_id=NULL,next_check_at=NULL,updated_at=?
                WHERE id=? AND state='WAITING' AND active_schedule_id=? AND report_id=? AND pending_task_id=?
                """, now, occurrenceId, scheduleId, report, pending));
        jdbc.update("DELETE FROM ai_schedule_reservation WHERE occurrence_id=?", occurrenceId);
        audit.logSync(actor, approval.getSubmittedUsername(), "DISPATCH_CONFIRMATION_INVALIDATE", "task", pending,
                "confirmation=" + approval.getId() + ", occurrence=" + occurrenceId + ", reason=SCHEDULE_DEFINITION_CHANGED",
                null, "invalid");
        notifications.resolveRequest(approval.getId());
        return true;
    }

    boolean hasConflictingEvidence(String occurrenceId, long report, String pending) {
        // A pending task is never an execution. Every send attempt has a job; every approved
        // execution must also have replaced the report binding and installed its waves atomically.
        return !jdbc.queryForList("""
                SELECT task_id FROM ai_inspect_report_task_binding WHERE report_id=? AND task_id=?
                  AND NOT EXISTS (SELECT 1 FROM job WHERE task_id=?)
                  AND NOT EXISTS (SELECT 1 FROM ai_schedule_wave WHERE occurrence_id=?)
                """, String.class, report, pending, pending, occurrenceId).equals(List.of(pending));
    }

    private static void requireOne(int count) {
        if (count != 1) throw new IllegalStateException("Scheduled approval binding changed");
    }
}
