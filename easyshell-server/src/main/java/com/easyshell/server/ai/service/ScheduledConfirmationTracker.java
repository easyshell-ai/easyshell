package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ScheduledExecutionReceipts.Execution;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Observes durable confirmations and receipts. Never admits commands or rebuilds a dispatch queue. */
@Slf4j
@Service
public class ScheduledConfirmationTracker {
    private static final int BATCH = 16;
    private static final String COLUMNS = """
            SELECT o.id,o.state,o.task_id,o.pending_task_id,o.report_id,o.planned_epoch,
                   r.id AS report,r.created_by,r.status AS report_status,r.pending_task_id AS pending,
                   r.execution_task_id,b.task_id AS binding,u.status AS account_status,
                   c.status AS decision,c.source,c.submitted_by,c.pending_task_id AS confirmation_task,
                   c.consumed_at,c.dispatched_task_id,c.expires_at,
                   c.decided_by=c.submitted_by AND c.decided_at IS NOT NULL
                       AND c.consumed_at<=c.expires_at AS timely_decision
            """;
    private static final String OCCURRENCES = COLUMNS + """
            FROM ai_schedule_occurrence o LEFT JOIN ai_inspect_report r
              ON r.id=o.report_id AND r.scheduled_task_id=o.scheduled_task_id
            """;
    private static final String UNLINKED = COLUMNS + """
            FROM ai_inspect_report r LEFT JOIN ai_schedule_occurrence o ON o.report_id=r.id
            """;
    private static final String BINDINGS = """
            LEFT JOIN ai_inspect_report_task_binding b ON b.report_id=r.id
            LEFT JOIN sys_user u ON u.id=r.created_by
            LEFT JOIN dispatch_confirmation c ON c.pending_task_id=r.pending_task_id
            """;
    private static final String LEGACY = """
            o.planned_epoch IS NULL AND (o.slot_key LIKE 'slot:%' OR o.slot_key LIKE 'manual:%')
            """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate independent;
    private final ScheduledExecutionReceipts receipts;
    private final ScheduledLegacyChecks legacy;
    private final ScheduledApprovalReconciler approvals;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                var thread = new Thread(task, "scheduled-receipts");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());

    public ScheduledConfirmationTracker(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                                        SensitiveDataFilter filter, ScheduledApprovalReconciler approvals) {
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.independent = new TransactionTemplate(transactions);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.receipts = new ScheduledExecutionReceipts(jdbc, filter);
        this.legacy = new ScheduledLegacyChecks(jdbc);
    }

    /** Call after a definition commit or a stale decision rollback, never under the definition lock. */
    public void reconcileDefinition(long scheduleId) {
        try {
            independent.executeWithoutResult(tx -> jdbc.queryForList("""
                    SELECT id FROM ai_schedule_occurrence WHERE active_schedule_id=? AND state='WAITING'
                      AND planned_epoch IS NOT NULL
                    """, String.class, scheduleId).forEach(approvals::invalidateIfChanged));
        } catch (RuntimeException failure) {
            // The due index will retry even if this process stops before the callback runs.
            log.warn("SCHEDULE_APPROVAL_RECHECK_FAILED schedule={} error={}", scheduleId, failure.getClass().getSimpleName());
        }
    }

    /** Called with the schedule locked. Read only; never lock confirmation after schedule. */
    public boolean legacyBusy(long scheduleId) {
        var rows = jdbc.query(OCCURRENCES + BINDINGS + """
                WHERE o.scheduled_task_id=? AND o.state IN ('CLAIMED','WAITING','SENT','UNKNOWN') AND
                """ + LEGACY + " LIMIT ?", (rs, n) -> new Run(rs), scheduleId, BATCH + 1);
        if (rows.size() > BATCH || legacy.unlinkedBusy(scheduleId)) return true;
        // A legacy SENT row often points at an already finished report. Check its actual evidence
        // even before the background pass gets to it, without assigning a new active key.
        var executions = readExecutions(rows);
        return rows.stream().anyMatch(row -> !row.decide(executions.get(row.executionId())).terminal);
    }

    @Scheduled(fixedDelay = 2000)
    void tick() {
        worker.execute(this::refresh);
    }

    public void refresh() {
        try {
            legacy.indexOccurrences();
        } catch (RuntimeException failure) {
            log.warn("SCHEDULE_LEGACY_DISCOVERY_FAILED", failure);
        }
        try {
            var rows = jdbc.query(OCCURRENCES + BINDINGS + """
                    WHERE o.next_check_at<=CURRENT_TIMESTAMP(6)
                      AND (o.state IN ('WAITING','SENT','UNKNOWN') OR (o.state='CLAIMED'
                          AND o.created_at<=? AND o.task_id IS NULL AND o.report_id IS NULL AND o.pending_task_id IS NULL))
                      AND (o.planned_epoch IS NOT NULL OR (
                    """ + LEGACY + ")) ORDER BY o.next_check_at,o.id LIMIT ?", (rs, n) -> new Run(rs),
                    StorageTime.now().minusMinutes(2), BATCH);
            reconcile(rows);
        } catch (RuntimeException failure) {
            log.warn("SCHEDULE_RECEIPT_SWEEP_FAILED", failure);
        }
        try {
            var ids = legacy.unlinkedReports();
            if (!ids.isEmpty()) {
                reconcile(new NamedParameterJdbcTemplate(jdbc).query(UNLINKED + BINDINGS
                        + "WHERE o.id IS NULL AND r.id IN (:ids)", Map.of("ids", ids), (rs, n) -> new Run(rs)));
            }
        } catch (RuntimeException failure) {
            log.warn("SCHEDULE_UNLINKED_REPORT_SWEEP_FAILED", failure);
        }
    }

    private Map<String, Execution> readExecutions(List<Run> rows) {
        return receipts.read(rows.stream().map(Run::executionId).filter(Objects::nonNull).distinct().toList());
    }

    private void reconcile(List<Run> rows) {
        var executions = readExecutions(rows);
        for (Run row : rows) {
            try {
                Execution execution = executions.get(row.executionId());
                Decision decision = row.decide(execution);
                // At most four slot holders can be running. Leave them due without taking the
                // occurrence lock that the nonblocking send guard needs between waves.
                if (!row.legacy && decision == Decision.RUNNING) continue;
                var output = (decision == Decision.SUCCESS || decision == Decision.FAILED)
                        && !decision.status.equals(row.status) ? receipts.output(execution) : null;
                independent.executeWithoutResult(tx -> settle(row, decision, output));
            } catch (RuntimeException failure) {
                log.warn("SCHEDULE_RECEIPT_FAILED occurrence={} report={} error={}",
                        row.id, row.report, failure.getClass().getSimpleName());
                // Do not let one malformed historical record monopolize the head of the due index.
                if (row.id != null && !"CLAIMED".equals(row.state)) {
                    try {
                        jdbc.update("""
                                UPDATE ai_schedule_occurrence SET next_check_at=TIMESTAMPADD(SECOND,30,CURRENT_TIMESTAMP(6))
                                WHERE id=? AND state=? AND next_check_at<=CURRENT_TIMESTAMP(6)
                                """, row.id, row.state);
                    } catch (RuntimeException unavailable) {
                        log.warn("SCHEDULE_RECEIPT_DEFER_FAILED occurrence={}", row.id);
                    }
                }
            }
        }
    }

    private void settle(Run row, Decision decision, ScheduledExecutionReceipts.Output output) {
        if ("CLAIMED".equals(row.state)) {
            reap(row);
            return;
        }
        if (!row.legacy && (decision == Decision.WAITING || decision == Decision.BLOCKED)
                && "pending".equals(row.decision) && approvals.invalidateIfChanged(row.id)) return;
        // A later expiry or rejection cannot turn conflicting dispatch evidence into proof of non-delivery.
        if (!row.legacy && "WAITING".equals(row.state) && decision.terminal
                && approvals.hasConflictingEvidence(row.id, row.report, row.pending)) decision = Decision.UNKNOWN;
        // The CAS is also the serialization point with the atomic WAITING -> SENT transaction.
        // Never acquire a confirmation, schedule, job, or identity lock after this update.
        if (row.id != null) {
            boolean halt = decision == Decision.UNKNOWN || decision == Decision.FAILED;
            int changed = jdbc.update("""
                    UPDATE ai_schedule_occurrence SET state=?,error=?,updated_at=?,
                        halted=CASE WHEN ? THEN TRUE ELSE halted END,
                        task_id=COALESCE(?,task_id),
                        active_schedule_id=CASE WHEN ? THEN NULL ELSE active_schedule_id END,
                        next_check_at=CASE WHEN ? THEN NULL ELSE TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)) END
                    WHERE id=? AND state=? AND next_check_at<=CURRENT_TIMESTAMP(6)
                      AND (planned_epoch IS NULL OR active_schedule_id=scheduled_task_id)
                      AND (task_id=? OR (task_id IS NULL AND ? IS NULL))
                      AND (report_id=? OR (report_id IS NULL AND ? IS NULL))
                    """, decision.state, decision.error, StorageTime.now(), halt,
                    row.legacy && decision != Decision.UNKNOWN ? row.executionId() : null,
                    decision.terminal, decision.terminal, decision.delay, row.id, row.state,
                    row.task, row.task, row.reportId, row.reportId);
            if (changed != 1) return;
        }
        if (row.report != null) updateReport(row, decision, output);
        if (row.id != null && decision.terminal) release(row.id);
    }

    private void reap(Run row) {
        var now = StorageTime.now();
        if (jdbc.update("""
                UPDATE ai_schedule_occurrence SET state='FAILED',error='CLAIM_EXPIRED',
                       active_schedule_id=NULL,next_check_at=NULL,updated_at=?
                WHERE id=? AND state='CLAIMED' AND created_at<=? AND next_check_at<=CURRENT_TIMESTAMP(6)
                  AND task_id IS NULL AND pending_task_id IS NULL AND report_id IS NULL
                  AND (planned_epoch IS NULL OR active_schedule_id=scheduled_task_id)
                """, now, row.id, now.minusMinutes(2)) == 1) {
            release(row.id);
        }
    }

    private void release(String id) {
        jdbc.update("DELETE FROM ai_schedule_reservation WHERE occurrence_id=?", id);
    }

    private void updateReport(Run row, Decision decision, ScheduledExecutionReceipts.Output output) {
        if (decision == Decision.UNKNOWN && !row.exactBinding()) return;
        boolean bind = row.legacy && row.pending != null && row.execution == null
                && row.confirmed() && decision != Decision.UNKNOWN;
        if (bind && row.pending.equals(row.binding)) {
            requireOne(jdbc.update("""
                    UPDATE ai_inspect_report_task_binding SET task_id=? WHERE report_id=? AND task_id=?
                    """, row.dispatched, row.report, row.pending));
        }
        if (!bind && decision.status.equals(row.status)) return;
        String task = bind ? row.dispatched : row.execution;
        if (output != null) {
            // A late legacy receipt may settle execution but cannot authorize new analysis or delivery.
            requireOne(jdbc.update("""
                    UPDATE ai_inspect_report SET execution_task_id=?,status=?,script_output=?,output_coverage=?,
                           ai_analysis=CASE WHEN postprocess_state IS NULL AND NOT ? THEN NULL ELSE ai_analysis END,
                           postprocess_state=COALESCE(postprocess_state,?),updated_at=CURRENT_TIMESTAMP(6)
                    WHERE id=? AND (status=? OR (status IS NULL AND ? IS NULL))
                    """, task, decision.status, output.text(), row.legacy ? null : output.coverage(), row.legacy,
                    row.legacy ? null : "pending", row.report, row.status, row.status));
        } else {
            requireOne(jdbc.update("""
                    UPDATE ai_inspect_report SET execution_task_id=?,status=?,updated_at=CURRENT_TIMESTAMP(6)
                    WHERE id=? AND (status=? OR (status IS NULL AND ? IS NULL))
                    """, task, decision.status, row.report, row.status, row.status));
        }
    }

    private static void requireOne(int changed) {
        if (changed != 1) throw new IllegalStateException("Scheduled report changed");
    }

    private enum Decision {
        WAITING("WAITING", "pending_confirmation", null, 10),
        RUNNING("SENT", "running", null, 2),
        UNKNOWN("UNKNOWN", "unknown", "EXECUTION_EVIDENCE_INCOMPLETE", 10),
        REJECTED("CANCELLED", "rejected", "CONFIRMATION_REJECTED", 0),
        EXPIRED("CANCELLED", "expired", "CONFIRMATION_EXPIRED", 0),
        BLOCKED("CANCELLED", "blocked", "EXECUTION_ACCOUNT_UNAVAILABLE", 0),
        INVALID("FAILED", "invalid", "CONFIRMATION_INVALID", 0),
        FAILED("FAILED", "failed", "JOBS_FAILED", 0),
        SUCCESS("COMPLETED", "success", null, 0);

        final String state;
        final String status;
        final String error;
        final int delay;
        final boolean terminal;

        Decision(String state, String status, String error, int delay) {
            this.state = state;
            this.status = status;
            this.error = error;
            this.delay = delay;
            this.terminal = delay == 0;
        }
    }

    private record Run(String id, String state, String task, String pendingTask, Long reportId, boolean legacy,
                       Long report, Long actor, String status, String pending, String execution, String binding,
                       boolean active, String decision, String source, Long submittedBy, String confirmationTask,
                       boolean consumed, String dispatched, LocalDateTime expires, boolean timelyDecision) {
        Run(ResultSet rs) throws SQLException {
            this(rs.getString("id"), rs.getString("state"), rs.getString("task_id"), rs.getString("pending_task_id"),
                    rs.getObject("report_id", Long.class), rs.getObject("planned_epoch") == null,
                    rs.getObject("report", Long.class), rs.getObject("created_by", Long.class),
                    rs.getString("report_status"), rs.getString("pending"), rs.getString("execution_task_id"),
                    rs.getString("binding"), rs.getInt("account_status") == 1, rs.getString("decision"),
                    rs.getString("source"), rs.getObject("submitted_by", Long.class), rs.getString("confirmation_task"),
                    rs.getTimestamp("consumed_at") != null, rs.getString("dispatched_task_id"),
                    rs.getObject("expires_at", LocalDateTime.class), rs.getBoolean("timely_decision"));
        }

        boolean confirmed() {
            return consumed && timelyDecision && "approved".equals(decision) && dispatched != null
                    && pending != null && !pending.equals(dispatched);
        }

        String executionId() {
            return legacy && execution == null && confirmed() ? dispatched : execution;
        }

        boolean exactBinding() {
            if (report == null || binding == null || actor == null) return false;
            if (!legacy && (!Objects.equals(pending, pendingTask) || !Objects.equals(task, binding))) return false;
            if (legacy && task != null && !task.equals(pending) && !task.equals(executionId())) return false;
            if (execution != null) return binding.equals(execution);
            return binding.equals(pending) || (legacy && confirmed() && binding.equals(dispatched));
        }

        Decision decide(Execution result) {
            if ("CLAIMED".equals(state) || !exactBinding()) return Decision.UNKNOWN;
            if (pending != null) {
                if (confirmationTask != null && (!pending.equals(confirmationTask)
                        || !"scheduled".equals(source) || !actor.equals(submittedBy))) return Decision.UNKNOWN;
                if (!confirmed()) {
                    if (consumed || dispatched != null || execution != null
                            || (!legacy && !"WAITING".equals(state))) return Decision.UNKNOWN;
                    if (decision == null) return Decision.INVALID;
                    return switch (decision) {
                        case "expired" -> Decision.EXPIRED;
                        case "rejected" -> Decision.REJECTED;
                        case "invalid" -> Decision.INVALID;
                        case "blocked" -> Decision.BLOCKED;
                        case "pending" -> expires == null || !expires.isAfter(StorageTime.now())
                                ? Decision.EXPIRED : active ? Decision.WAITING : Decision.BLOCKED;
                        default -> Decision.UNKNOWN;
                    };
                }
                if (!dispatched.equals(executionId())) return Decision.UNKNOWN;
            }
            if (result == null || (!legacy && "WAITING".equals(state))) return Decision.UNKNOWN;
            return switch (result.outcome(actor, legacy, pending != null)) {
                case RUNNING -> "UNKNOWN".equals(state) ? Decision.UNKNOWN : Decision.RUNNING;
                case UNKNOWN -> Decision.UNKNOWN;
                case FAILED -> Decision.FAILED;
                case SUCCESS -> Decision.SUCCESS;
            };
        }
    }

    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
    }
}
